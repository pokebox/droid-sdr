package cn.pokebox.droidsdr.core

import cn.pokebox.droidsdr.core.i18n.tr

import cn.pokebox.droidsdr.BuildConfig
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 状态与数据流的持有者。
 *
 * 三条通道按变化频率拆开：
 *
 * | 通道 | 频率 | 用途 |
 * |------|------|------|
 * | [uiState] | 用户操作时 + 5Hz 电平 | 设备、VFO 列表、显示参数、录制 |
 * | [spectrum] | 20 Hz | 频谱曲线，只被 Canvas 订阅 |
 * | [waterfall] | 20 行/秒 | 环形缓冲，完全不经过 Flow |
 *
 * 调谐模型：**硬件中心频率**（[SdrUiState.hwCenterHz]）+ 每个 VFO 的
 * **绝对频率**。VFO 偏移由 native 侧算 `freq - center`，所以改中心频率不会让 VFO 漂移。
 */
class SdrController(private val app: Application) : AndroidViewModel(app) {

    private val usb = UsbAccess(app)
    private val audio = AudioPlayer()
    private val settings = Settings(app)

    /**
     * 音频输出设备变化（插拔耳机、蓝牙连上、ColorOS 的"双耳机音频共享"）。
     *
     * droidSDR 的 AudioTrack 是**长生命周期**的：连上设备时建一次，之后一直往里写。
     * 音乐 App 每首歌都重建 track，所以"连第二副耳机 → 共享音频"立刻生效；
     * 我们如果不重建，系统重算路由时这条旧 track 很可能还挂在第一副耳机上，
     * 表现就是"别人家能双耳机，droidSDR 只有一边响"。
     * 这里在输出设备集合变化后重建一次（约 0.1 s 静音），让新路由真正生效。
     */
    private val audioRouteCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (addedDevices.any { it.isSink }) scheduleAudioRebuild("output added")
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.any { it.isSink }) scheduleAudioRebuild("output removed")
        }
    }

    private var audioRebuildJob: Job? = null

    private fun scheduleAudioRebuild(reason: String) {
        if (!audio.isRunning) return
        audioRebuildJob?.cancel()
        audioRebuildJob = viewModelScope.launch {
            // 一次连接往往连着来两三个回调（A2DP 连上 → 路由切换 → 音量同步），
            // 等它们落定再重建，免得连着打断三次
            delay(500)
            if (!audio.isRunning) return@launch
            Log.i("SdrController", "audio route changed ($reason) → rebuild track")
            audio.stop()
            audio.start()
        }
    }

    /**
     * 每通道一个音频录制器（WAV / OGG）。
     *
     * 用 map 而不是单个实例：几个通道可以**同时**各录各的，
     * native 侧每条 VFO 本来就有独立的录制环。
     */
    private val recorders = HashMap<Int, ChannelRecorder>()

    /** fd 由 UsbDeviceConnection 持有，必须保持引用到断开为止。 */
    private var usbHandle: UsbAccess.Handle? = null

    /**
     * 自动选模式上一次命中的频段名，按通道记。
     *
     * 用途只有一个：判断这次落点是不是"刚跨进新频段"。同段内不再动模式与步进，
     * 用户手改的步进才不会被抢回去；落在未知频段时删除，下次再进仍会触发一次。
     */
    private val autoBandByVfo = HashMap<Int, String>()

    /** 断开时的原生释放任务；connect() 必须等它跑完再碰 USB。 */
    private var releaseJob: Job? = null

    /**
     * 成功打开的设备标识（`vid:pid@/dev/bus/usb/x/y`）。
     *
     * 复用句柄必须同时满足"同一台设备 + 同一节点"：拔插后设备会换一个节点名，
     * 旧 fd 已经失效，再拿它起流只会报"没有数据"。仅比较源类型是不够的。
     */
    private var openedDeviceKey: String? = null

    /**
     * 拔线监听。
     *
     * 断开状态下我们故意留着 USB 句柄（见 stopSession 的说明），
     * 但设备被拔走后这个句柄就是死的：必须立刻丢弃，否则下次连接会复用它。
     * 这里只丢掉句柄与 Java 连接，不调用 release()——关一个失效的 fd 会让 libusb abort。
     */
    private val detachReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != UsbManager.ACTION_USB_DEVICE_DETACHED) return
            val dev = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            }
            val h = usbHandle
            // 日志放在最前面：这条不出现，说明广播根本没到；出现了再往下看匹配结果。
            Log.i(
                "SdrController",
                "detach broadcast: dev=${dev?.deviceName ?: "null"} vid/pid=" +
                    "${dev?.vendorId}:${dev?.productId} handle=${h?.device?.deviceName ?: "null"}"
            )
            if (h == null) {
                Log.i("SdrController", "detach ignored: no open handle")
                return
            }
            // 匹配按 VID/PID，不按设备名：部分 ROM 的 detach intent 里 deviceName 为空，
            // 或者重新枚举后名字已经变了，按名字比会直接把事件丢掉（实测踩过）。
            if (dev != null &&
                (dev.vendorId != h.device.vendorId || dev.productId != h.device.productId)
            ) {
                Log.i("SdrController", "detach ignored: not our device")
                return
            }
            Log.i("SdrController", "device detached: ${dev?.deviceName ?: "unknown"}")

            // 先断数据源：abandonDevice 会停流、拆解调链，并在内部收掉 IQ 录制
            // （engine.stopRecord 会回填 WAV 头，半截文件也是可播的）。
            val frozen = _uiState.value.recording
            runCatching { SdrNative.abandonDevice() }
            runCatching { h.connection.close() }
            usbHandle = null
            openedDeviceKey = null
            val st = _uiState.value
            _uiState.value = st.copy(
                connection = ConnectionState.Disconnected,
                // 这里先把 active 清掉：界面要立刻能操作，不能停在"录制中"。
                // 真正的"已自动保存"终态在 IO 协程里补（要等文件落盘）。
                recording = RecordingState(),
                vfos = emptyList(),
                selectedVfoId = -1,
                adsbMode = false
            )
            runCatching { cn.pokebox.droidsdr.SdrService.stop(getApplication()) }

            // 再把"正在落盘"的东西收干净。这些操作要 join 线程 / 写文件，
            // 不能在广播接收器的主线程上做，扔到 IO。
            viewModelScope.launch(Dispatchers.IO) {
                // 通道录音：先按 framesWritten 算出定格时长（比 200ms 一次的 UI 计时更准），
                // 再 join 采集线程 + 关文件（WAV 头在 close 时回填）。
                val frozenCh = _uiState.value.channelRec
                var frozenMs = frozenCh.elapsedMs
                val savedNames = mutableListOf<String>()
                recorders.values.forEach { r ->
                    val ms = r.framesWritten * 1000L / r.sampleRate.coerceAtLeast(8_000)
                    if (ms > frozenMs) frozenMs = ms
                    r.file?.name?.let { savedNames += it }
                    runCatching { r.stop() }
                }
                recorders.clear()
                val savedCount = savedNames.size
                if (savedCount > 0) {
                    Log.i(
                        "SdrController",
                        "channel rec auto-saved: ${frozenMs}ms, files=$savedCount $savedNames"
                    )
                    withContext(Dispatchers.Main) {
                        _uiState.value = _uiState.value.copy(
                            channelRec = frozenCh.copy(
                                active = false,
                                elapsedMs = frozenMs,   // 定格在拔线那一刻
                                autoSaved = true
                            )
                        )
                    }
                } else {
                    Log.i("SdrController", "channel rec: nothing to save")
                }
                // SSTV：接收中会在这里补一次自动存图（收了一半的图也落盘），
                // 发射中就立刻停发，避免留下半张发出去的图。
                runCatching { sstv.stopRx() }
                runCatching { if (sstv.state.value.txRunning) sstv.stopTx() }
                runCatching { if (SdrNative.available) SdrNative.pttStop() }
                // ADS-B 的轮询协程独立于设备，必须一起停
                adsb.stop()
                adsb.clear()
                // POCSAG 挂在通道抽头上，设备没了要摘掉，否则下次接入还挂着旧通道
                runCatching { pocsag.stop() }
                // IQ 录制的收尾 + "已自动保存"终态（时长定格在拔线那一刻）
                finishRecordingOnDetach(frozen)
                Log.i("SdrController", "detach cleanup done")
            }
        }
    }

    /**
     * 拔线后的 IQ 录制收尾。
     *
     * 与 [toggleRecording] 的停止路径同构：补 sidecar、必要时复制到用户选的目录、
     * 刷新文件列表。区别只有一个——终态是 [RecordingState.autoSaved]，
     * 界面显示绿色"已自动保存"并把时长定格。
     *
     * 不再定时把徽标清掉：拔线那一刻用户可能正在看波形、甚至抽屉是收起来的，
     * 6 秒一闪而过等于没提示（实测就是"看不到绿色"）。终态一直留到下一次录制
     * 开始或重新连上设备为止——那时 [connect] / [toggleRecording] 会覆写这个状态。
     *
     * WAV 头不在这里回填：native 的 `engine.stopRecord()` 已经在 abandonDevice
     * 里做过了（否则半截文件不能播）。
     */
    private suspend fun finishRecordingOnDetach(frozen: RecordingState) {
        if (!frozen.active && frozen.fileName.isEmpty()) return
        val staged = frozen.path
        val name = frozen.fileName
        if (staged.isNotEmpty() && File(staged).exists()) {
            runCatching {
                writeSidecar(File(staged).name, _uiState.value.hwCenterHz, _uiState.value.sampleRateHz)
            }
        }
        var dest = staged
        val tree = treeUri()
        if (tree != null && staged.isNotEmpty()) {
            val f = File(staged)
            if (f.exists()) {
                val uri = runCatching { RecordStorage.publish(app, f, tree) }.getOrNull()
                if (uri != null) {
                    dest = uri.toString()
                    val bytes = f.length()
                    runCatching { RecordIndex.record(app, tree, uri, f.name, bytes) }
                    runCatching { publishSidecar(app, tree, f.name) }
                }
            }
        }
        withContext(Dispatchers.Main) {
            _uiState.value = _uiState.value.copy(
                recording = RecordingState(
                    active = false,
                    elapsedMs = frozen.elapsedMs,   // 定格在拔线那一刻
                    fileName = name,
                    path = dest,
                    autoSaved = true
                )
            )
        }
        refreshTxFiles()
    }

    /** 调谐目标值，跨线程读写；-1 表示没有待发目标。 */
    @Volatile
    private var pendingCenter: Long = -1L
    private var tuneJob: Job? = null

    private val _uiState = MutableStateFlow(SdrUiState())
    val uiState: StateFlow<SdrUiState> = _uiState.asStateFlow()

    /** 交替使用两个数组，否则 StateFlow 认为"同一个实例"不发射，曲线会永远停在第一帧。 */
    private var specA = FloatArray(4096) { -140f }
    private var specB = FloatArray(4096) { -140f }
    private var specFlip = false

    private var peakA = FloatArray(4096) { -140f }
    /** 峰值的备用数组：交替使用，避免每 500ms 分配一块 256KB（65k 点时会招来 GC）。 */
    private var peakB = FloatArray(4096) { -140f }

    /**
     * 当前帧，**只允许在绘制阶段读取**。
     *
     * 之前用 StateFlow 由 SdrApp collect，结果每帧（20Hz）整棵界面树重组 + 重新测量布局，
     * 这才是"滑动很卡"的主因。Compose 的快照状态在 draw lambda 里读，只会让绘制失效，
     * 不触发重组与测量。
     */
    private val _frame = mutableStateOf(SpectrumFrame(specA, peakA, -110f, -50f))
    val frame: State<SpectrumFrame> = _frame

    /**
     * 瀑布环形缓冲。**换 FFT 点数时必须整体换新缓冲**，因为它按列宽分配。
     *
     * 这里用 State 而不是普通 `@Volatile var`：`setFftSize()` 会先更新 uiState，
     * 而缓冲要到渲染循环下一轮才重建；如果 UI 只在 uiState 变化时重组，拿到的
     * 还是旧缓冲，之后缓冲被换掉却没有任何东西通知 UI 重组 —— 绘制循环会一直
     * 轮询旧对象（totalPushed 不再增长），表现就是"切了 FFT 点数瀑布就不动了"。
     * 改成 State 后，替换缓冲本身就是一次可观察变更，Compose 会重新取到新实例。
     */
    private val _waterfall = mutableStateOf(WaterfallBuffer(4096, 512))
    val waterfall: WaterfallBuffer get() = _waterfall.value

    /** 瀑布行缓冲。**必须随 fftSize 一起重建**，否则按新点数写入会越界崩。 */
    private var lineBuffer = ByteArray(4096)
    private var renderJob: Job? = null
    private var levelJob: Job? = null

    // ---- 自动量程的节流状态 ----
    //
    // 量程每变一次，整幅历史瀑布都要按新量程重画（否则新旧行亮度不一致，
    // 画面中间会出现一条横线）。所以只在三种情况下改：
    //   1. 可见频率范围变了（平移/缩放）——立刻重算；
    //   2. 信号顶出上边界或掉出下边界——立刻扩/收；
    //   3. 否则等"上一次那屏"完全滚出瀑布（推满缓冲行数）再按当前内容重算。
    /** 上次改量程时的瀑布推送行号。 */
    private var autoRangePushedAt = -1L
    /** 上次改量程时的硬件中心与采样率，用来判断"是不是换了频段"。 */
    private var autoRangeBandCenter = Long.MIN_VALUE
    private var autoRangeBandRate = -1
    /**
     * 这个时刻之前不重算量程。
     *
     * 改增益/采样率后，新数据要经过采集队列才轮到 FFT，实测峰值会连着跳两次
     * （8→40 dB 时 400 ms 内涨了 24 dB），每次都触发"信号顶出上边界"，
     * 量程就会连跳两下。等链路稳定再算，只跳一次。
     */
    private var autoRangeHoldUntil = 0L

    /**
     * 通道电平（vfoId → dBFS），**独立于 uiState**。
     *
     * 电平要 20fps 才跟得上声音，但 uiState 每次 copy 会让整个面板重组；
     * 20fps 把侧栏、滑块、模式表全刷一遍纯属浪费。所以电平单独走一条流，
     * 只有电平条/状态点那几个小控件 collect 它。
     */
    private val _levels = MutableStateFlow<Map<Int, Float>>(emptyMap())
    val levels: StateFlow<Map<Int, Float>> = _levels.asStateFlow()

    /**
     * 通道电平（vfoId → dBFS，解调之后、音量之前）。与 [levels] 同频更新。
     *
     * 两条电平必须同一个刷新率：一个 25fps、一个 6fps 并排放着，
     * 看上去就是"一条在动、一条卡住"。
     */
    private val _rawLevels = MutableStateFlow<Map<Int, Float>>(emptyMap())
    val rawLevels: StateFlow<Map<Int, Float>> = _rawLevels.asStateFlow()

    /**
     * 分声道输出电平（vfoId → 左/右 dBFS，音量之后）。
     *
     * 调音台的两条表用它：合并值看不出左右失衡，而单声道内容两边一样是正常的。
     */
    private val _levelsLR = MutableStateFlow<Map<Int, Pair<Float, Float>>>(emptyMap())
    val levelsLR: StateFlow<Map<Int, Pair<Float, Float>>> = _levelsLR.asStateFlow()

    /**
     * 混音总线输出电平（左/右，dBFS）。
     *
     * 调音台最右那一列用它显示"实际送去扬声器多响"：各通道推子、静音、独奏
     * 都已经算在里面，手机音量不算（那一层在应用之后）。
     */
    private val _mixLevel = MutableStateFlow(-140f to -140f)
    val mixLevel: StateFlow<Pair<Float, Float>> = _mixLevel.asStateFlow()

    /**
     * 手机媒体音量（档位）。
     *
     * 调音台的总推子直接操作系统音量，所以它不属于我们的 uiState：
     * 用户很可能用音量键改，界面得跟着变，见 [refreshMasterVolume]。
     */
    private val _masterVolume = MutableStateFlow(0)
    val masterVolume: StateFlow<Int> = _masterVolume.asStateFlow()

    /**
     * 总推子是否静音。
     *
     * 和通道静音一样只是"输出关掉"：档位不变，所以推子位置在按静音时不动，
     * 唯一被改的是系统音量本身。
     */
    private val _masterMuted = MutableStateFlow(false)
    val masterMuted: StateFlow<Boolean> = _masterMuted.asStateFlow()
    /** 媒体音量满档。个别机型为 0 或拿不到时退回 15。 */
    val masterVolumeMax: Int by lazy {
        runCatching {
            val am = app.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            am?.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC) ?: 0
        }.getOrDefault(0).let { if (it > 0) it else 15 }
    }
    /** 总推子静音前的档位，取消静音时恢复。 */
    private var masterVolumeBeforeMute = -1

    private var saveJob: Job? = null

    /**
     * 拖动调谐的累加器。
     *
     * 吸附到步进时不能把每个手势事件的小增量各自吸附——100Hz 的位移按 25kHz 步进吸附
     * 会四舍五入回原频率，永远拖不动。所以按"起点 + 累计位移"算绝对目标再吸附。
     */
    private var dragVfoId = -1
    private var dragBaseHz = 0L
    private var dragAccumHz = 0.0

    /**
     * 主动定位。跟踪模式打开时每秒一个点，直接喂给 ADS-B 引擎当参考点。
     *
     * lazy：init 里就要用它，而 [adsb] 声明在文件靠后的位置，直接初始化会拿到空引用。
     */
    private val locationTracker by lazy {
        LocationTracker(app) { lat, lon, acc -> adsb.setReceiver(lat, lon, acc) }
    }

    /**
     * 跟踪模式：每秒向系统要一次本机位置。
     *
     * 关掉 = 只用系统缓存定位，且靠 30 s 一次的被动刷新兜着；打开 = 主动订阅 GPS/网络。
     * 状态进 [SdrUiState] 是为了让界面上的定位按钮能显示"正在跟踪"。
     *
     * **刻意不持久化**：每次进应用都是关的，要用就由用户自己按一下。这是持续订阅
     * GPS 的开关，跟着上次的意图自动打开会让人在不知情的情况下被持续定位。
     */
    fun setTrackingMode(on: Boolean) {
        _uiState.value = _uiState.value.copy(trackingMode = on)
        if (on) {
            // 没权限（或两个 provider 都被关掉）时 start() 返回 false：这时别让界面显示
            // "正在跟踪"——那会让人以为位置在刷新，其实一个点都没来。交给界面去要权限。
            if (!locationTracker.start()) {
                _uiState.value = _uiState.value.copy(trackingMode = false)
            }
        } else {
            locationTracker.stop()
        }
    }

    /**
     * 把系统缓存的定位推给引擎，作为本地 CPR 解码的参考点。
     *
     * 只在 ADS-B 开启时才有意义；缓存过期（见 [LocationTracker.CACHED_STALE_MS]）就什么都不做，
     * 让引擎走不需要参考点的全局解码。
     */
    fun pushCachedLocation() {
        val loc = LocationTracker.bestCachedFix(app) ?: return
        val acc = if (loc.hasAccuracy() && loc.accuracy > 0f) loc.accuracy else null
        adsb.setReceiver(loc.latitude, loc.longitude, acc)
    }

    // ------------------------------------------------------------ 卫星联动（rigctld）

    /**
     * rigctld 控制服务：给 Look4Sat 这类卫星跟踪软件做频率/模式联动。
     *
     * **刻意不持久化开关**。它是"允许局域网内其他程序改你的接收频率"的许可，
     * 每次进应用都由用户自己打开——和持续定位同一个道理。
     */
    private var rigServer: cn.pokebox.droidsdr.core.rig.RigCtlServer? = null

    fun setRigServerEnabled(on: Boolean) {
        if (on == _uiState.value.rigServerOn) return
        if (!on) {
            rigServer?.stop()
            rigServer = null
            _uiState.value = _uiState.value.copy(rigServerOn = false)
            return
        }
        val srv = rigServer
            ?: cn.pokebox.droidsdr.core.rig.RigCtlServer(this, viewModelScope)
                .also { rigServer = it }
        val started = srv.start()
        _uiState.value = _uiState.value.copy(rigServerOn = started.isSuccess)
        if (started.isFailure) {
            toast(tr("端口 {port} 被占用，联动未启动", "port" to cn.pokebox.droidsdr.core.rig.RigCtlServer.DEFAULT_PORT))
        }
    }

    /** 联动目标：当前选中通道。未连接或 ADS-B 模式下没有可调通道。 */
    private fun rigTargetVfo(): VfoState? {
        val st = _uiState.value
        if (st.adsbMode || st.connection != ConnectionState.Connected) return null
        return st.selectedVfo
    }

    fun rigTune(hz: Long): Boolean {
        val vfo = rigTargetVfo() ?: return false
        return tuneVfoRemote(vfo.id, hz)
    }

    fun rigFrequency(): Long? = rigTargetVfo()?.freqHz

    fun rigMode(): Pair<DemodMode, Int>? = rigTargetVfo()?.let { it.mode to it.bandwidthHz }

    fun rigSetMode(mode: DemodMode, passbandHz: Int?): Boolean {
        val vfo = rigTargetVfo() ?: return false
        setVfoMode(vfo.id, mode, remote = true)
        // 客户端给了通带就覆盖模式默认值；0 或空表示"用这个模式的默认带宽"
        if (passbandHz != null && passbandHz > 0) {
            setVfoBandwidth(vfo.id, passbandHz, remote = true)
        }
        return true
    }

    // ------------------------------------------------------------ 网页控制

    /**
     * 局域网网页控制服务（HTTP + WebSocket 同一个端口）。
     *
     * 与 rigctld 一样**不持久化开关**：它能把频率、录制、ADS-B 全部交给
     * 局域网里的另一台设备，必须由用户当场决定是否开放。
     */
    private var webServer: cn.pokebox.droidsdr.core.web.WebServer? = null

    fun setWebServerEnabled(on: Boolean) {
        if (on == _uiState.value.webServerOn) {
            // 状态没变也把设置写回去：从设置里恢复"开机自动开"时会被这里挡住
            settings.webServerEnabled = on
            return
        }
        settings.webServerEnabled = on
        if (!on) {
            webServer?.stop()
            webServer = null
            _uiState.value = _uiState.value.copy(webServerOn = false)
            return
        }
        val srv = webServer
            ?: cn.pokebox.droidsdr.core.web.WebServer(
                getApplication(), this, viewModelScope,
                auth = { settings.webAuthUser to settings.webAuthPass },
                uiTree = { settings.webUiTreeUri }
            ).also { webServer = it }
        val started = srv.start()
        _uiState.value = _uiState.value.copy(
            webServerOn = started.isSuccess,
            webPort = started.getOrDefault(cn.pokebox.droidsdr.core.web.WebServer.DEFAULT_PORT),
            webAuthOn = settings.webAuthUser.isNotEmpty() && settings.webAuthPass.isNotEmpty()
        )
        if (started.isFailure) {
            toast(tr("端口 {port} 被占用，网页控制未启动", "port" to cn.pokebox.droidsdr.core.web.WebServer.DEFAULT_PORT))
        } else if (!webAuthOn()) {
            // 没设密码就是"同一个 Wi-Fi 下谁都能调频、开录制"，
            // 开的时候必须让人知道，而不是等他哪天发现
            toast(tr("提示：未设置登录，局域网内任何设备都能控制这台接收机"))
        }
    }

    /**
     * 设置网页控制的登录凭据。传空串 = 关闭鉴权。
     *
     * 立即生效：服务端每次请求都现取这对值，不用重启监听。
     */
    fun setWebAuth(user: String, pass: String) {
        settings.webAuthUser = user.trim()
        // 密码不 trim：前后空格也是密码的一部分，只是用户名按习惯去掉首尾空白
        settings.webAuthPass = pass
        _uiState.value = _uiState.value.copy(
            webAuthOn = settings.webAuthUser.isNotEmpty() && settings.webAuthPass.isNotEmpty()
        )
    }

    /** 当前网页控制用户名，供设置对话框回填。 */
    fun webAuthUser(): String = settings.webAuthUser

    /**
     * 鉴权是否生效。直接读设置而不是 uiState 里那份副本：
     * 启动时几个协程会同时写 uiState，副本可能被旧快照覆盖，
     * 显示"未设置"而实际仍在要求密码（或者反过来）。
     */
    fun webAuthOn(): Boolean =
        settings.webAuthUser.isNotEmpty() && settings.webAuthPass.isNotEmpty()

    /**
     * 当前网页控制密码，供设置页回填。
     *
     * 设置页**明文回显**是刻意的：这是设备本地的局域网口令，用户忘了密码时
     * 打开设置就能看到；能看到这个页面的人已经解锁了设备。
     */
    fun webAuthPass(): String = settings.webAuthPass

    // ------------------------------------------------------------ 自定义前端

    /**
     * 选定自定义前端目录（SAF 树 URI）。
     *
     * 只记下 URI 并持久化授权：网页服务每次请求都现读该目录，
     * 用户改完 index.html 刷新页面就能看到，不用重连或重启服务。
     */
    fun setWebUiTree(uri: android.net.Uri, label: String? = null) {
        val flags = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
            android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        runCatching { app.contentResolver.takePersistableUriPermission(uri, flags) }
        val name = label ?: runCatching {
            androidx.documentfile.provider.DocumentFile.fromTreeUri(app, uri)?.name
        }.getOrNull().orEmpty()
        settings.webUiTreeUri = uri.toString()
        settings.webUiTreeLabel = name
        _uiState.value = _uiState.value.copy(webUiTreeName = name)
    }

    /** 恢复使用内置页面。 */
    fun clearWebUiTree() {
        val old = settings.webUiTreeUri
        if (old.isNotEmpty()) {
            runCatching {
                app.contentResolver.releasePersistableUriPermission(
                    android.net.Uri.parse(old),
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            }
        }
        settings.webUiTreeUri = ""
        settings.webUiTreeLabel = ""
        _uiState.value = _uiState.value.copy(webUiTreeName = "")
    }

    /**
     * 把内置前端导出到指定目录，供用户参照修改。返回写入的文件数。
     *
     * `index.html` 导出成 **index.template.html**：直接写同名文件会立刻顶掉内置页面，
     * 用户还没动手改就发现"页面变成我刚导出的原样"，分不清有没有生效。
     * 改好之后把模板另存为 index.html 即可接管。
     */
    fun exportWebTemplate(tree: android.net.Uri? = null): Int {
        val uri = tree
            ?: settings.webUiTreeUri.takeIf { it.isNotEmpty() }?.let { android.net.Uri.parse(it) }
            ?: return 0
        val dir = runCatching {
            androidx.documentfile.provider.DocumentFile.fromTreeUri(app, uri)
        }.getOrNull() ?: return 0

        val plan = listOf(
            Triple("index.html", "index.template.html", "text/html"),
            Triple("leaflet.js", "leaflet.js", "text/javascript"),
            Triple("leaflet.css", "leaflet.css", "text/css")
        )
        var written = 0
        for ((assetName, outName, mime) in plan) {
            val bytes = runCatching { app.assets.open("web/$assetName").use { it.readBytes() } }
                .getOrNull() ?: continue
            val target = runCatching { dir.findFile(outName) ?: dir.createFile(mime, outName) }
                .getOrNull() ?: continue
            val ok = runCatching {
                app.contentResolver.openOutputStream(target.uri, "wt")?.use { it.write(bytes) }
            }.isSuccess
            if (ok) written++
        }
        return written
    }

    /** 本机局域网 IPv4，用来告诉用户浏览器该输什么地址。没有 Wi-Fi 时返回 null。 */
    fun localIpv4(): String? = runCatching {
        java.net.NetworkInterface.getNetworkInterfaces().toList().asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList().asSequence() }
            .filterIsInstance<java.net.Inet4Address>()
            .firstOrNull { !it.isLoopbackAddress }?.hostAddress
    }.getOrNull()

    init {
        // 上次的设备参数/频率/显示设置直接还原，用户不用每次重选
        _uiState.value = settings.toInitialState()
        // 拔线监听：断开状态下留着句柄，设备一拔就必须丢掉，否则下次连接会复用死句柄。
        runCatching {
            val filter = IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(detachReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                app.registerReceiver(detachReceiver, filter)
            }
        }
        // 输出设备变化就重建音频输出：蓝牙换设备、插拔耳机、开启"双耳机音频共享"都走这里
        runCatching {
            val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.registerAudioDeviceCallback(audioRouteCallback, null)
        }
        // 发射录音列表扫的是本地目录，与设备连没连无关。
        // 不在这里扫一次的话，未连接时打开录制页会看到「还没有 IQ 录音」，
        // 而上面「文件 6 个」明明写着有——纯粹是数据没加载，不是文件没了。
        refreshTxFiles()
        startStreaming()
        startLevelPolling()
        // 把显示窗口同步给引擎（仅用于诊断/后续显示相关功能）。
        // **不再用它门控音频**：视图只是裁剪范围，移出屏幕不等于通道没有数据。
        // distinctUntilChanged 保证拖动时也只有窗口真的变了才过 JNI。
        viewModelScope.launch(Dispatchers.Default) {
            _uiState
                .map { it.view.startHz to it.view.endHz }
                .distinctUntilChanged()
                .collect { (s, e) -> if (SdrNative.available) SdrNative.setViewWindow(s, e) }
        }

        // 网页控制：用户开过就自动恢复监听。当服务器用时不能每次手动点开关。
        // 用协程延后一次：init 里排在后面的属性（adsb/webServer 等）还没赋值，
        // 监听一旦立刻收请求就会读到 null。
        if (settings.webServerEnabled) {
            viewModelScope.launch { setWebServerEnabled(true) }
        }
        // 启动就枚举一次设备：网页一打开就要能看到插着哪几台、档位对不对，
        // 不能等到用户手动点"刷新"。
        viewModelScope.launch(Dispatchers.IO) { refreshDevices() }

        // 跟踪模式在这里**没有恢复动作**：它是持续订阅 GPS 的开关，不持久化，
        // 每次进应用都由用户自己按。相关联动的初始化也不能写在这个 init 块里——
        // 位置回调要写 adsb，而 adsb 声明在文件末尾，此时尚未赋值。

        // 没开跟踪时，参考点靠这条 30 s 的被动刷新保持新鲜：只读系统缓存，不点亮 GPS，
        // 静置的使用者不会为此多耗电。ADS-B 没开时不用管。
        viewModelScope.launch(Dispatchers.Default) {
            while (true) {
                delay(30_000L)
                if (!_uiState.value.trackingMode) pushCachedLocation()
            }
        }
    }

    // ---------------------------------------------------------------- 数据循环

    private fun startStreaming() {
        renderJob?.cancel()
        // **必须在后台线程**：65536 点时一帧要拷贝 256 KB、平滑/Hold 各遍历 65k，
        // 再加上 400ms 一次的 15% 分位（要排序 65k 个 float）。放主线程会直接卡住绘制。
        renderJob = viewModelScope.launch(Dispatchers.Default) {
            var lastPeakDecay = 0L
            var lastRange = 0L
            var lastSeqSeen = -1
            // FFT Hold / 平滑的逐 bin 状态。两者都是"跨帧"的，必须放在循环外；
            // 换点数时长度对不上就地重建，不然会越界或者拿旧点数的尾巴去画。
            var smoothBuf = FloatArray(0)
            var smoothSeeded = false
            var holdBuf = FloatArray(0)
            var holdSeeded = false
            while (isActive) {
                val t0 = System.currentTimeMillis()
                val st = _uiState.value
                val connected = st.connection == ConnectionState.Connected

                if (connected && SdrNative.available) {
                    val fftSize = st.display.fftSize
                    if (specA.size != fftSize) {
                        specA = FloatArray(fftSize) { -140f }
                        specB = FloatArray(fftSize) { -140f }
                        peakA = FloatArray(fftSize) { -140f }
                        peakB = FloatArray(fftSize) { -140f }
                        // 瀑布缓冲按列宽存，不按 bin 数：65536 bin × 512 行 = 33 MB，
                        // 而屏幕最多两千列。降采样在入行时按组取最大值，窄带信号不会被摊薄。
                        val wfBins = minOf(fftSize, 2048)
                        // 先换行缓冲再换瀑布缓冲：UI 拿到新缓冲时，push 用的行长度
                        // 必须已经匹配，否则会按旧长度写进新缓冲。
                        lineBuffer = ByteArray(wfBins)
                        _waterfall.value = WaterfallBuffer(wfBins, 512)
                        // 缓冲是新的，推送行号从头开始：节流状态必须一起清掉，
                        // 否则"距上次改量程多少行"会算成负数，量程再也不更新
                        autoRangePushedAt = -1L
                        autoRangeBandCenter = Long.MIN_VALUE
                        autoRangeBandRate = -1
                        smoothBuf = FloatArray(0); smoothSeeded = false
                        holdBuf = FloatArray(0); holdSeeded = false
                        _frame.value = SpectrumFrame(specA, peakA, -110f, -50f)
                    }
                    val target = if (specFlip) specB else specA
                    val n = runCatching { SdrNative.readFft(target) }.getOrDefault(0)
                    if (n > 0 && n == fftSize) {
                        specFlip = !specFlip
                        val disp = st.display

                        // 平滑：一阶低通，α = speed/(rate*10)。
                        // 必须用标准一阶形式：稳态增益保持 1，否则整条曲线会随平滑档位
                        // 整体抬高，量程读数就骗人了。
                        if (disp.fftSmoothing) {
                            if (!smoothSeeded || smoothBuf.size != n) {
                                smoothBuf = target.copyOf(); smoothSeeded = true
                            }
                            val a = (disp.fftSmoothingSpeed / (disp.fftRateHz * 10f))
                                .coerceIn(0.01f, 1f)
                            for (i in 0 until n) {
                                smoothBuf[i] += (target[i] - smoothBuf[i]) * a
                            }
                            System.arraycopy(smoothBuf, 0, target, 0, n)
                        } else {
                            smoothSeeded = false
                        }

                        // Hold：逐 bin 取历史最大值，每帧衰减 speed/(rate*10) dB。
                        // 与峰值线（整条包络）不是一回事，所以单独一条数组、单独画。
                        var holdLine: FloatArray? = null
                        if (disp.fftHold) {
                            if (!holdSeeded || holdBuf.size != n) {
                                holdBuf = target.copyOf(); holdSeeded = true
                            }
                            val dec = disp.fftHoldSpeed / (disp.fftRateHz * 10f)
                            for (i in 0 until n) {
                                val h = holdBuf[i] - dec
                                holdBuf[i] = if (target[i] > h) target[i] else h
                            }
                            holdLine = holdBuf
                        } else {
                            holdSeeded = false
                        }

                        _frame.value = SpectrumFrame(
                            target, peakA, disp.effFloorDb, disp.effCeilDb, holdLine
                        )
                        lastSeqSeen = n

                        // 自动量程：底边贴屏幕上那条曲线的最低处、顶边取最高峰之上 10 dB，
                        // 空出来的高度全给信号，弱信号在瀑布上才分得出来。
                        // 改得很少：见 autoRangePushedAt 处的几条规则。
                        //
                        // **量程始终按整个采样带宽算，不跟着视图缩放/平移变**：
                        // 缩放是为了把局部放大看细节，如果量程也跟着局部走，
                        // 一放大画面就整体变亮、缩回去又变暗，等于把"放大"变成了"改对比度"。
                        if (disp.autoRange && t0 - lastRange > 400 && t0 >= autoRangeHoldUntil) {
                            lastRange = t0
                            val st0 = _uiState.value
                            val want = autoRangeDb(target)
                            if (want.ceilDb > -110f) {
                                val cur = _uiState.value.display
                                val pushed = waterfall.totalPushed
                                // 换了频段或采样率才是"内容变了"；视图缩放/平移不算
                                val bandChanged = st0.hwCenterHz != autoRangeBandCenter ||
                                    st0.effectiveSampleRateHz != autoRangeBandRate
                                // 曲线顶出上边界（信号变强）或明显掉出下边界
                                val overTop = want.peakDb > cur.ceilDb
                                val underFloor = want.lowDb < cur.floorDb - 6f
                                // 一屏只调一次：等上次那屏（含定标用的那个峰）
                                // 完全滚出缓冲再按当前内容重算
                                val screenCleared =
                                    pushed - autoRangePushedAt >= waterfall.maxRows
                                // 死区必须明显大于"量程估计自身的起伏"：实测平板稳态下
                                // floor/ceil 的逐次估计有 ±1.7 dB（峰峰 3.5 dB）的抖动，
                                // 死区取小了就会每屏跳一下——频谱一会儿亮一会儿暗。
                                // 取 5 dB：宁可让画面偏暗/偏挤一点，也不让量程自己动。
                                val sameRange = abs(want.floorDb - cur.floorDb) < 5f &&
                                    abs(want.ceilDb - cur.ceilDb) < 5f
                                if (bandChanged || overTop || underFloor ||
                                    (screenCleared && !sameRange)
                                ) {
                                    _uiState.value = _uiState.value.copy(
                                        display = _uiState.value.display.copy(
                                            floorDb = want.floorDb, ceilDb = want.ceilDb
                                        )
                                    )
                                    autoRangePushedAt = pushed
                                    autoRangeBandCenter = st0.hwCenterHz
                                    autoRangeBandRate = st0.effectiveSampleRateHz
                                } else if (screenCleared) {
                                    // 这一屏检查过了、差别不值得动，等下一屏再检查
                                    autoRangePushedAt = pushed
                                }
                            }
                        }

                        // 峰值保持：500ms 衰减 1dB，模拟仪器的慢回落
                        if (t0 - lastPeakDecay > 500) {
                            lastPeakDecay = t0
                            val peak = peakA
                            val floorDb = disp.effFloorDb
                            val next = peakB
                            for (i in 0 until fftSize) {
                                next[i] = max(target[i], peak[i] - 1f).coerceAtLeast(floorDb)
                            }
                            peakB = peak
                            peakA = next
                            _frame.value = SpectrumFrame(
                                target, next, disp.effFloorDb, disp.effCeilDb, holdLine
                            )
                        }

                        // 瀑布只在有新帧时进一行——这是时间轴均匀的前提
                        val scale = _uiState.value.display
                        WaterfallScale.lineDown(target, scale.effFloorDb, scale.effCeilDb, lineBuffer)
                        // 连同这一段量程一起存：之后拖动 Min/Max 才能重映射历史行
                        waterfall.push(lineBuffer, scale.effFloorDb, scale.effCeilDb)
                    }
                }
                val period = 1000L / 30L
                val elapsed = System.currentTimeMillis() - t0
                delay((period - elapsed).coerceAtLeast(4))
            }
        }
    }

    /**
     * 保存设置（防抖 800ms）。
     *
     * 拖动调谐时 freqHz 每秒变化上百次，不能每次都落盘；但松手后 800ms 一定会写进去，
     * 所以"下次启动回到上次听的频率"是成立的。
     */
    private fun persist() {
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            delay(800)
            runCatching { settings.save(_uiState.value) }
        }
    }

    /** 电平与录制进度轮询。5Hz 足够，且不会把重组压力带到绘制线程。 */
    private fun startLevelPolling() {
        levelJob?.cancel()
        levelJob = viewModelScope.launch {
            // 快档 40ms（≈25fps）只推电平；慢档每 4 拍（≈160ms）才动 uiState。
            // 原来两者都是 200ms，所以"声音已经出来、电平条还得等下一拍"——最直观的滞后来源。
            // 取 40 而不是 50：delay(50) 加循环体耗时的实际周期约 51-52ms，
            // 折算下来只有 19.x fps，正好卡在"至少 20fps"的门槛下面。
            var slowTick = 0
            var rdsTick = 0
            while (isActive) {
                delay(40)
                publishLevels()
                if (slowTick++ % 4 != 0) continue

                val pollRds = (rdsTick++ % 3 == 0)
                // 发射是 native 线程跑的，运行状态靠轮询同步回来
                // native 没加载（打 APK 时漏了 -PwithNative 就是这样）时，
                // 下面每一次调用都会抛 UnsatisfiedLinkError 并在 logcat 里印一行
                // "No implementation found"，25fps 刷起来直接把真正的原因埋掉。
                // 源不在，发射根本不可能在跑，直接跳过这一拍。
                if (!SdrNative.available) continue
                val txNow = runCatching { SdrNative.txRunning() }.getOrDefault(false)
                val txProg = if (txNow) runCatching { SdrNative.txProgress() }.getOrDefault(0f) else 0f
                val tx = _uiState.value.tx
                if (txNow != tx.playing || txProg != tx.progress) {
                    _uiState.value = _uiState.value.copy(
                        tx = tx.copy(playing = txNow, progress = txProg)
                    )
                    // native 自己播完（不是用户点停止）也要收尾：缓存副本要删掉，
                    // selectedPath 要清掉，否则下次点发射会去发一个已经不存在的临时文件
                    if (tx.playing && !txNow) finishTx()
                }
                val st = _uiState.value
                if (st.connection != ConnectionState.Connected || !SdrNative.available) continue

                // AudioTrack 的写线程可能因一次 write 失败/路由重建而退出。旧实现里
                // running 仍为 true，start() 会直接返回，于是“设备还在收、却永远没声”。
                // 这里每秒探一次：线程真的没了就重建，不需要用户重连设备。
                if (!audio.isRunning) {
                    Log.w("SdrController", "audio thread stopped unexpectedly, restarting")
                    audio.start()
                }

                val vfos = st.vfos.map { v ->
                    val lvl = runCatching { SdrNative.vfoLevel(v.id) }.getOrDefault(-140f)
                    val rf = runCatching { SdrNative.vfoRfLevel(v.id) }.getOrDefault(-140f)
                    val raw = runCatching { SdrNative.vfoRawLevel(v.id) }.getOrDefault(-140f)
                    val rds = when {
                        !v.rds || v.mode != DemodMode.WFM -> RdsInfo()
                        !pollRds -> v.rdsInfo
                        else -> runCatching { SdrNative.vfoRdsInfo(v.id) }
                            .getOrNull()?.let(::parseRds) ?: v.rdsInfo
                    }
                    val tone = if (v.squelchMode >= 2 && v.mode != DemodMode.CW && v.mode != DemodMode.RAW) {
                        runCatching { SdrNative.vfoCtcssTone(v.id) }.getOrDefault(CtcssTones.NONE)
                    } else {
                        CtcssTones.NONE
                    }
                    v.copy(
                        levelDb = lvl,
                        rfLevelDb = rf,
                        rawLevelDb = raw,
                        ctcssDetected = tone,
                        recording = recorders.containsKey(v.id),
                        rdsInfo = rds
                    )
                }
                val sel = vfos.firstOrNull { it.id == st.selectedVfoId } ?: vfos.firstOrNull()

                // 选中通道的录制进度；其它通道在后台各录各的
                val selVfo = st.selectedVfo
                var chRec = st.channelRec
                val active = selVfo?.let { recorders[it.id] }
                chRec = if (active != null) {
                    chRec.copy(
                        active = true,
                        vfoId = selVfo.id,
                        fileName = active.file?.name ?: chRec.fileName,
                        path = active.file?.absolutePath ?: chRec.path,
                        format = active.format.label,
                        sampleRate = active.sampleRate,
                        elapsedMs = active.framesWritten * 1000L / active.sampleRate.coerceAtLeast(8000),
                        autoSaved = false
                    )
                } else if (chRec.autoSaved) {
                    // 拔线自动收尾的绿色态：别在这里清掉，交给收尾协程的计时器
                    chRec
                } else {
                    chRec.copy(active = false, elapsedMs = 0L)
                }

                var rec = st.recording
                if (rec.active) {
                    val frames = runCatching { SdrNative.recordedFrames() }.getOrDefault(0L)
                    rec = rec.copy(
                        frames = frames,
                        elapsedMs = frames * 1000L / st.sampleRateHz.coerceAtLeast(1)
                    )
                }
                _uiState.value = st.copy(
                    vfos = vfos,
                    selectedLevelDb = sel?.levelDb ?: -140f,
                    recording = rec,
                    channelRec = chRec
                )
            }
        }
    }

    // ---------------------------------------------------------------- 调谐

    /**
     * 设置某个 VFO 的绝对频率。
     *
     * 落点规则：
     * - NORMAL：VFO 在视图内只动 VFO；出了视图先平移视图；视图和硬件带宽都放不下才搬中心。
     *   离带边时留 `viewBW/10` 的余量，这条余量是"拖到边缘还能看见信号"的来源。
     * - CENTER：VFO 永远居中，调谐等于搬硬件中心。
     *
     * 不在这里做 DC 避让：那会让"目标频率 ≠ VFO 频率"。要避 DC 应当去调模拟带宽/换频点，
     * 而不是偷偷挪。
     */
    fun setVfoFreq(id: Int, hz: Long, snap: Boolean = true, autoMode: Boolean = true) {
        if (!canEdit(id)) return   // 通道已锁定：忽略一切参数改动
        val st = _uiState.value
        val vfo = st.vfos.firstOrNull { it.id == id } ?: return
        val target = clampHz(
            if (snap) snapToStep(hz, vfo.stepHz) else hz,
            freqMinHz, freqMaxHz
        )
        if (target == vfo.freqHz) return

        val placed = if (st.tuningMode == TuningMode.CENTER) {
            placeCenterTuning(st, target)
        } else {
            placeNormalTuning(st, vfo, target)
        }

        _uiState.value = st.copy(
            vfos = st.vfos.map { if (it.id == id) it.copy(freqHz = target) else it },
            hwCenterHz = placed.hwCenter,
            view = st.view.copy(centerHz = clampViewCenter(placed.viewCenter, st.view.spanHz))
        )
        if (placed.hwCenter != st.hwCenterHz) pushCenter(placed.hwCenter)
        if (SdrNative.available) SdrNative.vfoSetFreq(id, target.toDouble())
        persist()

        // 频段表自动选模式：只在"落点"时切（拖动中切会造成反复重建链）
        refreshBandGate()
        if (autoMode && st.autoBandPlan) applyBandAuto(id, target)
    }

    /**
     * 外部控制（卫星跟踪软件 / rigctld）落频。
     *
     * 与 [setVfoFreq] 的差别都是为了"别打扰用户，也别打扰磁盘"：
     * - **不吸附步进**：多普勒补偿每秒只有几赫兹，吸附回步进等于没调；
     * - **不按频段自动换模式**：联动期间模式由 [rigSetMode] 或用户决定，
     *   跟踪途中被频段表抢走模式会让解调突然变成另一种；
     * - **不写盘**：一次过境几百条 `F`，每条都 persist 会把配置写穿；
     * - **不受通道锁限制**：锁是防频谱误触，不是防外部控制。
     *
     * 仍然受两条限制：ADS-B 模式下整段带宽归解码器，一律拒绝；频率钳在
     * 设备支持的范围内。返回 false 时调用方回 `RPRT -1`。
     */
    fun tuneVfoRemote(id: Int, hz: Long): Boolean {
        val st = _uiState.value
        if (st.adsbMode) return false
        val vfo = st.vfos.firstOrNull { it.id == id } ?: return false
        val target = clampHz(hz, freqMinHz, freqMaxHz)
        if (target == vfo.freqHz) return true

        val placed = if (st.tuningMode == TuningMode.CENTER) {
            placeCenterTuning(st, target)
        } else {
            placeNormalTuning(st, vfo, target)
        }
        _uiState.value = st.copy(
            vfos = st.vfos.map { if (it.id == id) it.copy(freqHz = target) else it },
            hwCenterHz = placed.hwCenter,
            view = st.view.copy(centerHz = clampViewCenter(placed.viewCenter, st.view.spanHz))
        )
        if (placed.hwCenter != st.hwCenterHz) pushCenter(placed.hwCenter)
        if (SdrNative.available) SdrNative.vfoSetFreq(id, target.toDouble())
        return true
    }

    /**
     * 跨入新频段时，按推荐模式补一次解调模式与调谐步进。
     *
     * 三个约束（都是用户明确要求的）：
     * 1. **只在跨段那一下动**：同段内继续调频不动任何东西，用户在同段里手改的步进
     *    不会被抢回去；
     * 2. 关闭「按频段自动选模式」后完全不动（调用方已判 `autoBandPlan`，这里再挡一次）；
     * 3. 落在未知频段 → 清掉记录，下次再进已知频段仍会触发一次。
     */
    private fun applyBandAuto(id: Int, hz: Long) {
        if (!_uiState.value.autoBandPlan) return
        val band = BandPlan.nameFor(hz)
        if (band == null) {
            autoBandByVfo.remove(id)
            return
        }
        if (autoBandByVfo[id] == band) return
        autoBandByVfo[id] = band

        val vfo = _uiState.value.vfos.firstOrNull { it.id == id } ?: return
        val rec = BandPlan.modeFor(hz)
        if (rec != null && rec != vfo.mode) setVfoMode(id, rec)
        // 步进跟着该段的推荐模式走。setVfoStep 内部会再调一次 setVfoFreq 做对齐，
        // 那时 autoBandByVfo 已经是本段，不会递归触发。
        val step = BandPlan.stepFor(rec ?: vfo.mode)
        if (step != vfo.stepHz) setVfoStep(id, step)
    }

    /** 一次调谐对视图/硬件中心的影响。 */
    private data class Placement(val hwCenter: Long, val viewCenter: Long)

    /**
     * NORMAL 调谐的落点计算（绝对频率版）。
     *
     * 分支与余量：
     * ① 完全在视图内 → 不动视图；②/③ 超出硬件带宽 → 视图贴边、VFO 贴另一侧并搬中心；
     * ④/⑤ 在带内但出了视图 → 只平移视图，留 `span/10` 余量。
     */
    private fun placeNormalTuning(st: SdrUiState, vfo: VfoState, target: Long): Placement {
        val sr = st.effectiveSampleRateHz.toDouble()
        val half = sr / 2.0
        var hw = st.hwCenterHz.toDouble()
        val viewHalf = st.view.spanHz / 2.0
        val bw = vfo.bandwidthHz.toDouble()
        val margin = st.view.spanHz / 10.0

        // 目标通带：SSB 的参考点在边沿，通带整个落在参考点一侧
        val lo = when (vfo.mode.ref) {
            VfoRef.CENTER -> target - bw / 2
            VfoRef.LOWER -> target.toDouble()
            VfoRef.UPPER -> target - bw
        }
        val hi = lo + bw

        fun clampView(c: Double, center: Double): Double {
            val room = half - viewHalf
            return if (room <= 0) center else c.coerceIn(center - room, center + room)
        }

        val bottom = hw - half
        val top = hw + half
        val viewLo = st.view.centerHz - viewHalf
        val viewHi = st.view.centerHz + viewHalf

        // ① 完全在视图内
        if (lo > viewLo && hi < viewHi) {
            return Placement(hw.toLong(), st.view.centerHz)
        }

        // ② 低于硬件带宽下沿：视图贴右，VFO 放在左侧留 margin
        if (lo < bottom) {
            val newCenter = target - (half - bw / 2 - margin)
            hw = clampHz(newCenter.toLong(), (freqMinHz + half).toLong(), (freqMaxHz - half).toLong()).toDouble()
            val vc = clampView(hw + (half - viewHalf), hw)
            return Placement(hw.toLong(), vc.toLong())
        }

        // ③ 高于硬件带宽上沿：视图贴左，VFO 放在右侧留 margin
        if (hi > top) {
            val newCenter = target - (bw / 2 - half + margin)
            hw = clampHz(newCenter.toLong(), (freqMinHz + half).toLong(), (freqMaxHz - half).toLong()).toDouble()
            val vc = clampView(hw + (viewHalf - half), hw)
            return Placement(hw.toLong(), vc.toLong())
        }

        val delta = target - vfo.freqHz
        if (delta < 0) {
            // ④ 向左出视图：让通带上沿可见并留 margin
            val c = hi + viewHalf - margin
            if (c - viewHalf > bottom) return Placement(hw.toLong(), clampView(c, hw).toLong())
            val newCenter = target - (half - bw / 2 - margin)
            hw = clampHz(newCenter.toLong(), (freqMinHz + half).toLong(), (freqMaxHz - half).toLong()).toDouble()
            return Placement(hw.toLong(), clampView(hw + (half - viewHalf), hw).toLong())
        } else {
            // ⑤ 向右出视图：让通带下沿可见并留 margin
            val c = lo - viewHalf + margin
            if (c + viewHalf < top) return Placement(hw.toLong(), clampView(c, hw).toLong())
            val newCenter = target - (bw / 2 - half + margin)
            hw = clampHz(newCenter.toLong(), (freqMinHz + half).toLong(), (freqMaxHz - half).toLong()).toDouble()
            return Placement(hw.toLong(), clampView(hw + (viewHalf - half), hw).toLong())
        }
    }

    /** CENTER 调谐：VFO 固定在正中，只搬硬件中心。 */
    private fun placeCenterTuning(st: SdrUiState, target: Long): Placement {
        val half = st.effectiveSampleRateHz / 2.0
        val viewHalf = st.view.spanHz / 2.0
        val hw = clampHz(
            target,
            (freqMinHz + half).toLong(),
            (freqMaxHz - half).toLong()
        )
        val room = half - viewHalf
        val vc = if (room <= 0) hw else clampHz(target, (hw - room).toLong(), (hw + room).toLong())
        return Placement(hw, vc)
    }

    /** 步进调谐（+/- 按钮、旋钮）。 */
    fun stepVfo(id: Int, stepHz: Long) {
        val vfo = _uiState.value.vfos.firstOrNull { it.id == id } ?: return
        setVfoFreq(id, vfo.freqHz + stepHz)
    }

    /**
     * 按屏幕比例拖动 VFO，**按该通道自己的步进吸附**。
     *
     * 用"起点 + 累计位移"算绝对目标：直接对每个事件的增量吸附会四舍五入回原频率，
     * 小幅度拖动就再也拖不动了。
     */
    /**
     * 按屏幕比例拖动通道调频。
     *
     * 返回**频率是否真的变了** —— 拖动过程中吸附到步进网格（100 kHz 档下小幅拖动
     * 根本跨不过一格），UI 靠这个返回值决定要不要给触觉反馈，
     * 否则会变成"手指还在同一格里蹭，手机已经在哒哒哒地震"。
     */
    fun tuneVfoByFraction(id: Int, fraction: Float): Boolean {
        val st = _uiState.value
        val vfo = st.vfos.firstOrNull { it.id == id } ?: return false
        if (dragVfoId != id) {
            dragVfoId = id
            dragBaseHz = vfo.freqHz
            dragAccumHz = 0.0
        }
        dragAccumHz += st.view.spanHz.toDouble() * fraction
        val raw = (dragBaseHz + dragAccumHz).toLong()
        val target = snapToStep(raw, vfo.stepHz)
        if (target == vfo.freqHz) return false
        setVfoFreq(id, target, snap = false, autoMode = false)
        // 再读一次实际值：setVfoFreq 可能因为锁定/夹紧而没有真正改
        return _uiState.value.vfos.firstOrNull { it.id == id }?.freqHz != vfo.freqHz
    }

    /**
     * 手势结束：清掉拖动累加器，并按最终频率对齐一次解调模式与调谐步进。
     *
     * 拖动过程中 `tuneVfoByFraction` 传的是 `autoMode = false` —— 每帧重建解调链
     * （重分配缓冲、重设滤波器）代价太高，手感会卡。所以"按频段自动选模式"放在
     * 松手这一下补：用户看到的最终频率与模式始终是一致的。
     */
    fun endTuneGesture() {
        val id = dragVfoId
        dragVfoId = -1
        dragAccumHz = 0.0
        if (id <= 0) return
        val st = _uiState.value
        if (!st.autoBandPlan) return
        val vfo = st.vfos.firstOrNull { it.id == id } ?: return
        applyBandAuto(id, vfo.freqHz)
    }

    /** 设置某条通道的调谐粒度（会顺带把当前频率对齐到新网格）。 */
    fun setVfoStep(id: Int, hz: Long) {
        if (!canEdit(id)) return   // 通道已锁定：忽略一切参数改动
        val st = _uiState.value
        val vfo = st.vfos.firstOrNull { it.id == id } ?: return
        val step = hz.coerceAtLeast(1L)
        _uiState.value = st.copy(vfos = st.vfos.map { if (it.id == id) it.copy(stepHz = step) else it })
        settings.lastStepHz = step
        // 换粒度后立刻把频率吸附过去，避免"选了 25k 但停在 100.0037"这种别扭状态
        val aligned = snapToStep(vfo.freqHz, step)
        if (aligned != vfo.freqHz) setVfoFreq(id, aligned, snap = false)
    }

    /** 点击频谱：把选中 VFO 移到该频率（按通道粒度吸附）。 */
    fun tapAt(hz: Long) {
        val st = _uiState.value
        val vfo = st.selectedVfo ?: return
        setVfoFreq(vfo.id, hz)
    }

    /**
     * 双指平移显示窗口。
     *
     * 超出硬件带宽时把硬件中心一起搬走，这样可以连续浏览整段频谱——
     * 单硬件架构下不这么做，用户就只能靠"把 VFO 拖到边缘再拖回来"来换频率。
     */
    fun panByFraction(fraction: Float) {
        // ADS-B 模式下频谱窗口钉死在 1089–1091 MHz：平移会把 hwCenterHz 搬离 1090，
        // 解码器收到的就不再是 1090 MHz 附近的 IQ，报文一条都解不出。
        if (_uiState.value.adsbMode) return
        val st = _uiState.value
        val delta = (st.view.spanHz * fraction).toLong()
        if (delta == 0L) return
        val sr = st.effectiveSampleRateHz
        val half = sr / 2L
        val halfSpan = st.view.spanHz / 2
        val room = half - halfSpan

        // 起点不能越过 0 Hz：先夹视图，再让硬件中心跟进来
        var viewCenter = clampViewCenter(st.view.centerHz - delta, st.view.spanHz)
        var hwCenter = st.hwCenterHz
        val lo = hwCenter - room
        val hi = hwCenter + room
        if (room <= 0) {
            hwCenter = viewCenter
            pushCenter(hwCenter)
        } else if (viewCenter < lo) {
            hwCenter -= (lo - viewCenter)
            viewCenter = hwCenter - room
            pushCenter(hwCenter)
        } else if (viewCenter > hi) {
            hwCenter += (viewCenter - hi)
            viewCenter = hwCenter + room
            pushCenter(hwCenter)
        }
        // 贴着 1 MHz 下限往左推时，硬件中心也可能被拖出设备范围
        hwCenter = clampHz(hwCenter, freqMinHz, freqMaxHz)
        _uiState.value = st.copy(
            hwCenterHz = hwCenter,
            view = st.view.copy(centerHz = clampViewCenter(viewCenter, st.view.spanHz))
        )
        // 视图被搬走而通道没动：重新判定出带（出带即静音，见 refreshBandGate）
        refreshBandGate()
    }

    /**
     * 重新判定每条通道是否还在采样带内。
     *
     * 只在视图被平移（通道频率不动）时会变化。出带 → 静音，回到带内 → 恢复用户的静音状态。
     * 状态写在 [VfoState.outOfBand] 上，与 [VfoState.muted] 严格分开。
     */
    private fun refreshBandGate() {
        val st = _uiState.value
        if (st.vfos.isEmpty()) return
        val half = st.effectiveSampleRateHz / 2
        var changed = false
        val list = st.vfos.map { v ->
            val out = kotlin.math.abs(v.freqHz - st.hwCenterHz) > half
            if (out == v.outOfBand) v else { changed = true; v.copy(outOfBand = out) }
        }
        if (!changed) return
        _uiState.value = st.copy(vfos = list)
        if (SdrNative.available) {
            list.forEach { SdrNative.vfoSetMuted(it.id, it.muted || it.outOfBand) }
        }
    }

    /**
     * 缩放。锚点频率在缩放过程中保持不动——这是"放大某根信号"的必要条件。
     */
    fun zoomBy(factor: Float, anchorHz: Long) {
        if (_uiState.value.adsbMode) return
        val st = _uiState.value
        val newSpan = clampSpan((st.view.spanHz / factor).toLong(), st.effectiveSampleRateHz)
        if (newSpan == st.view.spanHz) return

        val half = st.effectiveSampleRateHz / 2L
        val anchorOffset = anchorHz - st.view.centerHz
        val ratio = newSpan.toDouble() / st.view.spanHz
        var center = anchorHz - (anchorOffset * ratio).toLong()
        val room = half - newSpan / 2
        center = clampViewCenter(clampHz(center, st.hwCenterHz - room, st.hwCenterHz + room), newSpan)

        _uiState.value = st.copy(view = st.view.copy(centerHz = center, spanHz = newSpan))
    }

    /**
     * Zoom 滑块（0..1）。映射：
     * `span = minSpan + t² × (硬件带宽 - minSpan)`，低端变化慢、高端变化快，
     * 这样在窄带附近能细调，而拉到顶刚好回到全带宽。
     *
     * 缩放中心取当前选中 VFO；没有通道时保持视图中心不动。
     */
    fun setZoomLevel(level: Float) {
        if (_uiState.value.adsbMode) return
        val st = _uiState.value
        val sr = st.effectiveSampleRateHz.toDouble()
        val minSpan = 1_000.0
        val t = level.coerceIn(0f, 1f).toDouble()
        val newSpan = (minSpan + t * t * (sr - minSpan)).toLong()
            .coerceIn(minSpan.toLong(), sr.toLong())
        if (newSpan == st.view.spanHz) return

        val anchor = st.selectedVfo?.freqHz ?: st.view.centerHz
        val half = st.effectiveSampleRateHz / 2L
        val offset = anchor - st.view.centerHz
        val ratio = newSpan.toDouble() / st.view.spanHz
        var center = anchor - (offset * ratio).toLong()
        val room = half - newSpan / 2
        center = clampViewCenter(clampHz(center, st.hwCenterHz - room, st.hwCenterHz + room), newSpan)
        _uiState.value = st.copy(view = st.view.copy(centerHz = center, spanHz = newSpan))
    }

    /** 显示窗口复位到整个硬件带宽（双击频率刻度）。 */
    fun resetZoom() {
        if (_uiState.value.adsbMode) return
        val st = _uiState.value
        _uiState.value = st.copy(
            view = ViewState(
                centerHz = clampViewCenter(st.hwCenterHz, st.effectiveSampleRateHz.toLong()),
                spanHz = st.effectiveSampleRateHz.toLong()
            )
        )
    }

    /** 直接下发硬件中心频率（节流 80ms：hackrf_set_freq 是同步 USB 传输）。 */
    private fun pushCenter(hz: Long) {
        if (!SdrNative.available) return
        // 兜底夹紧：ADS-B 模式下硬件中心只有一个合法值 1090 MHz。
        // 任何漏网的调谐路径都会在这里被拽回去 —— 否则解调器拿到的不是 1090 附近的 IQ，
        // 现象就是"飞机突然一架都没有了"，而且从界面上完全看不出是频率被动过。
        pendingCenter = if (_uiState.value.adsbMode) {
            adsbLoHz(_uiState.value.adsbOffsetHz)
        } else {
            hz
        }
        if (tuneJob?.isActive == true) return
        tuneJob = viewModelScope.launch(Dispatchers.IO) {
            while (pendingCenter > 0L) {
                val target = pendingCenter
                pendingCenter = -1L
                runCatching { SdrNative.setCenterFrequency(target) }
                delay(80)
            }
        }
    }

    // ---------------------------------------------------------------- VFO

    /** 新建 VFO。上限 6 条：每条都是一整套解调线程，再多手机撑不住。 */
    // ---------------------------------------------------------------- 通道分组

    /**
     * 通道分组列表与当前生效的分组。
     *
     * 单独一条状态流，不塞进 [SdrUiState]：分组只在"保存/应用/删除"时变，
     * 而 uiState 每 200 ms 都在刷新，混在一起会让分组列表跟着无意义地重组。
     */
    data class ChannelGroupsState(
        val groups: List<ChannelGroup> = emptyList(),
        val activeId: String? = null,
        /** 非空表示当前这组通道来自"临时分组"：画面内临时拼出来的，还没存进列表。 */
        val temp: TempGroup? = null
    )

    /**
     * 临时分组：只由**当前画面里能看到的通道**组成的一组，不进持久化列表。
     *
     * 场景是"频率范围里只关心眼前这一段"：通道条上还挂着画面外的几条，
     * 听也听不到、却占着一条通道的名额。建临时组 = 只留画面内的通道，
     * 其余先移出；之后可以另存为命名分组、覆盖到已有分组，或者放弃
     * （按建组前的快照整组还原）。
     */
    class TempGroup(
        /** 组本体，id 固定为 [TEMP_ID]。用 [ChannelGroup.matches] 判断当前是否还"在临时组里"。 */
        val group: ChannelGroup,
        /** 建组前的完整通道快照，放弃时按它还原。 */
        val backup: List<SavedVfo>,
        val backupSelectedIndex: Int,
        /** 建组前的硬件中心与视图，"放弃并还原"要回到一模一样的位置。 */
        val backupHwCenterHz: Long?,
        val backupViewCenterHz: Long?,
        val backupViewSpanHz: Long?
    ) {
        companion object {
            const val TEMP_ID = "temp"
        }
    }

    private val _channelGroups = MutableStateFlow(
        ChannelGroupsState(
            groups = ChannelGroupsCodec.decode(settings.channelGroups),
            activeId = settings.activeChannelGroupId
        )
    )
    val channelGroups: StateFlow<ChannelGroupsState> = _channelGroups

    /**
     * 把当前通道列表存成一个分组。
     *
     * [replaceId] 非空＝覆盖那一组（"更新"），否则新建。取消选中那个分组会跟着变：
     * 存完之后它就是当前分组，否则用户看不出"我现在处在哪一组"。
     *
     * 连同**可视范围与硬件中心**一起存：同一个信号在不同中心频率下，LO 泄漏、
     * 镜像和模拟滤波器的滚降落点都不一样，只搬通道频点、中心不还原，
     * 听起来可能和当初差很多。跨度也存，但恢复时是"能还原才还原"。
     */
    fun saveChannelGroup(name: String, replaceId: String? = null): Boolean {
        val st = _uiState.value
        if (st.vfos.isEmpty()) return false
        val clean = name.trim().replace('\n', ' ').take(16)
        if (clean.isEmpty()) return false
        val snapshot = st.vfos.map { SavedVfo.from(it) }
        val selIdx = st.vfos.indexOfFirst { it.id == st.selectedVfoId }.coerceAtLeast(0)
        val viewCenter = st.view.centerHz
        val viewSpan = st.view.spanHz
        val hwCenter = st.hwCenterHz
        val id = replaceId ?: "g" + System.currentTimeMillis().toString(36)
        val prev = _channelGroups.value
        val list = if (replaceId == null) {
            prev.groups + ChannelGroup(
                id, clean, snapshot, selIdx, viewCenter, viewSpan, hwCenter
            )
        } else {
            prev.groups.map {
                if (it.id == replaceId) {
                    it.copy(
                        name = clean,
                        vfos = snapshot,
                        selectedIndex = selIdx,
                        viewCenterHz = viewCenter,
                        viewSpanHz = viewSpan,
                        hwCenterHz = hwCenter
                    )
                } else {
                    it
                }
            }
        }
        settings.channelGroups = ChannelGroupsCodec.encode(list)
        settings.activeChannelGroupId = id
        _channelGroups.value = ChannelGroupsState(list, id)
        return true
    }

    fun deleteChannelGroup(id: String) {
        val prev = _channelGroups.value
        val list = prev.groups.filterNot { it.id == id }
        val active = if (prev.activeId == id) null else prev.activeId
        settings.channelGroups = ChannelGroupsCodec.encode(list)
        settings.activeChannelGroupId = active
        _channelGroups.value = ChannelGroupsState(list, active)
    }

    fun renameChannelGroup(id: String, name: String) {
        val clean = name.trim().replace('\n', ' ').take(16)
        if (clean.isEmpty()) return
        val prev = _channelGroups.value
        val list = prev.groups.map { if (it.id == id) it.copy(name = clean) else it }
        settings.channelGroups = ChannelGroupsCodec.encode(list)
        _channelGroups.value = prev.copy(groups = list)
    }

    /**
     * 应用分组：拆掉现有通道，按快照整组重建，并把可视范围还原成保存时的样子。
     *
     * 硬件中心优先还原保存值（它决定滤波器与镜像，是"听起来一样"的关键）；
     * 但这组通道必须都还在采样带内，否则还原后整组静音，那时才退回跨度中点。
     *
     * 跨度是"能还原才还原"：换设备后采样率更窄就只能夹小，夹不了就整段带宽。
     */
    fun applyChannelGroup(id: String) {
        val group = _channelGroups.value.groups.firstOrNull { it.id == id } ?: return
        if (!replaceChannels(group.vfos, group.selectedIndex, group.hwCenterHz, group.viewCenterHz, group.viewSpanHz)) {
            return
        }
        settings.activeChannelGroupId = group.id
        // 切到命名分组，临时组自然结束
        _channelGroups.value = _channelGroups.value.copy(activeId = group.id, temp = null)
        persist()
    }

    /**
     * 用一份快照整组替换现有通道：拆旧的、按快照重建、把硬件中心与视图放到保存时的位置。
     *
     * [savedHwCenterHz] / [savedViewCenterHz] / [savedViewSpanHz] 都来自分组快照，
     * 为 null 表示旧分组没有这项，按老办法算跨度中点、视图铺满整段带宽。
     *
     * 应用分组、放弃临时组都走这里 —— 两套"换组"逻辑分开写，迟早会因为一处改了
     * 硬件中心算法而出现"切组能听到、放弃临时组听不到"这种鬼问题。
     */
    private fun replaceChannels(
        snapshot: List<SavedVfo>,
        selectedIndex: Int,
        savedHwCenterHz: Long? = null,
        savedViewCenterHz: Long? = null,
        savedViewSpanHz: Long? = null
    ): Boolean {
        val st = _uiState.value
        if (snapshot.isEmpty()) return false
        // ADS-B 占满整个带宽，没有通道可换；未连接时没有 native 句柄，等连上再说
        if (st.adsbMode || st.connection != ConnectionState.Connected) return false

        // 1) 拆掉现有通道。录制器必须先停，否则线程还在往文件里写
        st.vfos.forEach { v ->
            recorders.remove(v.id)?.let { runCatching { it.stop() } }
            if (SdrNative.available) runCatching { SdrNative.vfoRemove(v.id) }
        }

        // 2) 按快照重建
        val vfos = snapshot.take(MAX_VFOS).mapIndexedNotNull { idx, sv -> vfoFromSnapshot(sv, idx) }
        if (vfos.isEmpty()) return false
        val sel = vfos.getOrNull(selectedIndex.coerceIn(0, vfos.size - 1)) ?: vfos.first()

        // 3) 落点：优先还原保存时的硬件中心
        val lo = vfos.minOf { it.freqHz }
        val hi = vfos.maxOf { it.freqHz }
        val sr = st.effectiveSampleRateHz.toLong()
        val midpoint = if (hi - lo <= (sr * 0.9).toLong()) (lo + hi) / 2 else sel.freqHz
        val center = clampHz(
            restoredHwCenter(savedHwCenterHz, vfos.map { it.freqHz }, st.effectiveSampleRateHz, midpoint),
            freqMinHz,
            freqMaxHz
        )

        // 4) 视图：跨度能还原就还原（夹到本机有效采样率内），中心夹进可显示范围
        val view = restoredView(savedViewCenterHz, savedViewSpanHz, center, st.effectiveSampleRateHz)

        _uiState.value = st.copy(
            vfos = vfos,
            selectedVfoId = sel.id,
            editingVfoId = sel.id,
            hwCenterHz = center,
            view = view,
            // 通道整体换掉了，原来那条通道的录制状态一并作废
            channelRec = ChannelRecording()
        )
        if (center != st.hwCenterHz) pushCenter(center)
        vfos.forEach { applyVfoSettings(it) }
        // 换组不算"跨段"：记下每条的频段，避免之后第一下微调就改掉步进
        autoBandByVfo.clear()
        vfos.forEach { v -> BandPlan.nameFor(v.freqHz)?.let { autoBandByVfo[v.id] = it } }
        return true
    }

    /**
     * 从当前**可视范围**（频谱/瀑布显示的 [ViewState.startHz]–[ViewState.endHz]）
     * 建一个临时分组：画面内的通道留下，画面外的移出。
     *
     * 移出不等于删除配置：建组前的完整通道集存进了 [TempGroup.backup]，
     * 放弃时原样还原。返回 false 表示没有可用的通道（未连接、ADS-B 模式、
     * 或画面内一条通道都没有）。
     */
    fun createTempGroupFromView(): Boolean {
        val st = _uiState.value
        if (st.adsbMode || st.connection != ConnectionState.Connected) return false
        if (st.vfos.isEmpty()) return false

        val keep = vfosInView(st.vfos, st.view)
        if (keep.isEmpty()) return false
        val keepIds = keep.mapTo(HashSet()) { it.id }
        val drop = st.vfos.filterNot { it.id in keepIds }

        // 建组前的快照：放弃时整组还原（连视图与硬件中心也一起还原）
        val backup = st.vfos.map { SavedVfo.from(it) }
        val backupSel = st.vfos.indexOfFirst { it.id == st.selectedVfoId }.coerceAtLeast(0)
        val backupHw = st.hwCenterHz
        val backupViewCenter = st.view.centerHz
        val backupViewSpan = st.view.spanHz

        // 画面外的通道移出（录制器一并收掉，否则文件一直开着、线程还在空转）
        drop.forEach { v ->
            recorders.remove(v.id)?.let { runCatching { it.stop() } }
            if (SdrNative.available) runCatching { SdrNative.vfoRemove(v.id) }
        }

        val sel = keep.firstOrNull { it.id == st.selectedVfoId } ?: keep.first()
        _uiState.value = st.copy(
            vfos = keep,
            selectedVfoId = sel.id,
            editingVfoId = sel.id,
            channelRec = if (st.channelRec.vfoId in keepIds) st.channelRec else ChannelRecording()
        )

        val group = ChannelGroup(
            id = TempGroup.TEMP_ID,
            name = tr("临时组"),
            vfos = keep.map { SavedVfo.from(it) },
            selectedIndex = keep.indexOf(sel).coerceAtLeast(0),
            // 建临时组没动中心与缩放，原样记下，之后"另存为"才能还原成同一画面
            viewCenterHz = backupViewCenter,
            viewSpanHz = backupViewSpan,
            hwCenterHz = backupHw
        )
        // 临时组不在列表里，activeId 必须清空，否则界面会把某个命名分组标成"当前"
        _channelGroups.value = _channelGroups.value.copy(
            activeId = null,
            temp = TempGroup(group, backup, backupSel, backupHw, backupViewCenter, backupViewSpan)
        )
        persist()
        return true
    }

    /** 放弃临时组：按建组前的快照整组还原，连视图与硬件中心都回到建组那一刻。 */
    fun discardTempGroup() {
        val temp = _channelGroups.value.temp ?: return
        if (!replaceChannels(
                temp.backup,
                temp.backupSelectedIndex,
                temp.backupHwCenterHz,
                temp.backupViewCenterHz,
                temp.backupViewSpanHz
            )
        ) {
            // 还原失败（设备断了）也要把临时状态清掉，否则界面一直挂着"临时组"
            _channelGroups.value = _channelGroups.value.copy(temp = null)
            return
        }
        settings.activeChannelGroupId = null
        _channelGroups.value = _channelGroups.value.copy(activeId = null, temp = null)
        persist()
    }

    /** 把临时组另存为新分组（列表里新增一条）。 */
    fun saveTempGroupAs(name: String): Boolean {
        if (_channelGroups.value.temp == null) return false
        if (!saveChannelGroup(name)) return false
        _channelGroups.value = _channelGroups.value.copy(temp = null)
        return true
    }

    /** 把临时组覆盖到已有分组（沿用原分组名）。 */
    fun saveTempGroupTo(id: String): Boolean {
        if (_channelGroups.value.temp == null) return false
        val name = _channelGroups.value.groups.firstOrNull { it.id == id }?.name ?: return false
        if (!saveChannelGroup(name, replaceId = id)) return false
        _channelGroups.value = _channelGroups.value.copy(temp = null)
        return true
    }

    fun addVfo() {
        // ADS-B 模式占满整个 2 MHz 带宽，新建通道只会得到一条无处安放的音频通道
        if (_uiState.value.adsbMode) return
        val st = _uiState.value
        if (st.connection != ConnectionState.Connected) return
        if (st.vfos.size >= MAX_VFOS) return

        val slot = (0 until MAX_VFOS).firstOrNull { s -> st.vfos.none { it.slot == s } } ?: st.vfos.size
        val base = st.selectedVfo?.freqHz ?: st.view.centerHz
        // 新 VFO 放在选中 VFO 右侧 50kHz，避免与已有通道重叠
        val freq = clampHz(base + 50_000, freqMinHz, freqMaxHz)
        // 落点就按频段表定制式：在调频广播段里新建一路却给 NFM，第一耳朵只有噪声
        val mode = (if (st.autoBandPlan) BandPlan.modeFor(freq) else null) ?: DemodMode.NFM
        val id = if (SdrNative.available) {
            runCatching {
                SdrNative.vfoAdd(freq.toDouble(), mode.nativeId, mode.defaultBw.toDouble())
            }.getOrDefault(-1)
        } else -1
        if (id <= 0) return

        val vfo = VfoState(
            id = id,
            slot = slot,
            freqHz = freq,
            mode = mode,
            bandwidthHz = mode.defaultBw,
            stepHz = settings.lastStepHz.takeIf { it > 0 } ?: mode.snapHz,
            rfSquelchDb = settings.lastRfSquelchDb
        )
        // 建通道不算"跨段"：把当前频段记下来，否则第一次微调就会把手选步进改掉
        BandPlan.nameFor(freq)?.let { autoBandByVfo[id] = it }
        _uiState.value = st.copy(vfos = st.vfos + vfo, selectedVfoId = id, editingVfoId = id)
        applyVfoSettings(vfo)
        // 通道数量变了要落盘，否则下次启动只恢复"上次关掉前存过的那一份"
        persist()
    }

    /**
     * 按快照建一条 native VFO。
     *
     * 启动恢复与应用通道分组**共用这一份**：两处各写一遍必然漏字段
     * （历史上快照的列序就在两处编码里分过叉）。带宽可能因为换过模式而越界，
     * 先夹到当前模式的合法范围，否则 native 会拒。
     */
    private fun vfoFromSnapshot(sv: SavedVfo, slot: Int): VfoState? {
        val mode = DemodMode.entries.firstOrNull { it.id == sv.modeId } ?: DemodMode.NFM
        val bw = sv.bandwidthHz.coerceIn(mode.minBw, mode.maxBw)
        val vid = SdrNative.vfoAdd(sv.freqHz.toDouble(), mode.nativeId, bw.toDouble())
        if (vid <= 0) return null
        // 其余参数由调用方的 forEach { applyVfoSettings } 统一下发
        return VfoState(
            id = vid,
            slot = slot,
            freqHz = sv.freqHz,
            mode = mode,
            bandwidthHz = bw,
            volume = sv.volume,
            squelchDb = sv.squelchDb,
            rfSquelchDb = sv.rfSquelchDb,
            muted = sv.muted,
            deempMode = sv.deempMode,
            stereo = sv.stereo,
            lowPass = sv.lowPass,
            highPass = sv.highPass,
            rds = sv.rds,
            stepHz = sv.stepHz.takeIf { it > 0 } ?: mode.snapHz,
            delayMs = sv.delayMs,
            nfmLowPass = sv.nfmLowPass,
            agcAttackMs = sv.agcAttackMs,
            agcDecayMs = sv.agcDecayMs,
            carrierAgc = sv.carrierAgc,
            cwToneHz = sv.cwToneHz,
            noiseBlanker = sv.noiseBlanker,
            noiseBlankerLevel = sv.noiseBlankerLevel,
            colorIndex = sv.colorIndex,
            ifNrOn = sv.ifNrOn,
            ifNrPreset = sv.ifNrPreset,
            squelchMode = sv.squelchMode,
            ctcssTone = sv.ctcssTone
        )
    }

    fun removeVfo(id: Int) {
        val st = _uiState.value
        if (st.vfos.size <= 1) return
        // 通道没了，它的录制器也得收摊：否则文件一直开着、线程还在空转拉数据
        recorders.remove(id)?.let { runCatching { it.stop() } }
        if (SdrNative.available) runCatching { SdrNative.vfoRemove(id) }
        val left = st.vfos.filterNot { it.id == id }
        val sel = if (st.selectedVfoId == id) left.first().id else st.selectedVfoId
        _uiState.value = st.copy(
            vfos = left,
            selectedVfoId = sel,
            // 删掉的就是正在编辑的那个 → 回到"全部锁定"，绝不能留一个指向空气的 id
            editingVfoId = if (st.editingVfoId == id) -1 else st.editingVfoId,
            channelRec = if (st.channelRec.vfoId == id) {
                st.channelRec.copy(active = false, elapsedMs = 0L)
            } else st.channelRec
        )
        persist()
    }

    /**
     * 选中通道，并把它设为**可编辑**。
     *
     * 语义：选中 = 解锁。凡是"用户明确指向某个通道"的动作（点通道条、点频谱上的标记、
     * 新建、恢复快照）都走这里，所以这些入口之后立刻就能拖动。
     */
    fun selectVfo(id: Int) {
        // ADS-B 模式没有"可操作的通道"：整段 2 MHz 归解码器。
        // 选中 = 解锁，一解锁瀑布上的拖动就会把它唤醒（出声）并搬走硬件中心，解码立刻断。
        if (_uiState.value.adsbMode) return
        val st = _uiState.value
        if (st.vfos.none { it.id == id }) return
        _uiState.value = st.copy(selectedVfoId = id, editingVfoId = id)
        // 监听中的消费者（SSTV 等）要跟着换通道，否则会一直解上一个频点
        sstv.retargetRadioChannel()
    }

    /**
     * 通道条上的点击：点未解锁的 → 解锁它（其余自动锁定）；
     * 点已解锁的同一个 → 取消解锁（全部锁定），但面板仍显示它，方便查看参数。
     */
    fun toggleEditingVfo(id: Int) {
        // ADS-B 模式下通道条只是"展示"，点它不能解锁 —— 解锁后的下一步通常就是拖动调频
        if (_uiState.value.adsbMode) return
        val st = _uiState.value
        val vfo = st.vfos.firstOrNull { it.id == id } ?: return

        // 通道的调谐点落在当前跨度之外时，先把瀑布搬过去。
        // 否则点了只是"选中"，频谱上依然看不到它 —— 用户会以为点击没生效。
        if (vfo.freqHz < st.view.startHz || vfo.freqHz > st.view.endHz) {
            val placed = placeCenterTuning(st, vfo.freqHz)
            _uiState.value = st.copy(
                hwCenterHz = placed.hwCenter,
                view = ViewState(clampViewCenter(placed.viewCenter, st.view.spanHz), st.view.spanHz)
            )
            pushCenter(placed.hwCenter)
            persist()
        }

        val cur = _uiState.value
        _uiState.value = if (cur.editingVfoId == id) {
            cur.copy(editingVfoId = -1, selectedVfoId = id)
        } else {
            cur.copy(editingVfoId = id, selectedVfoId = id)
        }
    }

    /**
     * 推一次电平（20fps）。只读 native 的电平 getter，不碰 uiState。
     *
     * 连着的时候才推；断开时清空，免得电平条停在最后一帧的数值上——
     * 那个数字看着像"还有信号"，比空着更误导。
     */
    private fun publishLevels() {
        val st = _uiState.value
        if (st.connection != ConnectionState.Connected || !SdrNative.available || st.vfos.isEmpty()) {
            if (_levels.value.isNotEmpty()) _levels.value = emptyMap()
            if (_rawLevels.value.isNotEmpty()) _rawLevels.value = emptyMap()
            if (_levelsLR.value.isNotEmpty()) _levelsLR.value = emptyMap()
            if (_mixLevel.value != (-140f to -140f)) _mixLevel.value = -140f to -140f
            return
        }
        val m = HashMap<Int, Float>(st.vfos.size * 2)
        val raw = HashMap<Int, Float>(st.vfos.size * 2)
        val lr = HashMap<Int, Pair<Float, Float>>(st.vfos.size * 2)
        for (v in st.vfos) {
            m[v.id] = runCatching { SdrNative.vfoLevel(v.id) }.getOrDefault(-140f)
            raw[v.id] = runCatching { SdrNative.vfoRawLevel(v.id) }.getOrDefault(-140f)
            lr[v.id] = runCatching {
                SdrNative.vfoChannelLevel(v.id, 0, false) to
                    SdrNative.vfoChannelLevel(v.id, 1, false)
            }.getOrDefault(-140f to -140f)
        }
        _levels.value = m
        _rawLevels.value = raw
        _levelsLR.value = lr
        // 混音总线电平：没有通道时归零，避免总推子那一列停在上一次的读数上
        _mixLevel.value = runCatching {
            SdrNative.mixLevel(0) to SdrNative.mixLevel(1)
        }.getOrDefault(-140f to -140f)
    }

    // ---------------------------------------------------------------- 总音量

    /** 读一次系统媒体音量（进调音台、或用户按音量键时刷新界面）。 */
    fun refreshMasterVolume() {
        val v = runCatching {
            val am = app.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            am?.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) ?: 0
        }.getOrDefault(0)
        if (_masterMuted.value) {
            // 静音期间系统音量是 0，不能拿它覆盖记住的档位——否则推子会被拉到底。
            // 只有用户用音量键把它抬起来，才认为他解除了静音。
            if (v > 0) {
                _masterMuted.value = false
                masterVolumeBeforeMute = v
                _masterVolume.value = v
            }
            return
        }
        if (_masterVolume.value != v) { _masterVolume.value = v }
    }

    /**
     * 设置系统媒体音量（档位）。
     *
     * 静音状态下拖动推子视为"我要这个音量"，会顺带解除静音；静音本身不改档位，
     * 只把系统音量压到 0，所以推子位置在按静音时不动。
     */
    fun setMasterVolume(step: Int) {
        val max = masterVolumeMax
        val v = step.coerceIn(0, max)
        val wasMuted = _masterMuted.value
        if (v > 0) {
            _masterMuted.value = false
            masterVolumeBeforeMute = v
        }
        // 从静音里拖出来时系统音量还是 0，即使档位没变也必须重下一次
        if (!wasMuted && _masterVolume.value == v) return
        runCatching {
            val am = app.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                ?: return@runCatching
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, v, 0)
        }
        _masterVolume.value = v
    }

    /** 总推子静音：记下当前档位再归零，再点一次恢复。 */
    fun toggleMasterMute() {
        if (_masterMuted.value) {
            // 解除静音：恢复到静音前的档位，推子本来就还停在那个位置
            val restore = if (masterVolumeBeforeMute > 0) masterVolumeBeforeMute else masterVolumeMax / 2
            _masterMuted.value = false
            _masterVolume.value = restore
            runCatching {
                val am = app.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                    ?: return@runCatching
                am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, restore, 0)
            }
        } else {
            // 静音：只把系统音量压到 0，档位照记，推子不动
            masterVolumeBeforeMute =
                if (_masterVolume.value > 0) _masterVolume.value else masterVolumeMax / 2
            _masterMuted.value = true
            runCatching {
                val am = app.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                    ?: return@runCatching
                am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, 0, 0)
            }
        }
    }

    /**
     * 内录：把送去扬声器的最终混音录成文件。
     *
     * 抽头在混音之后、系统音量之前，所以它跟着各通道的推子/静音/独奏走，
     * 但不受总推子（手机音量）和总静音影响——和真实调音台的录音输出一致。
     */
    fun toggleMasterRecording() {
        val st = _uiState.value
        val key = MASTER_REC_KEY
        recorders[key]?.let { r ->
            val tree = treeUri()
            r.stop()
            recorders.remove(key)
            recStartedAt.remove(key)
            val staged = r.file?.absolutePath.orEmpty()
            val finalPath = r.location ?: staged
            _uiState.value = _uiState.value.copy(
                channelRec = st.channelRec.copy(
                    active = false,
                    elapsedMs = 0L,
                    path = finalPath,
                    copyFailed = tree != null && r.copyFailed
                ),
                channelRecordingIds = _uiState.value.channelRecordingIds - key
            )
            if (tree != null && finalPath == staged && staged.isNotEmpty()) {
                viewModelScope.launch(Dispatchers.IO) {
                    val deadline = System.currentTimeMillis() + 30_000
                    while (System.currentTimeMillis() < deadline && r.location == staged &&
                        !r.copyFailed
                    ) {
                        delay(200)
                    }
                    val done = r.location ?: staged
                    if (done != staged || r.copyFailed) {
                        withContext(Dispatchers.Main) {
                            val s = _uiState.value
                            if (key !in s.channelRecordingIds) {
                                _uiState.value = s.copy(
                                    channelRec = s.channelRec.copy(
                                        path = done,
                                        copyFailed = r.copyFailed
                                    )
                                )
                            }
                        }
                    }
                }
            }
            return
        }
        if (st.connection != ConnectionState.Connected) return

        val format = AudioEncoders.Format.entries.firstOrNull { it.label == st.channelRec.format }
            ?: AudioEncoders.Format.WAV
        if (!AudioEncoders.isAvailable(format)) return
        // 混音总线是 48 kHz，内录只按这个速率写文件
        val rate = 48000

        val rec = ChannelRecorder(app)
        val tree = st.recordTreeUri?.let { runCatching { android.net.Uri.parse(it) }.getOrNull() }
        if (!rec.start(
                key, format, rate, treeUri = tree,
                mono = st.channelRec.mono,
                skipSilence = st.channelRec.skipSilence,
                master = true
            )
        ) return
        recorders[key] = rec
        recStartedAt[key] = System.currentTimeMillis()
        _uiState.value = _uiState.value.copy(
            channelRec = ChannelRecording(
                active = true,
                vfoId = key,
                fileName = rec.file?.name ?: "",
                path = rec.file?.absolutePath ?: "",
                format = format.label,
                sampleRate = rate,
                mono = st.channelRec.mono,
                skipSilence = st.channelRec.skipSilence
            ),
            channelRecordingIds = _uiState.value.channelRecordingIds + key
        )
    }

    /** 轻提示。锁定态下被拦住的操作用它告诉用户为什么没反应。 */
    fun toast(msg: String) {
        android.widget.Toast.makeText(getApplication(), msg, android.widget.Toast.LENGTH_SHORT).show()
    }

    /** 该通道当前是否可编辑。锁定态下所有参数改动都必须先过这一关。 */
    fun canEdit(vfoId: Int): Boolean {
        // ADS-B 模式下一律不可编辑。这一条挡住了几乎所有改频率的入口
        // （setVfoFreq / setVfoMode / setVfoBandwidth / setVfoVolume / tuneVfoByFraction…），
        // 否则一碰瀑布图就会解锁通道、出声、并把硬件中心从 1090 MHz 搬走。
        if (_uiState.value.adsbMode) return false
        return _uiState.value.editingVfoId == vfoId
    }

    /**
     * 换解调模式。
     *
     * [remote] 给卫星联动（rigctld）用：那边没有"频谱误触"的风险，通道锁不该把
     * 外部控制一起锁死；同时不落盘——跟踪一颗卫星会连着换几次，写盘没有意义。
     */
    fun setVfoMode(id: Int, mode: DemodMode, remote: Boolean = false) {
        if (!remote && !canEdit(id)) return   // 通道已锁定：忽略一切参数改动
        val st = _uiState.value
        // ADS-B 模式下一律不可改：整段带宽都归解码器，换模式会把链拆掉
        if (remote && st.adsbMode) return
        val vfo = st.vfos.firstOrNull { it.id == id } ?: return
        val bw = mode.defaultBw.coerceIn(mode.minBw, mode.maxBw)
        // 去加重按解调器默认值重置：WFM 是 50µs，其余（含 NFM）是关闭。
        // 换模式时不碰立体声/低通/RDS —— 那是用户的选择，只对 WFM 有意义。
        val dfltDeemp = if (mode == DemodMode.WFM) DeempMode.US50.id else DeempMode.NONE.id
        val updated = vfo.copy(
            mode = mode,
            bandwidthHz = bw,
            deempMode = dfltDeemp,
            // 解调器参数同样回默认：这些是构造参数，换模式等于换了一个解调器，
            // 把上一模式的 AGC 时间常数带过去没有意义。
            nfmLowPass = true,
            agcAttackMs = mode.defaultAgcAttackMs,
            agcDecayMs = 5f,
            carrierAgc = false,
            cwToneHz = 800
        )
        _uiState.value = st.copy(vfos = st.vfos.map { if (it.id == id) updated else it })
        if (SdrNative.available) {
            // 顺序：先设带宽再换模式。换模式会重建链，重建时用的是当前带宽
            SdrNative.vfoSetBandwidth(id, bw.toDouble())
            SdrNative.vfoSetMode(id, mode.nativeId)
            // 换模式会重建链，重建时读的是 native 里存的上一个档位——这里立刻纠正
            SdrNative.vfoSetDeempMode(id, updated.deempMode)
            if (mode.nfmLowPassEditable) SdrNative.vfoSetNfmLowPass(id, updated.nfmLowPass)
            if (mode.agcEditable) {
                SdrNative.vfoSetAgc(id, updated.agcAttackMs, updated.agcDecayMs, updated.carrierAgc)
                if (mode.cwToneEditable) SdrNative.vfoSetCwTone(id, updated.cwToneHz.toFloat())
            }
        }
        if (!remote) persist()
    }

    fun setVfoBandwidth(id: Int, hz: Int, remote: Boolean = false) {
        if (!remote && !canEdit(id)) return   // 通道已锁定：忽略一切参数改动
        val st = _uiState.value
        if (remote && st.adsbMode) return
        val vfo = st.vfos.firstOrNull { it.id == id } ?: return
        val bw = hz.coerceIn(vfo.mode.minBw, vfo.mode.maxBw)
        if (bw == vfo.bandwidthHz) return
        _uiState.value = st.copy(vfos = st.vfos.map { if (it.id == id) it.copy(bandwidthHz = bw) else it })
        if (SdrNative.available) SdrNative.vfoSetBandwidth(id, bw.toDouble())
        if (!remote) persist()
    }

    /**
     * 通道音量。
     *
     * [force] 供调音台这类"明确对着某通道操作"的界面使用：那里没有频谱误触风险，
     * 通道锁不该把推子一起锁死。
     */
    /**
     * 通道音量。
     *
     * 与静音**彼此独立**：静音期间拖推子只改电平，不解除静音——解除只能由用户
     * 按静音按钮，否则拖动过程中声音会从 0 突然跳到推子的位置。
     * （总推子不同，它直接跟随系统音量，拖动即为明确设音量。）
     */
    fun setVfoVolume(id: Int, v: Float, force: Boolean = false) {
        if (!force && !canEdit(id)) return   // 通道已锁定：忽略一切参数改动
        val st = _uiState.value
        _uiState.value = st.copy(vfos = st.vfos.map { if (it.id == id) it.copy(volume = v) else it })
        if (SdrNative.available) SdrNative.vfoSetVolume(id, v)
        persist()
    }

    /**
     * FM IF 噪声抑制。
     *
     * 只对 NFM / WFM 生效：NFM 用 [preset]（0=NOAA APT / 1=Voice / 2=Narrow Band），
     * WFM 在 native 侧固定用 Broadcast(32)。
     */
    fun setVfoIfNr(id: Int, on: Boolean, preset: Int) {
        if (!canEdit(id)) return
        val st = _uiState.value
        val p = preset.coerceIn(0, 2)
        _uiState.value = st.copy(
            vfos = st.vfos.map { if (it.id == id) it.copy(ifNrOn = on, ifNrPreset = p) else it }
        )
        if (SdrNative.available) SdrNative.vfoSetIfNr(id, on, p)
        persist()
    }

    /**
     * 功率静噪门限。口径：
     * `10*log10(平均幅度)`，范围 -100..0 dB，-100 等于不静音。
     *
     * 判决在 IF 链上（解调前），整块通过或整块置零，没有回差与渐变。
     */
    fun setVfoRfSquelch(id: Int, db: Float) {
        if (!canEdit(id)) return   // 通道已锁定：忽略一切参数改动
        val st = _uiState.value
        val v = db.coerceIn(-100f, 0f)
        _uiState.value = st.copy(vfos = st.vfos.map { if (it.id == id) it.copy(rfSquelchDb = v) else it })
        if (SdrNative.available) SdrNative.vfoSetRfSquelch(id, v)
        settings.lastRfSquelchDb = v
        persist()
    }

    /**
     * 静噪模式：0=Off / 1=Power / 2=CTCSS (Mute) / 3=CTCSS (Decode)。
     *
     * 切到 CTCSS 会改动 AF 链拓扑（插入/移除检测块），由 native 侧重建该通道。
     *
     * 从别的模式切到功率静噪时，门限自动落在当前电平之上 1 dB：刚好盖住底噪的
     * 正常浮动，又不会把弱信号一起挡掉；想放宽再往下拖。
     * 电平还没读到时不动门限，避免把门限锁到最紧。
     */
    fun setVfoSquelchMode(id: Int, mode: Int) {
        if (!canEdit(id)) return
        val m = mode.coerceIn(0, 3)
        val st = _uiState.value
        val cur = st.vfos.firstOrNull { it.id == id } ?: return
        val levelValid = cur.rfLevelDb > NO_LEVEL_DB
        val thr = if (m == 1 && cur.squelchMode != 1 && levelValid) {
            (cur.rfLevelDb + SQUELCH_ON_MARGIN_DB).coerceIn(SQUELCH_SLIDER_MIN_DB, 0f)
        } else {
            cur.rfSquelchDb
        }
        _uiState.value = st.copy(vfos = st.vfos.map {
            if (it.id == id) it.copy(squelchMode = m, rfSquelchDb = thr) else it
        })
        if (SdrNative.available) {
            if (thr != cur.rfSquelchDb) SdrNative.vfoSetRfSquelch(id, thr)
            SdrNative.vfoSetSquelchMode(id, m, cur.ctcssTone)
        }
        if (thr != cur.rfSquelchDb) settings.lastRfSquelchDb = thr
        persist()
    }

    /** CTCSS 音调（-2 = Any，0..50 = 标准音调）；Mute 模式下不匹配就静音。 */
    fun setVfoCtcssTone(id: Int, tone: Int) {
        if (!canEdit(id)) return
        val st = _uiState.value
        val cur = st.vfos.firstOrNull { it.id == id } ?: return
        _uiState.value = st.copy(vfos = st.vfos.map {
            if (it.id == id) it.copy(ctcssTone = tone) else it
        })
        if (SdrNative.available) SdrNative.vfoSetSquelchMode(id, cur.squelchMode, tone)
        persist()
    }

    /**
     * 静音：只让扬声器闭嘴。
     *
     * **不是静噪**：解调照常跑，录制抽头在静音之前取数，所以"静音 + 录制"能后台录。
     */
    // ---------------------------------------------------------------- IQ 录制 / 发射

    /** 发射文件取自 IQ 录制的暂存目录（还没被搬到 SAF 的那批）。 */
    private fun txDir(): File = RecordStorage.defaultDir(app)

    /**
     * 外部文件发射用的缓存目录。
     *
     * **绝不能放在 `files/recordings/` 下**：那会被 [refreshTxFiles] 与录制文件列表扫进来，
     * 于是每发一次外部文件，列表里就多出一条"副本"——用户删掉它，正在发的就没数据了。
     * 放在 `cacheDir/tx-temp/` 里，系统空间紧张时还能自己回收。
     */
    private fun txTempDir(): File = File(app.cacheDir, "tx-temp").apply { mkdirs() }

    /** 当前选中但还没复制到本地缓存的外部文件（`content://`，native 读不了）。 */
    private var pendingExternal: RecordingFile? = null

    private var prepJob: Job? = null

    private fun sidecarOf(wavName: String): File =
        File(txDir(), RecordingFiles.sidecarName(wavName))

    private fun readSidecarFreq(wavName: String): Long? = runCatching {
        val f = sidecarOf(wavName)
        if (!f.exists()) { return null }
        org.json.JSONObject(f.readText()).optLong("freqHz", 0L).takeIf { it > 0L }
    }.getOrNull()

    /**
     * 把录制参数写到同名 .json。
     *
     * 文件名里的频率在改名之后就没了，所以参数必须有独立载体——
     * 发射要按录制时的频率和采样率走，跟当前瀑布图看哪儿无关。
     */
    /**
     * 把同名 `.json` 也复制到 SAF 目录，成功后删掉私有目录那份，避免留下孤儿参数。
     *
     * 失败不影响录制本身：主体文件已经在自定义目录里，只是这次没有参数，
     * 下次发射还能靠文件名兜底（见 [RecordingFiles.freqFromName]）。
     */
    private fun publishSidecar(ctx: android.content.Context, tree: android.net.Uri, name: String) {
        val src = sidecarOf(name)
        if (!src.exists()) return
        runCatching {
            val uri = RecordStorage.copyInto(
                ctx, tree, RecordingFiles.sidecarName(name), src.length()
            ) { src.inputStream() }
            if (uri != null) src.delete() else Log.w("SdrController", "sidecar publish failed: $name")
        }
    }

    private fun writeSidecar(wavName: String, freqHz: Long, sampleRate: Int) {
        runCatching {
            sidecarOf(wavName).writeText(
                org.json.JSONObject()
                    .put("freqHz", freqHz)
                    .put("sampleRate", sampleRate)
                    .toString()
            )
        }
    }

    /** 重新扫描可发射的录音。进发射面板、录完、连接时都会调。 */
    fun refreshTxFiles() {
        val list = runCatching {
            txDir().listFiles { f -> f.isFile && f.name.endsWith(".wav", true) }
                ?.sortedByDescending { it.lastModified() }
                ?.map { f ->
                    // 优先读 sidecar（改名后仍然有效），没有再退回文件名解析
                    val hz = readSidecarFreq(f.name)
                        ?: RecordingFiles.freqFromName(f.name)
                    TxFile(f.name, f.length(), hz, f.lastModified())
                }
                .orEmpty()
        }.getOrDefault(emptyList())
        val cur = _uiState.value.tx
        val names = list.map { it.name }
        // 选择可能是外部目录里的文件（不在这个列表里），别因为刷新就把它冲掉：
        // 冲掉之后按钮会去发列表第一条，用户按了一次"发射"却发出另一段录音。
        val selected = cur.selected?.takeIf { it in names }
            ?: if (cur.selectedPath != null || pendingExternal != null) cur.selected
            else names.firstOrNull()
        _uiState.value = _uiState.value.copy(
            tx = cur.copy(
                files = list,
                selected = selected,
                // 大小必须跟着选中项一起更新：重放标题行要显示「已选 · 594.8 MB」，
                // 漏了这里就会永远显示 0 B（外部文件的走向另由 txSelectExternal 赋值）
                selectedBytes = list.firstOrNull { it.name == selected }?.bytes ?: cur.selectedBytes
            )
        )
    }

    /** 录制刚结束时置上，UI 据此弹重命名对话框。 */
    fun promptRename(name: String) {
        _uiState.value = _uiState.value.copy(
            tx = _uiState.value.tx.copy(pendingRename = name)
        )
    }

    fun dismissRename() {
        _uiState.value = _uiState.value.copy(
            tx = _uiState.value.tx.copy(pendingRename = null)
        )
    }

    /**
     * 重命名录音（.wav 自动补）。返回错误文案，null 表示成功。
     *
     * 走 [RecordingFiles.rename]，所以同名 `.json` 会跟着一起改名——
     * 只改 wav 的后果是"改完名就发不出去了"（频率跟着旧名字）。
     */
    fun renameTxFile(old: String, input: String): String? {
        val src = File(txDir(), old)
        if (!src.exists()) { return tr("源文件不存在") }
        val file = RecordingFile(
            name = old,
            sizeBytes = src.length(),
            modified = src.lastModified(),
            location = src.absolutePath,
            external = false,
            mime = RecordStorage.mimeOf(old),
            origin = tr("应用目录")
        )
        return when (val r = RecordingFiles.rename(app, file, input)) {
            is RenameOutcome.Error -> r.message
            is RenameOutcome.Ok -> {
                _uiState.value = _uiState.value.copy(
                    tx = _uiState.value.tx.copy(pendingRename = null, selected = r.name)
                )
                refreshTxFiles()
                null
            }
            is RenameOutcome.SidecarLost -> {
                // 文件能发（名字里还有频率时照样能发），但参数丢了。改名算成功，
                // 只把提醒放在 error 上——判失败会让用户以为名字没改。
                _uiState.value = _uiState.value.copy(
                    tx = _uiState.value.tx.copy(
                        pendingRename = null,
                        selected = r.name,
                        error = tr("已改名，但参数文件没跟上")
                    )
                )
                refreshTxFiles()
                null
            }
        }
    }

    // ---------------------------------------------------------------- 对讲（PTT）

    private var pttRecorder: android.media.AudioRecord? = null
    private var pttJob: Job? = null

    /**
     * 当前通道用哪套调制参数。
     *
     * 频偏/音频带宽/预加重全部由模式决定（NFM 2.5k、WFM 75k、AM 深度 0.9），
     * 不在 Kotlin 侧算——算错了就是超占带宽。
     */
    private fun pttMode(): Pair<Int, String?>? {
        val st = _uiState.value
        if (st.connection != ConnectionState.Connected) { return null }
        if (!st.source.canTransmit) {
            return 0 to tr("{name} 仅接收，无发射链路", "name" to st.source.kind.displayName)
        }
        val mode = st.selectedVfo?.mode ?: return null
        return when (mode) {
            DemodMode.NFM -> 0 to null
            DemodMode.WFM -> 1 to null
            DemodMode.AM, DemodMode.DSB -> 2 to null
            else -> 0 to tr("{mode} 不支持对讲（限 NFM/WFM/AM）", "mode" to mode.label)
        }
    }

    /**
     * 无线电发射总开关。
     *
     * 打开前必须已经过一遍安全须知（界面那一侧负责弹窗，这里只管状态）。
     * 关掉时**立刻停发**：正按着 PTT 的、正在发 SSTV 的都收摊，然后把
     * [SdrUiState.txEnabled] 置 false —— 所有发射入口随这个状态一起从界面撤掉。
     */
    fun setTxEnabled(on: Boolean) {
        if (settings.txEnabled == on) return
        settings.txEnabled = on
        _uiState.value = _uiState.value.copy(txEnabled = on)
        if (!on) {
            if (_uiState.value.tx.pttOn) pttStop()
            runCatching { sstv.stopTx() }
            // 发射中的 IQ 文件也停掉：总开关关上以后不该还有东西在往外发
            runCatching { stopTx() }
        }
    }

    fun pttStart() {
        if (!_uiState.value.txEnabled) { return }
        if (_uiState.value.tx.pttOn) { return }
        val st = _uiState.value
        val vfo = st.selectedVfo
        if (vfo == null) {
            _uiState.value = st.copy(tx = st.tx.copy(pttError = tr("没有选中通道")))
            return
        }
        val plan = pttMode()
        if (plan == null) {
            _uiState.value = st.copy(tx = st.tx.copy(pttError = tr("先连接设备")))
            return
        }
        val (modeId, err) = plan
        if (err != null) {
            _uiState.value = st.copy(tx = st.tx.copy(pttError = err))
            return
        }

        val ok = runCatching {
            // 频偏档位只对 NFM 生效：WFM 必须保持 75k，传 2500 过去整条广播就废了
            val dev = if (vfo.mode == DemodMode.NFM) st.tx.nfmDevHz else 0
            // 第三个参数（native 的 vgaGain 槽位）按源解释：HackRF = TX VGA dB；
            // PlutoSDR = 发射衰减幅度 dB（0 最大输出）。amp 仅 HackRF 有。
            val pluto = st.source.kind == SourceKind.PLUTOSDR
            // 频率微调只作用于对讲：IQ 回放必须严格按文件头里的中心频率发
            SdrNative.pttStart(
                modeId,
                vfo.freqHz,
                if (pluto) st.tx.plutoAttenDb else st.tx.vgaGainDb,
                if (pluto) false else st.tx.amp,
                st.tx.levelPercent,
                dev,
                st.tx.ctcssIdx,
                st.tx.testTone,
                st.tx.freqTrimHz
            )
        }.getOrDefault(false)
        if (!ok) {
            _uiState.value = _uiState.value.copy(tx = _uiState.value.tx.copy(pttError = tr("发射启动失败")))
            return
        }
        _uiState.value = _uiState.value.copy(tx = _uiState.value.tx.copy(pttOn = true, pttError = null))
        startMic()
    }

    fun pttStop() {
        if (!_uiState.value.tx.pttOn) { return }
        stopMic()
        runCatching { SdrNative.pttStop() }
        _uiState.value = _uiState.value.copy(tx = _uiState.value.tx.copy(pttOn = false))
    }

    /** 48k 单声道浮点采集，读一块推一块。 */
    private fun startMic() {
        stopMic()
        pttJob = viewModelScope.launch(Dispatchers.IO) {
            val rate = 48_000
            val minBuf = android.media.AudioRecord.getMinBufferSize(
                rate,
                android.media.AudioFormat.CHANNEL_IN_MONO,
                android.media.AudioFormat.ENCODING_PCM_FLOAT
            ).coerceAtLeast(4096)
            val rec = runCatching {
                android.media.AudioRecord(
                    // VOICE_COMMUNICATION 自带回声消除/降噪，对讲场景比 MIC 合适
                    android.media.MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    rate,
                    android.media.AudioFormat.CHANNEL_IN_MONO,
                    android.media.AudioFormat.ENCODING_PCM_FLOAT,
                    minBuf * 2
                )
            }.getOrNull()
            if (rec == null || rec.state != android.media.AudioRecord.STATE_INITIALIZED) {
                runCatching { rec?.release() }
                _uiState.value = _uiState.value.copy(
                    tx = _uiState.value.tx.copy(pttOn = false, pttError = tr("麦克风打不开"))
                )
                runCatching { SdrNative.pttStop() }
                return@launch
            }
            pttRecorder = rec
            rec.startRecording()
            val buf = FloatArray(960)   // 20ms @48k
            try {
                while (isActive) {
                    val n = rec.read(buf, 0, buf.size, android.media.AudioRecord.READ_BLOCKING)
                    if (n > 0) {
                        SdrNative.pttPush(buf, n)
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { rec.stop() }
                runCatching { rec.release() }
                if (pttRecorder === rec) { pttRecorder = null }
            }
        }
    }

    private fun stopMic() {
        pttJob?.cancel()
        pttJob = null
        runCatching { pttRecorder?.stop() }
        runCatching { pttRecorder?.release() }
        pttRecorder = null
    }

    fun setTxListOpen(open: Boolean) {
        _uiState.value = _uiState.value.copy(
            tx = _uiState.value.tx.copy(listOpen = open)
        )
    }

    fun selectTxFile(name: String) {
        val cur = _uiState.value
        val bytes = cur.tx.files.firstOrNull { it.name == name }?.bytes ?: 0L
        _uiState.value = cur.copy(
            tx = cur.tx.copy(selected = name, selectedBytes = bytes, error = null)
        )
    }

    fun setTxGain(db: Int) {
        _uiState.value = _uiState.value.copy(tx = _uiState.value.tx.copy(vgaGainDb = db.coerceIn(0, 47)))
        persist()
    }

    /** PlutoSDR 发射衰减幅度（0–89 dB，0 为最大输出）。 */
    fun setTxPlutoAtten(db: Int) {
        _uiState.value = _uiState.value.copy(tx = _uiState.value.tx.copy(plutoAttenDb = db.coerceIn(0, 89)))
        persist()
    }

    /**
     * 发射音量（0~100）：AGC 的目标电平。
     *
     * 发射中也能调——native 侧的 AGC 会在几十毫秒内跟到新目标，
     * 所以"按住说话"的当下就能听出差别，不用松手再试。
     */
    fun setTxLevel(percent: Int) {
        val p = percent.coerceIn(5, 100)
        _uiState.value = _uiState.value.copy(tx = _uiState.value.tx.copy(levelPercent = p))
        if (SdrNative.available && _uiState.value.tx.pttOn) {
            runCatching { SdrNative.pttSetLevel(p) }
        }
        persist()
    }

    /**
     * 对讲发射频率微调（±15kHz）：用来补 HackRF 的晶振误差。
     *
     * 正在发射时直接改 LO，不用松手重按——找正确频点时按住不放滑滑块，
     * 对讲机什么时候出声那个点就是要补的偏差。
     */
    fun setTxFreqTrim(hz: Int) {
        val v = hz.coerceIn(-15_000, 15_000)
        _uiState.value = _uiState.value.copy(tx = _uiState.value.tx.copy(freqTrimHz = v))
        if (SdrNative.available && _uiState.value.tx.pttOn) {
            runCatching { SdrNative.pttSetTrim(v) }
        }
        persist()
    }

    /**
     * NFM 频偏档位：跟着对讲机的信道宽度走（12.5k/20k/25k → 2.5k/4k/5k）。
     *
     * 下一轮按 PTT 才生效——频偏在 pttStart 时算进调制系数，改配置需要重开。
     */
    fun setNfmDev(hz: Int) {
        _uiState.value = _uiState.value.copy(tx = _uiState.value.tx.copy(nfmDevHz = hz.coerceIn(1_000, 7_500)))
        persist()
    }

    /** CTCSS 亚音下标（0 = 关闭）。同样在下次 pttStart 生效。 */
    fun setCtcssIdx(idx: Int) {
        // 上界是 38（0=关闭 + 38 个 EIA 频点），写成 39 会滑到一个空档：
        // 界面显示"关闭"、native 侧按越界拒发，等于悄悄不发亚音。
        _uiState.value = _uiState.value.copy(tx = _uiState.value.tx.copy(ctcssIdx = idx.coerceIn(0, 38)))
        persist()
    }

    /** 1kHz 测试音：只影响下一次按住说话。 */
    fun setTestTone(on: Boolean) {
        _uiState.value = _uiState.value.copy(tx = _uiState.value.tx.copy(testTone = on))
    }

    /** AGC 实时状态：[0] 输入 [1] 输出（dBFS）[2] 增益（dB）；没在发射时返回 null。 */
    fun pttStats(): FloatArray? {
        if (!SdrNative.available || !_uiState.value.tx.pttOn) { return null }
        return runCatching { SdrNative.pttStats() }.getOrNull()
    }

    fun setTxAmp(on: Boolean) {
        _uiState.value = _uiState.value.copy(tx = _uiState.value.tx.copy(amp = on))
        persist()
    }

    /**
     * 发射当前选中的录音。
     *
     * 频率/采样率**一律用录制时的**（采样率 native 从 WAV 头读，频率从这里传），
     * 跟当前瀑布图看哪个频段无关——否则等于把录在 433 的波形从 100 发出去，必然不对。
     * HackRF 发射期间接收会停（半双工），结束后按原参数恢复；
     * PlutoSDR 全双工，接收继续运行（收发共用采样率，文件速率不同时会临时切换）。
     *
     * 路径优先用 [TxState.selectedPath]（外部文件复制出来的缓存副本），
     * 没有才回落到录制目录里的同名文件。
     */
    fun startTx() {
        val st = _uiState.value
        // 发射总开关关着就什么都不发：入口虽然已经隐藏，但按钮状态可能是旧快照
        if (!st.txEnabled) {
            _uiState.value = st.copy(tx = st.tx.copy(error = tr("发射功能未开启（菜单 → 发射）")))
            return
        }
        // RSP1 / RTL-SDR 是纯接收设备，发射链路根本不存在。界面已经把入口禁掉了，
        // 这里再挡一层：录制页的按钮状态可能来自旧状态（例如刚换过设备）。
        if (!st.source.canTransmit) {
            _uiState.value = st.copy(tx = st.tx.copy(error = tr("{name} 仅接收，无发射链路", "name" to st.source.kind.displayName)))
            return
        }
        val name = st.tx.selected
        if (name == null) {
            _uiState.value = st.copy(tx = st.tx.copy(error = tr("没有可发射的录音")))
            return
        }
        val freq = st.tx.selectedFreqHz ?: st.tx.files.firstOrNull { it.name == name }?.freqHz
        if (freq == null) {
            _uiState.value = st.copy(
                tx = st.tx.copy(
                    error = tr("缺少频率信息：无同名 .json，文件名亦无 iq_<频率>k_ 前缀")
                )
            )
            return
        }
        val path = st.tx.selectedPath ?: File(txDir(), name).absolutePath
        val pluto = st.source.kind == SourceKind.PLUTOSDR
        val ok = runCatching {
            SdrNative.txPlay(
                path,
                freq,
                if (pluto) st.tx.plutoAttenDb else st.tx.vgaGainDb,
                if (pluto) false else st.tx.amp
            )
        }.getOrDefault(false)
        _uiState.value = _uiState.value.copy(
            tx = _uiState.value.tx.copy(playing = ok, error = if (ok) null else tr("发射启动失败"))
        )
    }

    fun stopTx() {
        runCatching { SdrNative.txStop() }
        finishTx()
    }

    /**
     * 发射收尾：删缓存副本、清掉"当前发射的是谁"。
     *
     * native 播完时 `playing` 由轮询改成 false，走的是 [finishTx] 同一条路——
     * 不清的话下次点发射会去发一个已经删掉的临时文件。
     */
    private fun finishTx() {
        val st = _uiState.value
        val cachePath = txTempDir().absolutePath
        // 只删缓存副本：私有目录里的原文件不能动
        if (st.tx.selectedPath?.startsWith(cachePath) == true) {
            runCatching { File(st.tx.selectedPath).delete() }
        }
        // 注意**不清** pendingExternal：外部文件再发一次还要靠它重新复制。
        // 清了的话第二次点发射会去录制目录找同名文件，直接"发射启动失败"。
        prepJob?.cancel()
        prepJob = null
        _uiState.value = _uiState.value.copy(
            tx = _uiState.value.tx.copy(
                playing = false,
                selectedPath = null,
                selectedExternal = pendingExternal?.external == true,
                prepProgress = null,
                prepLabel = null
            )
        )
    }

    /**
     * 进录制页时清理 `cacheDir/tx-temp/` 里的孤儿文件。
     *
     * 进程被杀时复制到一半的副本没人删，攒久了白占几十上百 MB。
     * 正在发射时不动——那是正在用的数据。
     */
    fun cleanTxTemp() {
        if (_uiState.value.tx.playing) return
        runCatching { txTempDir().listFiles()?.forEach { it.delete() } }
    }

    /**
     * 选中一个要发射的文件（可以来自私有目录，也可以来自外部目录）。
     *
     * 外部文件的复制不在这一步做：选中是"我正在看这一条"，复制是"我要发了"。
     * 混在一起会让用户点一下列表就白白拷几十 MB。
     */
    fun txSelectExternal(file: RecordingFile) {
        prepJob?.cancel()
        prepJob = null
        pendingExternal = file
        _uiState.value = _uiState.value.copy(
            tx = _uiState.value.tx.copy(
                selected = file.name,
                selectedPath = if (file.external) null else file.location,
                selectedExternal = file.external,
                selectedBytes = file.sizeBytes,
                selectedFreqHz = null,
                prepProgress = null,
                prepLabel = null,
                error = null
            )
        )
        // 频率要读 sidecar（小文件），顺手在 IO 上读掉：等到按发射那一刻才发现没有，
        // 用户已经点了第二次，还得回去确认"到底哪个文件缺参数"
        viewModelScope.launch(Dispatchers.IO) {
            // 自定义目录里的文件常常没有 .json（早期版本 publish 只搬主体文件），
            // 这时按文件名里的 iq_<频率>k_ 兜底，别让用户以为文件坏了
            val hz = RecordingFiles.sidecarFreq(app, file)
                ?: RecordingFiles.freqFromName(file.name)
            withContext(Dispatchers.Main) {
                val cur = _uiState.value.tx
                if (cur.selected == file.name) {
                    _uiState.value = _uiState.value.copy(tx = cur.copy(selectedFreqHz = hz))
                }
            }
        }
    }

    /**
     * 发射按钮的统一入口：需要复制的先复制，准备好了**自动开始**。
     *
     * 外部文件（`content://`）native 读不了，必须先落到 `cacheDir/tx-temp/`。
     * 复制大文件时按 100ms 推一次进度——每读一块就更新会把主线程打满，
     * 表现是进度条一顿一顿、按钮点不动。
     */
    fun prepareTxIfNeeded() {
        val st = _uiState.value
        if (st.tx.selected == null) {
            _uiState.value = st.copy(tx = st.tx.copy(error = tr("没有可发射的录音")))
            return
        }
        if (st.tx.prepProgress != null) return   // 已经在准备，重复点不叠加

        val ext = pendingExternal
        if (ext == null) { startTx(); return }

        if (!ext.external) {
            // 私有文件：路径已知，只补一次频率（同名 json 就在旁边）
            viewModelScope.launch(Dispatchers.IO) {
                val hz = RecordingFiles.sidecarFreq(app, ext)
                withContext(Dispatchers.Main) {
                    _uiState.value = _uiState.value.copy(
                        tx = _uiState.value.tx.copy(
                            selectedPath = ext.location,
                            selectedFreqHz = hz ?: _uiState.value.tx.selectedFreqHz
                        )
                    )
                    startTx()
                }
            }
            return
        }

        prepJob?.cancel()
        prepJob = viewModelScope.launch(Dispatchers.IO) {
            val dst = File(txTempDir(), ext.name)
            runCatching { dst.delete() }
            pushPrep(0f)
            val total = ext.sizeBytes.coerceAtLeast(1L)
            var copied = 0L
            var lastPush = 0L
            val ok = runCatching {
                val input = app.contentResolver.openInputStream(Uri.parse(ext.location))
                    ?: return@runCatching false
                input.use { ins ->
                    dst.outputStream().use { out ->
                        val buf = ByteArray(1 shl 16)
                        while (isActive) {
                            val n = ins.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            copied += n
                            val now = System.currentTimeMillis()
                            if (now - lastPush >= 100L) {
                                lastPush = now
                                pushPrep((copied.toFloat() / total).coerceIn(0f, 0.99f))
                            }
                        }
                    }
                }
                true
            }.getOrDefault(false)

            // 大小对不上（provider 截断、源被改）也算失败：发半截文件比不发更糟
            val sizeOk = !ok || ext.sizeBytes <= 0L || dst.length() == ext.sizeBytes
            if (!ok || !sizeOk) {
                runCatching { dst.delete() }
                withContext(Dispatchers.Main) {
                    _uiState.value = _uiState.value.copy(
                        tx = _uiState.value.tx.copy(
                            prepProgress = null,
                            prepLabel = null,
                            error = tr("复制失败（文件可能已被移动或删除）")
                        )
                    )
                }
                return@launch
            }
            val hz = RecordingFiles.sidecarFreq(app, ext)
                ?: RecordingFiles.freqFromName(ext.name)
            withContext(Dispatchers.Main) {
                _uiState.value = _uiState.value.copy(
                    tx = _uiState.value.tx.copy(
                        selectedPath = dst.absolutePath,
                        selectedExternal = false,
                        selectedFreqHz = hz ?: _uiState.value.tx.selectedFreqHz,
                        prepProgress = null,
                        prepLabel = null
                    )
                )
                // 复制完直接发：用户按的就是"发射"，不该再按第二次
                startTx()
            }
        }
    }

    /** 取消准备：删掉半截副本，回到可发射态（选中还在，再按一次会重来）。 */
    fun cancelTxPrepare() {
        prepJob?.cancel()
        prepJob = null
        val name = pendingExternal?.name
        if (name != null) runCatching { File(txTempDir(), name).delete() }
        _uiState.value = _uiState.value.copy(
            tx = _uiState.value.tx.copy(prepProgress = null, prepLabel = null)
        )
    }

    /** 准备进度：只在 0..1 之间，且不写到 100%（100% 留给"已开始发射"）。 */
    private fun pushPrep(p: Float) {
        _uiState.value = _uiState.value.copy(
            tx = _uiState.value.tx.copy(
                prepProgress = p,
                prepLabel = tr("准备中 {p}%", "p" to (p * 100).toInt())
            )
        )
    }

    fun deleteTxFile(name: String) {
        val src = File(txDir(), name)
        val f = RecordingFile(
            name = name,
            sizeBytes = runCatching { src.length() }.getOrDefault(0L),
            modified = runCatching { src.lastModified() }.getOrDefault(0L),
            location = src.absolutePath,
            external = false,
            mime = RecordStorage.mimeOf(name),
            origin = tr("应用目录")
        )
        // 成组删除：只删 wav 会留下孤儿 json，下次同名录制时把旧频率喂给发射
        RecordingFiles.delete(app, f)
        refreshTxFiles()
    }

    /** 扬声器输出延迟（毫秒）。0 = 关闭，>0 时夹到 10~20000。只影响播放，录音不受影响。 */
    fun setVfoDelay(id: Int, ms: Int) {
        if (!canEdit(id)) return   // 通道已锁定：忽略一切参数改动
        val clamped = if (ms <= 0) 0 else ms.coerceIn(10, 20_000)
        val st = _uiState.value
        _uiState.value = st.copy(vfos = st.vfos.map { if (it.id == id) it.copy(delayMs = clamped) else it })
        if (SdrNative.available) runCatching { SdrNative.vfoSetDelay(id, clamped) }
        persist()
    }

    /**
     * 通道静音。[force] 同 [setVfoVolume]：调音台不参与通道锁的误触保护。
     *
     * 只有这里能改静音状态：调音量、独奏之外的操作都不会顺手把它打开。
     */
    fun setVfoMuted(id: Int, muted: Boolean, force: Boolean = false) {
        if (!force && !canEdit(id)) return   // 通道已锁定：忽略一切参数改动
        val st = _uiState.value
        _uiState.value = st.copy(vfos = st.vfos.map { if (it.id == id) it.copy(muted = muted) else it })
        // 出带的通道本来就没有数据，用户取消静音也不该放开（否则听到的是纯噪声）
        val v = _uiState.value.vfos.firstOrNull { it.id == id }
        if (SdrNative.available) SdrNative.vfoSetMuted(id, muted || v?.outOfBand == true)
        persist()
    }

    /** 单声道录制（只对 WAV 生效）。 */
    fun setChannelRecMono(on: Boolean) {
        val st = _uiState.value
        _uiState.value = st.copy(channelRec = st.channelRec.copy(mono = on))
        persist()
    }

    /** 忽略静音：整块全零时不写入。 */
    fun setChannelRecSkipSilence(on: Boolean) {
        val st = _uiState.value
        _uiState.value = st.copy(channelRec = st.channelRec.copy(skipSilence = on))
        persist()
    }

    /** 选择通道音频录制的格式/采样率（未录制时也能改，作为下次的默认值）。 */
    fun setChannelRecFormat(format: AudioEncoders.Format, rate: Int) {
        val st = _uiState.value
        _uiState.value = st.copy(
            channelRec = st.channelRec.copy(format = format.label, sampleRate = rate)
        )
    }

    /**
     * 开始/停止**当前选中通道**的音频录制。
     *
     * 其它通道的录制不受影响——每通道一个录制器，可以同时录多路。
     */
    fun toggleChannelRecording() {
        val vfo = _uiState.value.selectedVfo ?: return
        toggleChannelRecording(vfo.id)
    }

    /**
     * 开始/停止**指定通道**的音频录制。
     *
     * 每通道一个录制器，可以同时录多路；[channelRecordingIds] 只用于界面指示。
     */
    fun toggleChannelRecording(vfoId: Int) {
        val st = _uiState.value
        val vfo = st.vfos.firstOrNull { it.id == vfoId } ?: return

        recorders[vfo.id]?.let { r ->
            val tree = treeUri()
            r.stop()
            recorders.remove(vfo.id)
            recStartedAt.remove(vfo.id)
            // 停止后才知道最终落在哪：自定义目录时是 content:// URI，否则是私有目录路径
            val staged = r.file?.absolutePath.orEmpty()
            val finalPath = r.location ?: staged
            _uiState.value = _uiState.value.copy(
                channelRec = st.channelRec.copy(
                    active = false,
                    elapsedMs = 0L,
                    path = finalPath,
                    copyFailed = tree != null && r.copyFailed
                ),
                channelRecordingIds = _uiState.value.channelRecordingIds - vfo.id
            )
            // stop() 只等 1.5s，往 SD 卡搬大文件可能还没搬完，等它搬完再刷一次路径
            if (tree != null && finalPath == staged && staged.isNotEmpty()) {
                viewModelScope.launch(Dispatchers.IO) {
                    val deadline = System.currentTimeMillis() + 30_000
                    while (System.currentTimeMillis() < deadline && r.location == staged &&
                        !r.copyFailed
                    ) {
                        delay(200)
                    }
                    val done = r.location ?: staged
                    if (done != staged || r.copyFailed) {
                        withContext(Dispatchers.Main) {
                            val s = _uiState.value
                            if (!s.channelRec.active) {
                                _uiState.value = s.copy(
                                    channelRec = s.channelRec.copy(
                                        path = done,
                                        copyFailed = r.copyFailed
                                    )
                                )
                            }
                        }
                    }
                }
            }
            return
        }
        if (st.connection != ConnectionState.Connected) return

        val format = AudioEncoders.Format.entries.firstOrNull { it.label == st.channelRec.format }
            ?: AudioEncoders.Format.WAV
        if (!AudioEncoders.isAvailable(format)) return
        // Opus 编码器固定 48k，其它速率对 OGG 无意义
        val rate = if (format == AudioEncoders.Format.OGG) 48000 else st.channelRec.sampleRate

        val rec = ChannelRecorder(app)
        val tree = st.recordTreeUri?.let { runCatching { android.net.Uri.parse(it) }.getOrNull() }
        if (!rec.start(
                vfo.id, format, rate, treeUri = tree,
                mono = st.channelRec.mono,
                skipSilence = st.channelRec.skipSilence
            )
        ) return
        recorders[vfo.id] = rec
        recStartedAt[vfo.id] = System.currentTimeMillis()
        _uiState.value = _uiState.value.copy(
            channelRec = ChannelRecording(
                active = true,
                vfoId = vfo.id,
                fileName = rec.file?.name ?: "",
                path = rec.file?.absolutePath ?: "",
                format = format.label,
                sampleRate = rate,
                mono = st.channelRec.mono,
                skipSilence = st.channelRec.skipSilence
            ),
            channelRecordingIds = _uiState.value.channelRecordingIds + vfo.id
        )
    }

    /** 该通道是否正在录音频（给 VFO 选择条画指示点）。 */
    fun isChannelRecording(vfoId: Int): Boolean = recorders.containsKey(vfoId)

    /** 进入独奏前各通道的静音状态，退出时按它恢复。 */
    private var soloMutedSnapshot: Map<Int, Boolean>? = null

    /**
     * 独奏：只输出这一路，其余通道静音；再点一次恢复。
     *
     * 只作用于输出层。native 里的静音只影响播放环，录制抽头在它之前取数，
     * 所以独奏不会丢掉任何通道的录音——调音台所有控件都不影响录制内容。
     */
    fun toggleSolo(id: Int) {
        val st = _uiState.value
        if (st.soloVfoId == id) {
            val snap = soloMutedSnapshot
            val vfos = _uiState.value.vfos.map { v ->
                val was = snap?.get(v.id) ?: v.muted
                if (SdrNative.available) SdrNative.vfoSetMuted(v.id, was || v.outOfBand)
                v.copy(muted = was)
            }
            _uiState.value = _uiState.value.copy(soloVfoId = -1, vfos = vfos)
            soloMutedSnapshot = null
            persist()
            return
        }
        if (st.soloVfoId < 0 || soloMutedSnapshot == null) {
            soloMutedSnapshot = st.vfos.associate { it.id to it.muted }
        }
        val vfos = _uiState.value.vfos.map { v ->
            val m = v.id != id
            if (SdrNative.available) SdrNative.vfoSetMuted(v.id, m || v.outOfBand)
            v.copy(muted = m)
        }
        _uiState.value = _uiState.value.copy(soloVfoId = id, vfos = vfos)
        persist()
    }

    /** 各通道本次录制的起始墙钟时间，用于调音台显示时长。 */
    private val recStartedAt = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    /** 该通道本次录制已进行的毫秒数；没在录时返回 0。 */
    fun channelRecordingElapsedMs(id: Int): Long {
        val t0 = recStartedAt[id] ?: return 0L
        return (System.currentTimeMillis() - t0).coerceAtLeast(0L)
    }

    /**
     * 文件在列表里被删除/移走了，把指向它的路径清掉。
     *
     * 不清的话「分享上一个文件」和「最近一次录制」会指向一个不存在的文件，
     * 点下去只会得到一个失败的系统弹窗。
     */
    fun forgetRecording(location: String) {
        if (location.isEmpty()) return
        val st = _uiState.value
        val rec = if (st.recording.path == location) st.recording.copy(path = "") else st.recording
        val chRec = if (st.channelRec.path == location) st.channelRec.copy(path = "") else st.channelRec
        if (rec !== st.recording || chRec !== st.channelRec) {
            _uiState.value = st.copy(recording = rec, channelRec = chRec)
        }
    }

    fun setVfoDeempMode(id: Int, mode: Int) {
        if (!canEdit(id)) return   // 通道已锁定：忽略一切参数改动
        val st = _uiState.value
        _uiState.value = st.copy(vfos = st.vfos.map { if (it.id == id) it.copy(deempMode = mode) else it })
        if (SdrNative.available) SdrNative.vfoSetDeempMode(id, mode)
        persist()
    }

    // ---- 噪声抑制 / 通道配色 ----

    /**
     * 噪声抑制开关。开关会改变 IF 链的拓扑（静噪 → blanker → 解调 / 静噪 → 解调），
     * 所以必须重建 native 通道；强度只是参数，但一并重建最省事。
     */
    fun setVfoNoiseBlanker(id: Int, on: Boolean) {
        if (!canEdit(id)) return   // 通道已锁定：忽略一切参数改动
        val st = _uiState.value
        val vfo = st.vfos.firstOrNull { it.id == id } ?: return
        _uiState.value = st.copy(vfos = st.vfos.map { if (it.id == id) it.copy(noiseBlanker = on) else it })
        if (SdrNative.available) SdrNative.vfoSetNoiseBlanker(id, on, vfo.noiseBlankerLevel)
        persist()
    }

    fun setVfoNoiseBlankerLevel(id: Int, level: Float) {
        if (!canEdit(id)) return   // 通道已锁定：忽略一切参数改动
        val v = level.coerceIn(1.5f, 8f)
        val st = _uiState.value
        val vfo = st.vfos.firstOrNull { it.id == id } ?: return
        _uiState.value = st.copy(vfos = st.vfos.map { if (it.id == id) it.copy(noiseBlankerLevel = v) else it })
        if (SdrNative.available && vfo.noiseBlanker) SdrNative.vfoSetNoiseBlanker(id, true, v)
        persist()
    }

    /** 通道配色。只影响界面，不动 native。 */
    fun setVfoColor(id: Int, index: Int) {
        if (!canEdit(id)) return   // 通道已锁定：忽略一切参数改动
        val st = _uiState.value
        _uiState.value = st.copy(vfos = st.vfos.map { if (it.id == id) it.copy(colorIndex = index) else it })
        persist()
    }

    /** 瀑布时间刻度开关。 */
    fun setWaterfallTimeAxis(on: Boolean) {
        val st = _uiState.value
        _uiState.value = st.copy(display = st.display.copy(waterfallTimeAxis = on))
        persist()
    }

    /** 频率刻度单位：0=自动 1=Hz 2=kHz 3=MHz。 */
    fun setFreqUnit(unit: Int) {
        val st = _uiState.value
        _uiState.value = st.copy(display = st.display.copy(freqUnit = unit.coerceIn(0, 3)))
        persist()
    }

    /**
     * 调谐偏移（Hz）。硬件实际频率 = 显示频率 + offset。
     *
     * 只改 native 的偏移量，不动 `hwCenterHz`：界面上的频率、跨度、VFO 位置
     * 全都保持"真实频率"语义，这才是变频器用户想要的效果。
     */
    fun setTuningOffset(hz: Long) {
        val st = _uiState.value
        _uiState.value = st.copy(source = st.source.copy(tuningOffsetHz = hz))
        persist()
        if (SdrNative.available) runCatching { SdrNative.setTuningOffset(hz) }
    }

    // ---- WFM 解码选项。四项都要重建 native 链（解调器把它们做进了构造函数）----

    fun setVfoStereo(id: Int, on: Boolean) {
        if (!canEdit(id)) return   // 通道已锁定：忽略一切参数改动
        val st = _uiState.value
        _uiState.value = st.copy(vfos = st.vfos.map { if (it.id == id) it.copy(stereo = on) else it })
        if (SdrNative.available) SdrNative.vfoSetStereo(id, on)
        persist()
    }

    fun setVfoLowPass(id: Int, on: Boolean) {
        if (!canEdit(id)) return   // 通道已锁定：忽略一切参数改动
        val st = _uiState.value
        _uiState.value = st.copy(vfos = st.vfos.map { if (it.id == id) it.copy(lowPass = on) else it })
        if (SdrNative.available) SdrNative.vfoSetLowPass(id, on)
        persist()
    }

    fun setVfoHighPass(id: Int, on: Boolean) {
        if (!canEdit(id)) return   // 通道已锁定：忽略一切参数改动
        val st = _uiState.value
        _uiState.value = st.copy(vfos = st.vfos.map { if (it.id == id) it.copy(highPass = on) else it })
        if (SdrNative.available) SdrNative.vfoSetHighPass(id, on)
        persist()
    }

    // ---- NFM / AM / SSB / CW 的解调器参数 ----

    /** NFM 低通：热改，不重建链，可以边听边比较。 */
    fun setVfoNfmLowPass(id: Int, on: Boolean) {
        if (!canEdit(id)) return   // 通道已锁定：忽略一切参数改动
        val st = _uiState.value
        _uiState.value = st.copy(vfos = st.vfos.map { if (it.id == id) it.copy(nfmLowPass = on) else it })
        if (SdrNative.available) SdrNative.vfoSetNfmLowPass(id, on)
        persist()
    }

    /** AGC 攻击时间（毫秒），范围 1–200。 */
    fun setVfoAgcAttack(id: Int, ms: Float) {
        if (!canEdit(id)) return   // 通道已锁定：忽略一切参数改动
        val st = _uiState.value
        val v = ms.coerceIn(1f, 200f)
        val vfo = st.vfos.firstOrNull { it.id == id } ?: return
        _uiState.value = st.copy(vfos = st.vfos.map { if (it.id == id) it.copy(agcAttackMs = v) else it })
        if (SdrNative.available) SdrNative.vfoSetAgc(id, v, vfo.agcDecayMs, vfo.carrierAgc)
        persist()
    }

    /** AGC 释放时间（毫秒），范围 1–20。 */
    fun setVfoAgcDecay(id: Int, ms: Float) {
        if (!canEdit(id)) return   // 通道已锁定：忽略一切参数改动
        val st = _uiState.value
        val v = ms.coerceIn(1f, 20f)
        val vfo = st.vfos.firstOrNull { it.id == id } ?: return
        _uiState.value = st.copy(vfos = st.vfos.map { if (it.id == id) it.copy(agcDecayMs = v) else it })
        if (SdrNative.available) SdrNative.vfoSetAgc(id, vfo.agcAttackMs, v, vfo.carrierAgc)
        persist()
    }

    /** AM 载波 AGC。 */
    fun setVfoCarrierAgc(id: Int, on: Boolean) {
        if (!canEdit(id)) return   // 通道已锁定：忽略一切参数改动
        val st = _uiState.value
        val vfo = st.vfos.firstOrNull { it.id == id } ?: return
        _uiState.value = st.copy(vfos = st.vfos.map { if (it.id == id) it.copy(carrierAgc = on) else it })
        if (SdrNative.available) SdrNative.vfoSetAgc(id, vfo.agcAttackMs, vfo.agcDecayMs, on)
        persist()
    }

    /** CW 侧音（Hz），范围 250–1250。 */
    fun setVfoCwTone(id: Int, hz: Int) {
        if (!canEdit(id)) return   // 通道已锁定：忽略一切参数改动
        val st = _uiState.value
        val v = hz.coerceIn(250, 1250)
        _uiState.value = st.copy(vfos = st.vfos.map { if (it.id == id) it.copy(cwToneHz = v) else it })
        if (SdrNative.available) SdrNative.vfoSetCwTone(id, v.toFloat())
        persist()
    }

    fun setVfoRds(id: Int, on: Boolean) {
        if (!canEdit(id)) return   // 通道已锁定：忽略一切参数改动
        val st = _uiState.value
        _uiState.value = st.copy(
            vfos = st.vfos.map {
                if (it.id == id) it.copy(rds = on, rdsInfo = if (on) it.rdsInfo else RdsInfo()) else it
            }
        )
        if (SdrNative.available) SdrNative.vfoSetRds(id, on)
        persist()
    }

    /** 解析 native 的 RDS 状态串（字段用 \u0001 分隔，最后一位是各字段的有效位）。 */
    private fun parseRds(s: String): RdsInfo {
        val p = s.split('\u0001')
        if (p.size < 5) return RdsInfo()
        val flags = p[4]
        return RdsInfo(
            ps = p[0],
            radioText = p[1],
            pi = p[2],
            pty = p[3],
            psValid = flags.getOrNull(0) == '1',
            rtValid = flags.getOrNull(1) == '1',
            piValid = flags.getOrNull(2) == '1',
            ptyValid = flags.getOrNull(3) == '1'
        )
    }

    private fun applyVfoSettings(v: VfoState) {
        if (!SdrNative.available) return
        SdrNative.vfoSetFreq(v.id, v.freqHz.toDouble())
        SdrNative.vfoSetBandwidth(v.id, v.bandwidthHz.toDouble())
        SdrNative.vfoSetMode(v.id, v.mode.nativeId)
        SdrNative.vfoSetVolume(v.id, v.volume)
        SdrNative.vfoSetRfSquelch(v.id, v.rfSquelchDb)
        SdrNative.vfoSetMuted(v.id, v.muted)
        SdrNative.vfoSetDelay(v.id, v.delayMs)
        SdrNative.vfoSetDeempMode(v.id, v.deempMode)
        // IF 降噪也要在模式设定之后：它挂在 IF 链上，设模式会重建整条链
        SdrNative.vfoSetIfNr(v.id, v.ifNrOn, v.ifNrPreset)
        // 静噪模式同理（CTCSS 会改 AF 链），必须在模式与门限之后下发
        SdrNative.vfoSetSquelchMode(v.id, v.squelchMode, v.ctcssTone)
        // 噪声抑制必须放在模式设定之后：设模式会重建链，提前下发会被重建覆盖掉
        SdrNative.vfoSetNoiseBlanker(v.id, v.noiseBlanker, v.noiseBlankerLevel)
        if (v.mode == DemodMode.WFM) {
            SdrNative.vfoSetStereo(v.id, v.stereo)
            SdrNative.vfoSetLowPass(v.id, v.lowPass)
            SdrNative.vfoSetHighPass(v.id, v.highPass)
            SdrNative.vfoSetRds(v.id, v.rds)
        }
        // NFM 低通是热改的（不重建链），放在模式设定之后下发才有意义；
        // 其它模式收到也无害——native 侧按模式判断。
        if (v.mode.nfmLowPassEditable) SdrNative.vfoSetNfmLowPass(v.id, v.nfmLowPass)
        if (v.mode.agcEditable) {
            SdrNative.vfoSetAgc(v.id, v.agcAttackMs, v.agcDecayMs, v.carrierAgc)
            if (v.mode.cwToneEditable) SdrNative.vfoSetCwTone(v.id, v.cwToneHz.toFloat())
        }
    }

    // ---------------------------------------------------------------- ADS-B

    /**
     * ADS-B（1090 MHz 飞机数据）的解调与聚合。
     *
     * 与频谱/音频完全独立：native 侧是一条单独的支路，吃的是未抽取的原始 IQ，
     * 所以开不开解码都不影响听声音。
     */
    /**
     * SSTV 编解码。
     *
     * 做成独立对象而不是塞进本类：编解码的时序（VIS 识别、行排程、发射喂料）
     * 与频谱/调谐完全是两条线，混在一起会让这个已经 3000 行的类更难改。
     * 这里只把"当前通道"和"发射参数"用 lambda 递进去，不反向持有 controller。
     */
    val sstv = cn.pokebox.droidsdr.core.sstv.SstvEngine(
        app,
        viewModelScope,
        object : cn.pokebox.droidsdr.core.sstv.SstvEngine.Host {
            override fun selectedVfoId(): Int? = _uiState.value.selectedVfo?.id
            override fun selectedFreqHz(): Long? = _uiState.value.selectedVfo?.freqHz
            override fun txMode(): Int? = when (_uiState.value.selectedVfo?.mode) {
                DemodMode.NFM -> 0
                DemodMode.WFM -> 1
                DemodMode.AM, DemodMode.DSB -> 2
                else -> null
            }
            override fun txGain(): Int = if (_uiState.value.source.kind == SourceKind.PLUTOSDR) {
                _uiState.value.tx.plutoAttenDb
            } else {
                _uiState.value.tx.vgaGainDb
            }
            override fun txAmp(): Boolean =
                _uiState.value.source.kind != SourceKind.PLUTOSDR && _uiState.value.tx.amp
            override fun txDevHz(): Int = _uiState.value.tx.nfmDevHz
            override fun txTrimHz(): Int = _uiState.value.tx.freqTrimHz
            override fun connected(): Boolean = _uiState.value.connection == ConnectionState.Connected
            override fun txEnabled(): Boolean = _uiState.value.txEnabled
        }
    )

    val adsb = AdsbEngine()

    /**
     * POCSAG 寻呼解码。
     *
     * 挂在当前选中通道的音频抽头上（静噪之后、音量之前），静音不影响解码。
     * 解出来的消息留在 receiver 自己的 StateFlow 里，不塞进 uiState——
     * 它更新频率不定，混进 uiState 会让整个面板跟着重组。
     */
    val pocsag = cn.pokebox.droidsdr.core.pocsag.PocsagReceiver()

    /** 在当前通道上开始/停止 POCSAG 解码。 */
    fun togglePocsag() {
        val st = pocsag.state.value
        if (st.running) {
            pocsag.stop()
            return
        }
        val vfo = _uiState.value.selectedVfo ?: return
        pocsag.start(vfo.id)
    }

    /**
     * 进入 ADS-B 之前的射频状态（信号源配置 / 硬件中心 / 视图）。
     *
     * 退出时**必须整套还原**：只清 adsbMode 的话，顶部回到 433.7 而频谱还停在
     * 1089–1091 MHz —— 那是比不还原更让人困惑的状态。
     */
    private var rfBeforeAdsb: Triple<SourceConfig, Long, ViewState>? = null

    /**
     * ADS-B 本振偏移归一化：只认 0 / ±[SourceKind.ADSB_LO_OFFSET_HZ]，且当前信号源
     * 必须有足够宽的采样率档位（见 [SourceKind.adsbRateForOffset]）；不满足回落居中。
     */
    private fun normalizeAdsbOffset(kind: SourceKind, hz: Int): Int {
        val ok = hz == 0 || hz == SourceKind.ADSB_LO_OFFSET_HZ || hz == -SourceKind.ADSB_LO_OFFSET_HZ
        return if (ok && kind.adsbRateForOffset(hz) > 0) hz else 0
    }

    /** ADS-B 模式下硬件实际调到的本振：1090 MHz + 本振偏移；信号落在基带的 −偏移 处。 */
    private fun adsbLoHz(offsetHz: Int): Long = ADSB_FREQ_HZ + offsetHz

    /** 下发 ADS-B 增益预设（调用方必须在 IO 线程）；数值与 [enterAdsbMode] 的预设一致。 */
    private fun adsbApplyGain(kind: SourceKind) {
        when (kind) {
            SourceKind.HACKRF -> {
                SdrNative.setLnaGain(40)
                SdrNative.setVgaGain(40)
                SdrNative.setAmpEnable(true)
            }
            SourceKind.RSP1 -> SdrNative.setRsp1Gain(55, false, false)
            SourceKind.RTLSDR -> SdrNative.setRtlGainAuto(true)
            SourceKind.PLUTOSDR -> SdrNative.setPlutoGain(55, false)
        }
    }

    /**
     * ADS-B 参数下发失败（设备失联）：丢弃句柄、停解调，并把界面整套还原到进入 ADS-B
     * 之前的状态。与 [setAdsbEnabled] 关闭不同，这里不再回写采样率 —— 句柄已作废，
     * 等用户重连。
     */
    private suspend fun restoreAfterAdsbFailure(message: String) {
        invalidateDeviceHandle(message)
        adsb.stop()
        withContext(Dispatchers.Main) {
            val cur = _uiState.value
            val back = rfBeforeAdsb
            rfBeforeAdsb = null
            _uiState.value = if (back == null) {
                cur.copy(adsbMode = false)
            } else {
                cur.copy(
                    adsbMode = false,
                    source = back.first,
                    hwCenterHz = back.second,
                    view = back.third
                )
            }
            reportError(ConnectionError.SourceStartFailed)
            // 已经退回普通接收，通知文字也要跟着退回去
            refreshRxNotification()
        }
    }

    /**
     * 一键切到 ADS-B 模式并开始解码。
     *
     * 这几个参数不是随手定的：
     * - **采样率**：ADS-B 是 1 Mbit/s 的 PPM，2 MSPS 正好每比特 2 个样本；
     *   高于 2 MSPS 时解调器按 0.5 µs 符号中心插值。PlutoSDR 取 2.56 MS/s
     *   （AD9361 时钟链无法生成精确 2.0M）；开了本振偏移则按
     *   [SourceKind.adsbRateForOffset] 取能容纳偏移后带宽的最小档。
     * - **本振**：默认 1090 MHz；[SdrUiState.adsbOffsetHz] 非 0 时挪开 ±500 kHz，
     *   让零中频残余直流离开信号中心。解调器只看幅度，对 500 kHz 的基带偏移不敏感。
     * - **抽取必须 1**：抽取到 1 MSPS 以下每比特不足一个样本。
     * - **LNA 40 / VGA 40 / AMP 开**（按源预设）：1090 MHz 的应答信号到地面只有
     *   -80 ~ -95 dBm，增益不开满连前导码都看不到。
     *
     * 通道会被静音 —— 解码时不需要听中心频率上的噪声。
     */
    fun enterAdsbMode() {
        // debug 版允许无设备进入：用来单独验证地图页的 UI 与绘制性能，
        // 否则每次调地图都得插一台 HackRF。release 版保持原样。
        if (_uiState.value.connection != ConnectionState.Connected && !BuildConfig.DEBUG) {
            toast(tr("请先连接 SDR 设备"))
            return
        }
        val st = _uiState.value
        val offset = normalizeAdsbOffset(st.source.kind, st.adsbOffsetHz)
        val adsbRate = st.source.kind.adsbRateForOffset(offset)
        val loHz = adsbLoHz(offset)
        rfBeforeAdsb = Triple(st.source, st.hwCenterHz, st.view)
        // ADS-B 的增益预设按源分开：HackRF 用 LNA+VGA+AMP，
        // RSP1 只有三段衰减链（基带拉满即可，1090M 上不需要额外衰减），
        // RTL-SDR 直接交给 tuner AGC —— 1090M 的脉冲信号强度变化很大；
        // PlutoSDR 用高增益手动档（1090M 远弱，慢速 AGC 在稀疏脉冲下响应太迟）。
        val gainPreset = when (st.source.kind) {
            SourceKind.HACKRF -> st.source.copy(
                lnaGainDb = 40, vgaGainDb = 40, ampEnabled = true
            )
            SourceKind.RSP1 -> st.source.copy(
                rsp1BasebandGainDb = 55, rsp1LnaReduced = false, rsp1MixerReduced = false
            )
            SourceKind.RTLSDR -> st.source.copy(rtlGainAuto = true)
            SourceKind.PLUTOSDR -> st.source.copy(plutoGainAuto = false, plutoGainDb = 55)
        }
        val rigWasOn = _uiState.value.rigServerOn
        _uiState.value = st.copy(
            source = gainPreset.copy(
                sampleRateHz = adsbRate,
                decimation = 1
            ),
            hwCenterHz = loHz,
            view = ViewState(loHz, adsbRate.toLong()),
            adsbMode = true,
            adsbOffsetHz = offset
        )
        // ADS-B 占满整段带宽，联动不能再改频率/模式，直接关掉服务。
        // 必须放在上面这次赋值之后：setRigServerEnabled 也要改 uiState，
        // 先关再赋值会被 st.copy 覆盖回"开着"的状态。
        if (rigWasOn) setRigServerEnabled(false)
        persist()
        // 通知栏改成"ADS-B · 航空器监视"：这一刻起不再有音频，也不再是某个频率的守听
        refreshRxNotification()
        if (SdrNative.available) {
            viewModelScope.launch(Dispatchers.IO) {
                // 顺序同 connect()：先采样率再抽取，最后才搬中心频率。
                // RSP1 改采样率是"停流 → 重写 ADC 寄存器 → 重起流"三步，
                // 任何一步失败设备就失联了：必须当场丢弃句柄并退出 ADS-B 模式，
                // 否则界面停在"解调中"却一个样本都没有（实测就是这样卡住的）。
                val ok = runCatching { SdrNative.setSampleRate(adsbRate) }
                    .getOrDefault(false)
                if (!ok) {
                    restoreAfterAdsbFailure(
                        tr("ADS-B 切换 {rate} MS/s 失败", "rate" to (adsbRate / 1_000_000))
                    )
                    return@launch
                }
                SdrNative.setDecimation(1)
                adsbApplyGain(st.source.kind)
                SdrNative.setCenterFrequency(loHz)
                _uiState.value.vfos.forEach {
                    runCatching { SdrNative.vfoSetMuted(it.id, true) }
                }
                // 参数落定后再挂解调支路：反过来的话解调器会先按旧速率跑一帧，
                // 报出来的帧率与候选数是错的。
                adsb.start()
            }
        } else {
            adsb.start()
        }
    }

    /**
     * 设置 ADS-B 本振偏移（Hz：0 / ±500 kHz）。
     *
     * 不在 ADS-B 模式时只记下偏好，下次进入生效；正在解码时立即热切换：
     * 停解调 → 换采样率与本振 → 重启解调（不恢复进入 ADS-B 前的射频参数，
     * 那套快照只在退出 ADS-B 时还原）。失败则与进入失败同样整套还原。
     */
    fun setAdsbOffsetHz(hz: Int) {
        val st = _uiState.value
        val want = normalizeAdsbOffset(st.source.kind, hz)
        if (want == st.adsbOffsetHz) return
        if (!st.adsbMode) {
            _uiState.value = st.copy(adsbOffsetHz = want)
            persist()
            return
        }
        val kind = st.source.kind
        val adsbRate = kind.adsbRateForOffset(want)
        val loHz = adsbLoHz(want)
        _uiState.value = st.copy(
            adsbOffsetHz = want,
            source = st.source.copy(sampleRateHz = adsbRate, decimation = 1),
            hwCenterHz = loHz,
            view = ViewState(loHz, adsbRate.toLong())
        )
        persist()
        if (!SdrNative.available) return
        viewModelScope.launch(Dispatchers.IO) {
            adsb.stop()
            val ok = runCatching { SdrNative.setSampleRate(adsbRate) }
                .getOrDefault(false)
            if (!ok) {
                restoreAfterAdsbFailure(
                    tr("ADS-B 切换 {rate} MS/s 失败", "rate" to (adsbRate / 1_000_000))
                )
                return@launch
            }
            SdrNative.setDecimation(1)
            adsbApplyGain(kind)
            SdrNative.setCenterFrequency(loHz)
            adsb.start()
        }
    }

    /** 解码开关（关掉只停解调支路，不动频谱与音频）。 */
    fun setAdsbEnabled(on: Boolean) {
        if (on) {
            enterAdsbMode()
        } else {
            adsb.stop()
            val st = _uiState.value
            // vfos.muted 全程未改，这里就是用户自己的静音状态，原样下发给 native
            val vfos = st.vfos
            val rf = rfBeforeAdsb
            rfBeforeAdsb = null
            _uiState.value = if (rf == null) {
                st.copy(adsbMode = false, vfos = vfos)
            } else {
                st.copy(
                    adsbMode = false,
                    vfos = vfos,
                    source = rf.first,
                    hwCenterHz = rf.second,
                    view = rf.third
                )
            }
            // 退出 ADS-B 立刻把恢复后的射频参数落盘：enterAdsbMode 已经写过一次盘，
            // 不覆盖就会留下"2 MS/s + 1090 MHz"的配置。
            persist()
            // 回到普通接收，通知栏换回"频率 · 后台持续接收"
            refreshRxNotification()
            if (SdrNative.available) {
                // 恢复采样率同样是"停流→重写寄存器→重起流"，RSP1 上要几百毫秒，
                // 不能放在主线程；失败同样意味着设备失联，要把句柄丢掉。
                viewModelScope.launch(Dispatchers.IO) {
                    vfos.forEach { runCatching { SdrNative.vfoSetMuted(it.id, it.muted) } }
                    // 射频参数按进入前的值整套下发：采样率/抽取/增益/中心频率
                    rf?.let { (src, center, _) ->
                        val ok = runCatching { SdrNative.setSampleRate(src.sampleRateHz) }
                            .getOrDefault(false)
                        if (!ok) {
                            invalidateDeviceHandle(tr("退出 ADS-B 恢复采样率失败"))
                            withContext(Dispatchers.Main) {
                                reportError(ConnectionError.SourceStartFailed)
                            }
                            return@launch
                        }
                        runCatching {
                            SdrNative.setDecimation(src.decimation)
                            when (src.kind) {
                                SourceKind.HACKRF -> {
                                    SdrNative.setLnaGain(src.lnaGainDb)
                                    SdrNative.setVgaGain(src.vgaGainDb)
                                    SdrNative.setAmpEnable(src.ampEnabled)
                                }
                                SourceKind.RSP1 -> SdrNative.setRsp1Gain(
                                    src.rsp1BasebandGainDb, src.rsp1LnaReduced, src.rsp1MixerReduced
                                )
                                SourceKind.RTLSDR -> {
                                    SdrNative.setRtlGainAuto(src.rtlGainAuto)
                                    if (!src.rtlGainAuto) {
                                        SdrNative.setRtlTunerGain(src.rtlTunerGainTenthDb)
                                    }
                                }
                                SourceKind.PLUTOSDR -> SdrNative.setPlutoGain(src.plutoGainDb, src.plutoGainAuto)
                            }
                            SdrNative.setCenterFrequency(center)
                        }
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- 信号源

    /** 扫描 USB 设备。断开状态下进菜单时调一次，插拔后由用户再点一次刷新。 */
    fun refreshDevices() {
        val list = runCatching { usb.findDevices() }.getOrDefault(emptyList())
        val st = _uiState.value
        // 选中的设备拔掉了就退回上次用过的那台，再退回第一台：
        // 界面上不能停在一个不存在的选项，也不能每次启动都跳到列表头一个。
        val keep = (st.selectedDeviceKey ?: settings.lastDeviceKey)
            .takeIf { key -> key.isNotEmpty() && list.any { it.key == key } }
        val sel = keep ?: list.firstOrNull()?.key
        _uiState.value = st.copy(devices = list, selectedDeviceKey = sel)
        list.firstOrNull { it.key == sel }?.let { dev ->
            // 兜底选中也要同步能力表，否则网页上的档位还是上一台硬件的
            if (sel != st.selectedDeviceKey) _uiState.value = applyDeviceCaps(_uiState.value, dev)
        }
        Log.i("SdrController", "devices: " + list.joinToString { "${it.kind.id}@${it.deviceName}" })
    }

    /** 把某台设备的能力（kind/采样率/带宽）落到状态里，不动连接与数据流。 */
    private fun applyDeviceCaps(st: SdrUiState, dev: UsbSourceDevice): SdrUiState {
        val kind = dev.kind
        val sr = if (st.source.sampleRateHz in kind.sampleRates) {
            st.source.sampleRateHz
        } else {
            kind.defaultSampleRate
        }
        val bw = when {
            kind.basebandBws.isEmpty() -> 0
            st.source.basebandBwHz in kind.basebandBws -> st.source.basebandBwHz
            else -> kind.basebandBws.last()
        }
        return st.copy(
            selectedDeviceKey = dev.key,
            source = st.source.copy(kind = kind, sampleRateHz = sr, basebandBwHz = bw)
        )
    }

    fun selectDevice(key: String) {
        val st = _uiState.value
        val dev = st.devices.firstOrNull { it.key == key }
        if (dev == null) {
            _uiState.value = st.copy(selectedDeviceKey = key)
            return
        }
        // 一选中就切到这台硬件的能力表：采样率/带宽还留着上一台的档位时，
        // setSampleRate 会拿旧设备的表校验，选 1.024M 会被悄悄替换成 2M。
        _uiState.value = applyDeviceCaps(st, dev)
        settings.lastDeviceKey = key
        persist()

        // 已连接时换设备必须**真的换**：只改状态不改数据流的话，音频还是旧设备的，
        // 频谱按新采样率重画、瀑布却还在收旧带宽的样本，画面直接错位。
        // connect() 会 join disconnect() 留下的 releaseJob，所以"先断后连"是安全的。
        val live = st.connection == ConnectionState.Connected || st.connection == ConnectionState.Connecting
        val switched = st.selectedDeviceKey != null && st.selectedDeviceKey != key
        if (live && switched) {
            viewModelScope.launch {
                disconnect()
                connect()
            }
        }
    }

    fun setSampleRate(hz: Int) {
        val st = _uiState.value
        // 档位是硬件决定的：RSP1 没有 20M，RTL-SDR 没有 4M。不在表里就用默认档，
        // 否则驱动会自己夹到一个用户没选的速率，界面与硬件悄悄不一致。
        val v = if (hz in st.source.kind.sampleRates) hz else st.source.kind.defaultSampleRate
        // 视野本来就停在"全带宽"时，速率变化跟着变：用户把采样率提到 20M，
        // 期待看到的就是 20M 的频谱。手动缩放过则只收窄不放大，别把人家
        // 精心对准的信号位置冲掉。
        val wasFull = kotlin.math.abs(st.view.spanHz - st.effectiveSampleRateHz) <= 2_000L
        val span = if (wasFull) v.toLong() else clampSpan(st.view.spanHz.coerceAtMost(v.toLong()), v)
        _uiState.value = st.copy(
            source = st.source.copy(sampleRateHz = v),
            view = ViewState(clampViewCenter(hwCenterFallback(st), span), span)
        )
        persist()
        holdAutoRange()
        if (!SdrNative.available) return
        // 未连接时改档位只保存设置；此时 native 没有设备句柄，下发会报"起流失败"
        // 并把界面切进错误态。
        if (st.connection != ConnectionState.Connected) return
        viewModelScope.launch(Dispatchers.IO) {
            // 采样率变动会重启 rx，VFO 链的输入采样率由 native 侧同步
            val ok = runCatching { SdrNative.setSampleRate(v) }.getOrDefault(false)
            if (!ok) {
                // RSP1 改速率要停流→重写寄存器→重起流，任何一步失败设备就失联了。
                // 这里必须丢掉句柄，否则下一次连接会在失效 fd 上做控制传输（SIGSEGV）。
                invalidateDeviceHandle(tr("setSampleRate({v}) 失败", "v" to v))
                withContext(Dispatchers.Main) { reportError(ConnectionError.SourceStartFailed) }
                return@launch
            }
            SdrNative.setCenterFrequency(_uiState.value.hwCenterHz)
        }
    }

    private fun hwCenterFallback(st: SdrUiState): Long = st.hwCenterHz

    /**
     * 视图中心的合法范围：由跨度决定左右余量。
     *
     * 频谱轴左端是 0 Hz。中心低于 span/2 时起点变负，界面上会出现"负频率"，
     * native 侧按起点换算 FFT 索引也会越界——表现就是频谱错乱甚至崩。
     * 右端同理受硬件上限约束。
     *
     * 采样带约束（hwCenter ± sr/2）在各自的调用点处理，这里只兜绝对边界：
     * 两个约束叠加时，跨度贴着采样率、硬件中心贴着 1 MHz 的场景最容易漏，
     * 那种场景下 span/2 正好等于中心，起点卡在 0，再往左一步就负。
     */
    private fun clampViewCenter(centerHz: Long, spanHz: Long): Long {
        val half = spanHz / 2
        val lo = half
        val hi = freqMaxHz - half
        return if (lo >= hi) centerHz else clampHz(centerHz, lo, hi)
    }

    /** HackRF 专用。其它源上界面不显示这一项。 */
    fun setLnaGain(db: Int) {
        val st = _uiState.value
        if (st.source.kind != SourceKind.HACKRF) return
        val v = (db / 8 * 8).coerceIn(0, 40)
        _uiState.value = st.copy(source = st.source.copy(lnaGainDb = v))
        persist()
        holdAutoRange()
        if (SdrNative.available) SdrNative.setLnaGain(v)
    }

    /** HackRF 专用。 */
    fun setVgaGain(db: Int) {
        val st = _uiState.value
        if (st.source.kind != SourceKind.HACKRF) return
        val v = (db / 2 * 2).coerceIn(0, 62)
        _uiState.value = st.copy(source = st.source.copy(vgaGainDb = v))
        persist()
        holdAutoRange()
        if (SdrNative.available) SdrNative.setVgaGain(v)
    }

    /** HackRF 专用。 */
    fun setAmpEnabled(on: Boolean) {
        val st = _uiState.value
        if (st.source.kind != SourceKind.HACKRF) return
        _uiState.value = st.copy(source = st.source.copy(ampEnabled = on))
        persist()
        holdAutoRange()
        if (SdrNative.available) SdrNative.setAmpEnable(on)
    }

    /** 天线端口供电：HackRF 的 antenna enable / RTL-SDR Blog 的 bias tee。 */
    fun setBiasTee(on: Boolean) {
        val st = _uiState.value
        if (!st.source.kind.hasBiasTee) return
        _uiState.value = st.copy(source = st.source.copy(biasTee = on))
        persist()
        if (SdrNative.available) SdrNative.setBiasTee(on)
    }

    /**
     * RSP1 的三段增益。
     *
     * 分开而不是合成"总增益"：LNA 在射频端决定灵敏度，基带在 ADC 前只影响底噪，
     * 两者的噪声系数完全不同。
     */
    fun setRsp1Gain(basebandDb: Int = -1, lnaReduced: Boolean? = null, mixerReduced: Boolean? = null) {
        val st = _uiState.value
        if (st.source.kind != SourceKind.RSP1) return
        val s = st.source
        val next = s.copy(
            rsp1BasebandGainDb = if (basebandDb >= 0) basebandDb.coerceIn(0, 59) else s.rsp1BasebandGainDb,
            rsp1LnaReduced = lnaReduced ?: s.rsp1LnaReduced,
            rsp1MixerReduced = mixerReduced ?: s.rsp1MixerReduced
        )
        _uiState.value = st.copy(source = next)
        persist()
        if (SdrNative.available) {
            SdrNative.setRsp1Gain(next.rsp1BasebandGainDb, next.rsp1LnaReduced, next.rsp1MixerReduced)
        }
    }

    /**
     * RTL-SDR tuner 增益（0.1 dB）。
     *
     * 驱动只有离散档位，返回值是它实际吸附到的那个——用返回值覆盖界面状态，
     * 免得滑块停在"28.0 dB"而硬件其实在 27.4 dB。
     */
    fun setRtlTunerGain(tenthDb: Int) {
        val st = _uiState.value
        if (st.source.kind != SourceKind.RTLSDR) return
        val applied = if (SdrNative.available) {
            runCatching { SdrNative.setRtlTunerGain(tenthDb) }.getOrDefault(tenthDb)
        } else tenthDb
        _uiState.value = _uiState.value.copy(
            source = _uiState.value.source.copy(
                rtlTunerGainTenthDb = if (applied > 0) applied else tenthDb,
                rtlGainAuto = false
            )
        )
        persist()
    }

    fun setRtlGainAuto(on: Boolean) {
        val st = _uiState.value
        if (st.source.kind != SourceKind.RTLSDR) return
        _uiState.value = st.copy(source = st.source.copy(rtlGainAuto = on))
        persist()
        if (SdrNative.available) SdrNative.setRtlGainAuto(on)
    }

    /**
     * PlutoSDR 手动硬件增益（-10–71 dB）。
     *
     * 界面在自动增益下禁用滑块，切手动走 [setPlutoGainAuto]；这里直接把
     * plutoGainAuto 一并置 false，保证经网页 API 或脚本调用时状态仍自洽。
     */
    fun setPlutoGain(db: Int) {
        val st = _uiState.value
        if (st.source.kind != SourceKind.PLUTOSDR) return
        val v = db.coerceIn(-10, 71)
        _uiState.value = st.copy(source = st.source.copy(plutoGainDb = v, plutoGainAuto = false))
        persist()
        if (SdrNative.available) SdrNative.setPlutoGain(v, false)
    }

    /** PlutoSDR 自动增益（slow_attack / manual）。 */
    fun setPlutoGainAuto(on: Boolean) {
        val st = _uiState.value
        if (st.source.kind != SourceKind.PLUTOSDR) return
        val src = st.source.copy(plutoGainAuto = on)
        _uiState.value = st.copy(source = src)
        persist()
        if (SdrNative.available) SdrNative.setPlutoGain(src.plutoGainDb, on)
    }

    /**
     * 模拟基带滤波器带宽。HackRF 的 `0` = Auto。
     *
     * 热改，不重启数据流（HackRF 只写 MAX2837 寄存器），所以可以在听的过程中来回比较。
     * RSP1 走 MSi001 的 8 档带通；RTL-SDR 没有这个旋钮，整段跳过。
     */
    fun setBasebandBw(hz: Int) {
        val st = _uiState.value
        val table = st.source.kind.basebandBws
        if (table.isEmpty()) return
        val v = if (hz in table) hz else table.first()
        _uiState.value = st.copy(source = st.source.copy(basebandBwHz = v))
        persist()
        if (SdrNative.available) SdrNative.setBasebandFilter(v)
    }

    /**
     * 抽取比。改完频谱跨度会超出新的有效带宽，必须一起夹回来，
     * 否则视图会试图显示一段根本不存在的数据（右半边全黑）。
     */
    fun setDecimation(ratio: Int) {
        val st = _uiState.value
        val applied = if (SdrNative.available) {
            runCatching { SdrNative.setDecimation(ratio) }.getOrDefault(ratio)
        } else ratio
        val next = st.copy(source = st.source.copy(decimation = applied.coerceAtLeast(1)))
        val effSr = next.effectiveSampleRateHz
        val half = effSr / 2L
        // 视图中心拉回有效带宽内，跨度夹到有效采样率
        val span = clampSpan(next.view.spanHz, effSr)
        val room = (half - span / 2).coerceAtLeast(0L)
        val center = clampHz(next.view.centerHz, next.hwCenterHz - room, next.hwCenterHz + room)
        _uiState.value = next.copy(view = next.view.copy(
            centerHz = clampViewCenter(center, span), spanHz = span
        ))
        persist()
        Log.i("SdrController", "decimation=$applied effective=$effSr")
    }

    /** IQ 校正（直流抑制）。 */
    fun setIqCorrection(on: Boolean) {
        val st = _uiState.value
        _uiState.value = st.copy(source = st.source.copy(iqCorrection = on))
        persist()
        if (SdrNative.available) runCatching { SdrNative.setIqCorrection(on) }
    }

    // ---------------------------------------------------------------- 显示

    fun setFftSize(n: Int) {
        val st = _uiState.value
        if (n == st.display.fftSize) return
        val applied = if (SdrNative.available) {
            runCatching { SdrNative.setFftSize(n) }.getOrDefault(n)
        } else n
        _uiState.value = st.copy(display = st.display.copy(fftSize = applied))
        // 缩放窗口的像素分辨率变了，跨度上限跟着回退，避免超过硬件带宽
        val span = clampSpan(st.view.spanHz, st.effectiveSampleRateHz)
        _uiState.value = _uiState.value.copy(view = _uiState.value.view.copy(spanHz = span))
        persist()
    }

    fun setFftRate(hz: Int) {
        val v = hz.coerceIn(5, 60)
        val st = _uiState.value
        if (v == st.display.fftRateHz) return
        _uiState.value = st.copy(display = st.display.copy(fftRateHz = v))
        // 这个值决定 native 侧"每多少个新样本出一帧"，也就是瀑布的时间跨度
        if (SdrNative.available) runCatching { SdrNative.setFftRate(v) }
        persist()
    }

    /** 按频段自动选解调模式。 */
    fun setAutoBandPlan(on: Boolean) {
        val st = _uiState.value
        _uiState.value = st.copy(autoBandPlan = on)
        // 关掉就忘掉落点记录：重新打开后"第一次跨段"应当重新生效；
        // 关闭期间 applyBandAuto 直接返回，模式与步进一律不动。
        autoBandByVfo.clear()
        persist()
    }

    /**
     * 切换显示单位（公制 / 英制）。
     *
     * 只改显示：换算全部在 [Units] 里做，引擎侧的数据始终是 ADS-B 原始单位，
     * 所以切换不会引起任何重新计算，也不会让高度分档、距离圈间距跳变。
     */
    fun setImperialUnits(on: Boolean) {
        val st = _uiState.value
        if (st.imperialUnits == on) return
        _uiState.value = st.copy(imperialUnits = on)
        persist()
    }

    // ---- 显示：FFT 窗 / Hold / 平滑 / 手动量程 ----

    fun setFftWindow(w: Int) {
        val st = _uiState.value
        val v = FftWindow.fromId(w).id
        if (v == st.display.fftWindow) return
        _uiState.value = st.copy(display = st.display.copy(fftWindow = v))
        if (SdrNative.available) runCatching { SdrNative.setFftWindow(v) }
        persist()
    }

    /** 频谱上的书签叠加位置：0=关 1=顶部 2=底部。 */
    fun setBookmarkMode(mode: Int) {
        val st = _uiState.value
        val v = mode.coerceIn(0, 2)
        _uiState.value = st.copy(display = st.display.copy(bookmarkMode = v))
        persist()
    }

    fun setFftHold(on: Boolean) {
        val st = _uiState.value
        _uiState.value = st.copy(display = st.display.copy(fftHold = on))
        persist()
    }

    fun setFftHoldSpeed(v: Int) {
        val st = _uiState.value
        _uiState.value = st.copy(display = st.display.copy(fftHoldSpeed = v.coerceIn(1, 1000)))
        persist()
    }

    fun setFftSmoothing(on: Boolean) {
        val st = _uiState.value
        _uiState.value = st.copy(display = st.display.copy(fftSmoothing = on))
        persist()
    }

    fun setFftSmoothingSpeed(v: Int) {
        val st = _uiState.value
        _uiState.value = st.copy(display = st.display.copy(fftSmoothingSpeed = v.coerceIn(1, 1000)))
        persist()
    }

    /**
     * 手动量程上限。约束：至少比下限高 10 dB。
     *
     * 不钳的话
     * 两个滑块会交叉，瀑布直接变成一片纯色，用户看不出是设置错了。
     */
    fun setDisplayMax(db: Float) {
        val st = _uiState.value
        val v = db.coerceIn(-160f, 0f).coerceAtLeast(st.display.minDb + 10f)
        _uiState.value = st.copy(
            display = st.display.copy(maxDb = v, autoRange = false)
        )
        persist()
    }

    /** 手动量程下限。约束：至少比上限低 10 dB。 */
    fun setDisplayMin(db: Float) {
        val st = _uiState.value
        val v = db.coerceIn(-160f, 0f).coerceAtMost(st.display.maxDb - 10f)
        _uiState.value = st.copy(
            display = st.display.copy(minDb = v, autoRange = false)
        )
        persist()
    }

    /**
     * 切换调谐模式。
     *
     * 切到 CENTER 时立刻把当前 VFO 拉到正中，否则用户会看到 VFO 还在原地、
     * 但下一次调谐突然跳成居中，像"按坏了"。
     */
    fun setTuningMode(mode: TuningMode) {
        val st = _uiState.value
        if (st.tuningMode == mode) return
        settings.tuningMode = mode
        if (mode == TuningMode.CENTER) {
            val vfo = st.selectedVfo
            if (vfo != null) {
                // 直接算落点，不走 setVfoFreq：那里"目标等于当前频率"会提前返回，
                // 而这种情况下要做的恰恰是搬中心，频率本身不变。
                val placed = placeCenterTuning(st, vfo.freqHz)
                _uiState.value = st.copy(
                    tuningMode = mode,
                    hwCenterHz = placed.hwCenter,
                    view = st.view.copy(centerHz = clampViewCenter(placed.viewCenter, st.view.spanHz))
                )
                if (placed.hwCenter != st.hwCenterHz) pushCenter(placed.hwCenter)
                if (SdrNative.available) SdrNative.vfoSetFreq(vfo.id, vfo.freqHz.toDouble())
                persist()
                return
            }
        }
        _uiState.value = st.copy(tuningMode = mode)
        persist()
    }

    /**
     * 增益/采样率改动后先屏蔽自动量程 800 ms。
     *
     * 新设置要经过采集队列才进到 FFT，这期间峰值会分几次跳到最终值；
     * 每跳一次都算一遍量程，画面就会连着跳好几下。
     */
    private fun holdAutoRange() {
        autoRangeHoldUntil = System.currentTimeMillis() + 800
    }

    fun setAutoRange(on: Boolean) {
        val st = _uiState.value
        // 从自动切到手动时，把手动量程初始化成"当前看到的这一屏"，
        // 否则会用一个几小时前的默认值，画面会突然跳一下。
        val min = if (!on) st.display.floorDb else st.display.minDb
        val max = if (!on) st.display.ceilDb else st.display.maxDb
        // 重新打开自动时立刻按当前内容重算，不用等"一屏"走完
        autoRangeBandCenter = Long.MIN_VALUE
        autoRangeBandRate = -1
        _uiState.value = st.copy(
            display = st.display.copy(
                autoRange = on,
                minDb = min,
                maxDb = max,
                ceilDb = st.display.floorDb + st.display.rangeDb
            )
        )
        persist()
    }

    fun setRangeDb(db: Float) {
        val st = _uiState.value
        val v = db.coerceIn(20f, 120f)
        _uiState.value = st.copy(
            display = st.display.copy(rangeDb = v, ceilDb = st.display.floorDb + v)
        )
        persist()
    }

    // ---------------------------------------------------------------- 扫描器

    private var scanJob: Job? = null

    /**
     * 参数改动。范围一律夹进当前可见跨度——扫描只能用可见带内的 FFT 数据。
     * 具体的内缩规则在 [ScanMath.range]（纯函数，有单测）。
     */
    private fun scanRange(st: SdrUiState): Pair<Long, Long> = ScanMath.range(
        viewStart = st.view.startHz,
        viewEnd = st.view.endHz,
        stepHz = st.scanner.stepHz,
        vfoWidthHz = (st.selectedVfo?.bandwidthHz ?: 12_500).toLong(),
        cfgStart = st.scanner.startHz,
        cfgEnd = st.scanner.endHz
    )

    /**
     * 扫描用的有效步进。
     *
     * 不能细于该解调模式的信道间隔：WFM 的间隔是 100 kHz，用 25 kHz 步进扫，
     * 落点永远偏离频道中心，听感就是一直偏频带杂音。用户的步进更粗时取其整数倍，
     * 保证落点仍然落在信道栅格上。
     */
    private fun effectiveScanStep(vfo: VfoState?, requested: Long): Long {
        val grid = (vfo?.mode?.snapHz ?: 1_000L).coerceAtLeast(1_000L)
        val r = requested.coerceAtLeast(1_000L)
        return if (r <= grid) grid else (r / grid) * grid
    }

    fun setScanStart(hz: Long) {
        val st = _uiState.value
        val (s0, e0) = scanRange(st)
        val step = effectiveScanStep(st.selectedVfo, st.scanner.stepHz)
        val v = snapToStep(hz, step)
            .coerceIn(st.view.startHz + step, e0 - step)
        _uiState.value = st.copy(scanner = st.scanner.copy(startHz = v))
        persist()
    }

    fun setScanEnd(hz: Long) {
        val st = _uiState.value
        val (s0, _) = scanRange(st)
        val step = effectiveScanStep(st.selectedVfo, st.scanner.stepHz)
        val v = snapToStep(hz, step)
            .coerceIn(s0 + step, st.view.endHz - step)
        _uiState.value = st.copy(scanner = st.scanner.copy(endHz = v))
        persist()
    }

    fun setScanStep(hz: Long) {
        val st = _uiState.value
        _uiState.value = st.copy(scanner = st.scanner.copy(stepHz = hz.coerceAtLeast(1_000L)))
        persist()
    }

    fun setScanPassband(pct: Int) {
        val st = _uiState.value
        _uiState.value = st.copy(scanner = st.scanner.copy(passbandPercent = pct.coerceIn(1, 100)))
        persist()
    }

    fun setScanTuning(ms: Int) {
        val st = _uiState.value
        _uiState.value = st.copy(scanner = st.scanner.copy(tuningMs = ms.coerceIn(100, 10_000)))
        persist()
    }

    fun setScanLinger(ms: Int) {
        val st = _uiState.value
        _uiState.value = st.copy(scanner = st.scanner.copy(lingerMs = ms.coerceIn(100, 10_000)))
        persist()
    }

    fun setScanLevel(db: Float) {
        val st = _uiState.value
        _uiState.value = st.copy(scanner = st.scanner.copy(levelDb = db.coerceIn(-150f, 0f)))
        persist()
    }

    /**
     * 开始扫描。状态机：
     *
     * - 每 100 ms 一个循环（10 Hz）；
     * - 每轮先把 VFO 摆到 `current`；
     * - **Receiving**：停在命中频率上，电平一直够就继续停；跌破门限超过 Linger 才回到 Seeking；
     * - **Seeking**：从 current 沿扫描方向按步进逐个测，命中就转 Receiving；
     *   扫到区间尽头都没命中就整段回绕；
     * - **Tuning**：改频后等 Tuning Time 再测。改频是瞬时的，但仍要等新 FFT 数据，
     *   否则会拿旧帧去判新频点（表现为"扫到的东西对不上"）。
     */
    fun startScan() {
        val st0 = _uiState.value
        val vfo0 = st0.selectedVfo ?: return
        if (!canEdit(vfo0.id)) {
            toast(tr("通道已锁定：请先选中通道后扫描"))
            return
        }
        if (scanJob?.isActive == true) return
        val step = effectiveScanStep(vfo0, st0.scanner.stepHz)
        val st1 = st0.copy(scanner = st0.scanner.copy(stepHz = step))
        val (s0r, e0r) = scanRange(st1)
        // 起止都落到栅格上：扫描过程中只做 += step，起点不对齐则每一站都偏。
        // 起点向上取整、终点向下取整——往里收，不会越过 scanRange 留出的通带边距。
        val s0 = ((s0r + step - 1) / step) * step
        val e0 = (e0r / step) * step.coerceAtLeast(s0 + step)
        val cfg = st1.scanner.copy(startHz = s0, endHz = e0)
        _uiState.value = st0.copy(
            scanner = cfg,
            scan = ScannerStatus(running = true, currentHz = s0)
        )
        persist()
        scanJob = viewModelScope.launch(Dispatchers.Default) {
            var current = s0
            var receiving = false
            var hits = 0
            var lastSignal = 0L
            var tuningUntil = 0L
            var scanUp = true
            var reverseLock = false
            try {
                while (isActive) {
                    val s = _uiState.value
                    val v = s.selectedVfo ?: break
                    if (s.connection != ConnectionState.Connected) break
                    // 扫描中把通道锁上 → 立刻停：锁定语义是"别再动这个通道"
                    if (!canEdit(v.id)) break
                    val c = s.scanner
                    // 每轮都强制一次调谐，保证界面上看到的频率就是正在测的那个
                    setVfoFreq(v.id, current, snap = false, autoMode = false)
                    val now = SystemClock.elapsedRealtime()
                    if (now < tuningUntil) {
                        _uiState.value = _uiState.value.copy(
                            scan = ScannerStatus(true, false, current, hits, true)
                        )
                        delay(50)
                        continue
                    }
                    val f = _frame.value
                    val viewStart = s.view.startHz
                    val span = s.view.spanHz.toDouble()
                    val viewEnd = viewStart + span
                    val vfoW = v.bandwidthHz.toDouble().coerceAtLeast(1_000.0)
                    if (f.bins.size > 8 && span > 0.0) {
                        if (receiving) {
                            val lvl = levelAt(f, viewStart, span, current, vfoW)
                            if (lvl >= c.levelDb) {
                                lastSignal = now
                            } else if (now - lastSignal > c.lingerMs) {
                                receiving = false
                            }
                        } else {
                            val dir = if (scanUp) 1 else -1
                            val measW = (vfoW * c.passbandPercent / 100.0).coerceAtLeast(1_000.0)
                            var found = false
                            // 正向找：命中就停在那个频点
                            ScanMath.seek(
                                f.bins, viewStart, span, current, dir, c.stepHz,
                                c.startHz, c.endHz, measW, c.levelDb
                            )?.let { hit ->
                                found = true
                                current = hit
                                receiving = true
                                lastSignal = now
                                hits++
                            }
                            if (!found && !reverseLock) {
                                // 反向再找一遍（反向命中后锁定该方向）
                                ScanMath.seek(
                                    f.bins, viewStart, span, current, -dir, c.stepHz,
                                    c.startHz, c.endHz, measW, c.levelDb
                                )?.let { hit ->
                                    found = true
                                    scanUp = !scanUp
                                    reverseLock = true
                                    current = hit
                                    receiving = true
                                    lastSignal = now
                                    hits++
                                }
                            }
                            if (!found) {
                                reverseLock = false
                                current += dir * c.stepHz
                                if (current > c.endHz) current = c.startHz
                                if (current < c.startHz) current = c.endHz
                                // 新频点不在可见带内 → 等视口跟过去、等新数据
                                if (current - vfoW / 2 < viewStart || current + vfoW / 2 > viewEnd) {
                                    tuningUntil = now + c.tuningMs
                                }
                            }
                        }
                    }
                    _uiState.value = _uiState.value.copy(
                        scan = ScannerStatus(true, receiving, current, hits, false)
                    )
                    delay(100)
                }
            } finally {
                _uiState.value = _uiState.value.copy(
                    scan = ScannerStatus(false, false, current, hits, false)
                )
            }
        }
    }

    fun stopScan() {
        scanJob?.cancel()
        scanJob = null
        val st = _uiState.value
        _uiState.value = st.copy(scan = st.scan.copy(running = false, receiving = false, tuning = false))
    }

    /** 取 [hz] 附近 ±width/2 内最强的那个 bin，单位 dBFS（与频谱曲线同一套刻度）。 */
    private fun levelAt(f: SpectrumFrame, viewStart: Long, span: Double, hz: Long, width: Double): Float =
        ScanMath.maxLevel(f.bins, viewStart, span, hz, width)

    // ---------------------------------------------------------------- 连接

    fun connect() {
        val cur = _uiState.value
        if (cur.connection == ConnectionState.Connecting || cur.connection == ConnectionState.Scanning) return
        if (cur.connection == ConnectionState.Connected) return

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(connection = ConnectionState.Scanning, connectionError = null)

            // 上一次"断开"的原生释放可能还在跑（关设备要几十到几百毫秒）。
            // 不等它就会和新的 open 撞车：轻则起流失败，重则 libusb abort。
            releaseJob?.join()
            releaseJob = null

            if (!SdrNative.available) {
                // 单独一类错误：这个分支和 USB 一点关系都没有，报"打开失败"会把人
                // 引去拔插设备。实际原因几乎总是打包漏了 -PwithNative。
                reportError(ConnectionError.NativeMissing)
                return@launch
            }

            val app = getApplication<Application>()
            val root = app.filesDir.absolutePath
            if (!withContext(Dispatchers.IO) { SdrNative.initialize(root, "$root/res") }) {
                reportError(ConnectionError.Unknown)
                return@launch
            }

            // 每次连接前都重扫：设备可能刚重新枚举过（路径变了），
            // 用界面上的缓存列表会指向一个已经不存在的节点。
            refreshDevices()
            val devices = _uiState.value.devices
            if (devices.isEmpty()) {
                reportError(ConnectionError.NoDevice)
                return@launch
            }
            // 选中的那台优先；没选（或它被拔了）就取第一台
            val chosen = devices.firstOrNull { it.key == _uiState.value.selectedDeviceKey }
                ?: devices.first()
            val usbDevice = usb.findDevice(chosen.key)
            if (usbDevice == null) {
                // 设备被拔掉：还开着的旧句柄也要丢掉。这里不能用 release()——
                // 关一个已失效的 fd 会让 libusb 撞到已销毁的 mutex（abort）。
                if (usbHandle != null) {
                    runCatching { SdrNative.abandonDevice() }
                    runCatching { usbHandle?.connection?.close() }
                    usbHandle = null
                    openedDeviceKey = null
                }
                reportError(ConnectionError.NoDevice)
                return@launch
            }

            // 先切源类型再算参数：采样率/带宽档位是硬件决定的，
            // 从 HackRF 换到 RSP1 时 20 MS/s 这一档根本不存在。
            val kind = chosen.kind
            val st0 = _uiState.value
            val sr = if (st0.source.sampleRateHz in kind.sampleRates) {
                st0.source.sampleRateHz
            } else {
                kind.defaultSampleRate
            }
            val bw = when {
                kind.basebandBws.isEmpty() -> 0
                st0.source.basebandBwHz in kind.basebandBws -> st0.source.basebandBwHz
                // 换源后原档位不存在：取**最宽**那档。RSP1 的 200kHz 档在 100MHz
                // 上听广播会窄得离谱，用户第一耳朵就是"连上了但什么都听不到"。
                else -> kind.basebandBws.last()
            }
            _uiState.value = st0.copy(
                connection = ConnectionState.Connecting,
                source = st0.source.copy(kind = kind, sampleRateHz = sr, basebandBwHz = bw),
                devices = devices,
                selectedDeviceKey = chosen.key
            )
            // 复用判定：句柄还开着、**同一台设备且同一节点**、且 native 侧的源一致。
            // 只比源类型不够——拔插后设备会换节点名，旧 fd 已失效，复用只会起流失败。
            // 还要比 UsbDevice.deviceId：同一 USB 端口重新枚举时 deviceName 可能不变
            // （例如又回到 /dev/bus/usb/001/002），但 deviceId 会变；旧句柄的 fd 已失效，
            // 复用它会让 libusb 卡在 EBADF/EIO 重试循环里（界面停在“正在打开设备…”）。
            val sameDevice = openedDeviceKey != null && openedDeviceKey == chosen.key
            val sameInstance = usbHandle?.device?.deviceId == usbDevice.deviceId
            val reuse = usbHandle != null && sameDevice && sameInstance &&
                SdrNative.currentSource() == kind.id
            if (usbHandle != null && sameDevice && !sameInstance) {
                Log.w("SdrController", "connect: USB 设备已重新枚举（deviceId " +
                    "${usbHandle?.device?.deviceId} → ${usbDevice.deviceId}），放弃复用旧句柄")
            }
            val handle: UsbAccess.Handle?
            if (reuse) {
                handle = usbHandle
                Log.i("SdrController", "reuse open handle for ${kind.id}")
            } else {
                // 旧句柄不可用（拔插过 / 换了设备）：先丢掉再重开。
                // 同类型但节点变了 = 几乎一定是拔插，旧句柄已死，只能用 abandon（不碰 USB）；
                // 换类型（RSP1 → HackRF）时旧设备还活着，正常 release。
                if (usbHandle != null) {
                    if (SdrNative.currentSource() == kind.id) {
                        runCatching { SdrNative.abandonDevice() }
                    } else {
                        runCatching { SdrNative.release() }
                    }
                    runCatching { usbHandle?.connection?.close() }
                    usbHandle = null
                    openedDeviceKey = null
                }
                val opened = usb.requestAndOpen(usbDevice)
                if (opened.isFailure) {
                    reportError(
                        when (opened.exceptionOrNull()) {
                            is UsbAccess.Failure.PermissionDenied -> ConnectionError.UsbPermissionDenied
                            is UsbAccess.Failure.NoDevice -> ConnectionError.NoDevice
                            else -> ConnectionError.DeviceBusy
                        }
                    )
                    return@launch
                }
                handle = opened.getOrThrow()
                usbHandle = handle
                openedDeviceKey = chosen.key
            }

            // 硬件中心刻意偏离目标频率 25% 带宽：HackRF 在调谐频率上有 LO 泄漏尖峰，
            // 第一个 VFO 若正好压在上面，听到的只有"突突"声。显示窗口仍对在目标频率。
            val stBefore = _uiState.value
            var firstFreq = stBefore.hwCenterHz
            val halfBand = stBefore.effectiveSampleRateHz / 2L
            // 恢复多通道时定硬件中心。
            //
            // 原来一律取"最远两个通道的中点"：通道都挨着时没问题，但通道跨了几十上百 MHz
            // 时中点落在两者之间——而采样带宽只有 2 MHz，结果**一个通道都收不到**。
            // 实测：299.7 / 442.5 / 439.3 / 429.5 四路，中点 371.1，四路全部出带，
            // 表现就是"连上了但没声音、电平恒 -180"。
            //
            // 现在分两种情况：能同时装进采样带宽就还取中点（谁都不用搬）；
            // 装不下就以**选中通道**为准 —— 反正其余通道本来就不可能同时收到。
            val savedFreqs = settings.savedVfos.map { it.freqHz }
            val anchorIdx = settings.savedVfoIndex.coerceIn(0, maxOf(0, savedFreqs.size - 1))
            val anchorFreq = when {
                savedFreqs.isEmpty() -> firstFreq
                savedFreqs.max() - savedFreqs.min() <= stBefore.effectiveSampleRateHz * 0.8 ->
                    (savedFreqs.min() + savedFreqs.max()) / 2
                else -> savedFreqs.getOrNull(anchorIdx) ?: firstFreq
            }
            var hwCenter = anchorFreq + (halfBand * DC_AVOID_RATIO).toLong()

            val started = withContext(Dispatchers.IO) {
                val s = stBefore.source
                val st = stBefore

                // 必须**先打开设备**再下发参数：native 每个 setter 都有 `if (!g_src) return`，
                // 顺序反了不会报错，参数被静默丢弃、硬件用上电默认值。
                // 复用句柄时设备已经开着，跳过这两步，直接重下发参数并起流。
                if (!reuse) {
                    if (!SdrNative.selectSource(kind.id)) {
                        Log.e("SdrController", "selectSource(${kind.id}) 失败")
                        return@withContext false
                    }
                    val h = handle ?: return@withContext false
                    if (!SdrNative.setUsbDevice(h.fd, h.device.vendorId, h.device.productId)) {
                        return@withContext false
                    }
                }
                // 读取设备真实调谐范围（Pluto AD9363 stock 为 325–3800 MHz；
                // 固件改成 AD9364 后为 70–6000 MHz）。其它源返回 null，回到全局范围。
                val devRange = runCatching { SdrNative.sourceFreqRange() }.getOrNull()
                if (devRange != null && devRange.size == 2 && devRange[1] > devRange[0]) {
                    freqMinHz = devRange[0]
                    freqMaxHz = devRange[1]
                    Log.i("SdrController", "device freq range: $freqMinHz..$freqMaxHz Hz")
                } else {
                    freqMinHz = MIN_FREQ_HZ
                    freqMaxHz = MAX_FREQ_HZ
                }
                // 之前保存的频率可能超出这台设备的范围（例如 AD9363 保存了 100 MHz）：
                // 连接时夹紧，避免硬件 LO 写入 -EINVAL 而界面/引擎却以为已调过去。
                val clampedCenter = clampHz(hwCenter, freqMinHz, freqMaxHz)
                if (clampedCenter != hwCenter) {
                    Log.w("SdrController", "connect: hwCenter $hwCenter 超出设备范围，夹紧到 $clampedCenter")
                    hwCenter = clampedCenter
                }
                val clampedFirst = clampHz(firstFreq, freqMinHz, freqMaxHz)
                if (clampedFirst != firstFreq) {
                    Log.w("SdrController", "connect: firstFreq $firstFreq 超出设备范围，夹紧到 $clampedFirst")
                    firstFreq = clampedFirst
                }
                // 旧配置/旧书签里可能存着非法档位（如 1.28M）：连接前清洗回默认档
                val sr = s.sampleRateHz.takeIf { it in kind.sampleRates } ?: kind.defaultSampleRate
                if (sr != s.sampleRateHz) {
                    Log.w("SdrController", "connect: 采样率 ${s.sampleRateHz} 不在档位表，改用 $sr")
                    _uiState.value = _uiState.value.copy(source = s.copy(sampleRateHz = sr))
                }
                if (!SdrNative.setSampleRate(sr)) {
                    // 设备在改速率时失联：后面的参数下发全部免谈，直接按起流失败处理
                    Log.e("SdrController", "connect: setSampleRate($sr) 失败")
                    return@withContext false
                }
                // 采样率之后再设模拟带宽：Auto 档要按新采样率重算（native 内部已按同一
                // 顺序处理，这里显式再下一次是为了让 sdr_host 的 g_basebandBw 有值）。
                SdrNative.setBasebandFilter(s.basebandBwHz)
                // 抽取与 IQ 校正必须在建 VFO 之前下发：VFO 的输入采样率取的是有效采样率，
                // 顺序反了会让每条链按错误的速率重采样（听感是音调不对）。
                SdrNative.setDecimation(s.decimation)
                SdrNative.setIqCorrection(s.iqCorrection)
                when (kind) {
                    SourceKind.HACKRF -> {
                        SdrNative.setLnaGain(s.lnaGainDb)
                        SdrNative.setVgaGain(s.vgaGainDb)
                        SdrNative.setAmpEnable(s.ampEnabled)
                        SdrNative.setBiasTee(s.biasTee)
                    }
                    SourceKind.RSP1 -> SdrNative.setRsp1Gain(
                        s.rsp1BasebandGainDb, s.rsp1LnaReduced, s.rsp1MixerReduced
                    )
                    SourceKind.RTLSDR -> {
                        SdrNative.setRtlGainAuto(s.rtlGainAuto)
                        if (!s.rtlGainAuto) { SdrNative.setRtlTunerGain(s.rtlTunerGainTenthDb) }
                        SdrNative.setBiasTee(s.biasTee)
                    }
                    SourceKind.PLUTOSDR -> SdrNative.setPlutoGain(s.plutoGainDb, s.plutoGainAuto)
                }
                SdrNative.setCenterFrequency(hwCenter)
                SdrNative.setFftSize(st.display.fftSize)
                SdrNative.setFftRate(st.display.fftRateHz)
                SdrNative.setFftWindow(st.display.fftWindow)
                SdrNative.start()
            }

            if (!started) {
                // 设备打开了但一个样本都没来：与"被别的程序占用"不同，
                // 报 DeviceBusy 会把人引到"关掉其它 SDR 应用"这条错路上。
                //
                // 无论新开还是复用，这里都必须丢弃句柄：起流失败时 native 已经做过
                // 端口复位（或把 dev_ 丢掉），旧 fd 指向的设备已被内核重新枚举。
                // 留着复用就是下一次连接在失效句柄上做控制传输 → SIGSEGV。
                withContext(Dispatchers.IO) { invalidateDeviceHandle(tr("起流失败")) }
                reportError(ConnectionError.SourceStartFailed)
                return@launch
            }

            // 预览第一帧之前就建好 VFO，否则前 100ms 只有频谱没有声音
            val st = _uiState.value
            // 上次开着的通道按快照逐个重建；没有快照才建一条默认的
            val saved = settings.savedVfos
            val vfos: List<VfoState>
            if (saved.isNotEmpty()) {
                vfos = saved.take(MAX_VFOS).mapIndexedNotNull { idx, sv ->
                    val f = clampHz(sv.freqHz, freqMinHz, freqMaxHz)
                    val fixed = if (f == sv.freqHz) sv else sv.copy(freqHz = f)
                    vfoFromSnapshot(fixed, idx)
                }
                Log.i("SdrController", "restore ${vfos.size} vfo(s) from snapshot")
            } else {
                // 初始模式按频段表选：在 100 MHz 默认给 NFM 的话，用户第一耳朵听到的
                // 就是"调频广播解不出来"的噪声，还以为是频率不对。
                val mode = if (st.autoBandPlan) (BandPlan.modeFor(firstFreq) ?: DemodMode.NFM) else DemodMode.NFM
                val vid = SdrNative.vfoAdd(
                    firstFreq.toDouble(),
                    mode.nativeId,
                    mode.defaultBw.toDouble()
                )
                vfos = if (vid > 0) {
                    listOf(
                        VfoState(
                            id = vid,
                            slot = 0,
                            freqHz = firstFreq,
                            mode = mode,
                            bandwidthHz = mode.defaultBw,
                            // 上次选的调谐粒度要接着用，否则每次启动都被打回 1 kHz
                            stepHz = settings.lastStepHz.takeIf { it > 0 } ?: mode.snapHz,
                            // 去加重按解调器默认值：WFM 50µs，其余关闭
                            deempMode = if (mode == DemodMode.WFM) DeempMode.US50.id else DeempMode.NONE.id
                        )
                    )
                } else {
                    emptyList()
                }
            }

            // 选中通道：快照里记的是下标，重建后 id 会变，所以按位置还原
            val selIdx = settings.savedVfoIndex.coerceIn(0, maxOf(0, vfos.size - 1))
            val sel = vfos.getOrNull(selIdx) ?: vfos.firstOrNull()

            _uiState.value = st.copy(
                connection = ConnectionState.Connected,
                connectionError = null,
                vfos = vfos,
                selectedVfoId = sel?.id ?: -1,
                // 新会话开始：上一轮拔线留下的"已自动保存"绿色徽标到此为止，
                // 否则它会一直挂在顶栏和录音卡片上，看起来像这次也在自动保存。
                recording = if (st.recording.autoSaved) RecordingState() else st.recording,
                channelRec = if (st.channelRec.autoSaved) {
                    st.channelRec.copy(active = false, elapsedMs = 0L, autoSaved = false)
                } else st.channelRec,
                // 连上就选中第一条通道：不给默认选中，用户还得先点一下才能调，
                // 而频谱上已经画着它的标记线了，容易以为调不动。
                editingVfoId = sel?.id ?: -1,
                hwCenterHz = hwCenter,
                // 显示窗口必须跟着**硬件中心**走：硬件中心为避开 DC 被挪了 25% 带宽，
                // 若窗口仍对在目标频率上，窗口就会伸到采样带宽之外，曲线/瀑布/标记三者错位。
                view = ViewState(
                    centerHz = clampViewCenter(hwCenter, st.effectiveSampleRateHz.toLong()),
                    spanHz = st.effectiveSampleRateHz.toLong()
                )
            )
            vfos.forEach { applyVfoSettings(it) }
            // 连接落点不算"跨段"：预置频段记录，避免连上后第一下微调就改掉步进
            autoBandByVfo.clear()
            vfos.forEach { v -> BandPlan.nameFor(v.freqHz)?.let { autoBandByVfo[v.id] = it } }
            refreshTxFiles()

            audio.start()
            // 前台服务：保住进程不被回收 + 持唤醒锁防止息屏后断流。
            // 文本给通知栏看，用户切出去也能知道在收哪里。
            startRxService()
        }
    }

    /** 启动/刷新接收前台服务。断开时由 [disconnect] 停掉。 */
    private fun startRxService() {
        runCatching {
            cn.pokebox.droidsdr.SdrService.start(
                getApplication(),
                getApplication<Application>().getString(cn.pokebox.droidsdr.R.string.app_name),
                rxNotificationText(_uiState.value)
            )
        }
    }

    /** 服务已经在前台跑着时只换文字，不重复走一遍 startForegroundService。 */
    private fun refreshRxNotification() {
        runCatching {
            cn.pokebox.droidsdr.SdrService.update(
                getApplication(),
                getApplication<Application>().getString(cn.pokebox.droidsdr.R.string.app_name),
                rxNotificationText(_uiState.value)
            )
        }
    }

    /**
     * 通知栏文字。
     *
     * ADS-B 模式不能沿用"某频率 · 后台持续接收"：那段时间整段带宽都在收 1090 MHz，
     * 没有"当前通道"可言，也根本不出音频。照实写清在做什么，用户扫一眼就知道
     * 现在不是在守听。
     */
    private fun rxNotificationText(st: SdrUiState): String {
        if (st.adsbMode) return tr("ADS-B · 1090 MHz · 航空器监视")
        val vfo = st.selectedVfo
        return if (vfo == null) {
            tr("正在接收")
        } else {
            tr("{freq} {mode} · 后台持续接收", "freq" to FreqFormat.compact(vfo.freqHz, 3), "mode" to vfo.mode.label)
        }
    }

    /**
     * 丢弃当前 USB 句柄，下次连接必须重新 openDevice。
     *
     * native 侧一旦判定设备失联（RSP1 起流失败后做了端口复位、读线程卡死被 detach），
     * 这个 fd 就作废了：端口复位会让内核重新枚举，旧 fd 指向的已经是死设备。
     * 继续拿着它复用，下一次连接会在失效句柄上做控制传输 —— 实测 SIGSEGV 在
     * libusb_submit_transfer（栈：mirisdr_set_hard ← SdrNative.setSampleRate）。
     * 所以废弃句柄的三件事必须一起做：native abandon、关 Java 连接、清缓存。
     */
    /**
     * 当前设备的可调频率范围（Hz）。
     *
     * 默认取全局范围；连接后若源报告了确切范围（PlutoSDR 从 frequency_available
     * 读取：AD9363 stock 为 325–3800 MHz，固件改为 AD9364 后为 70–6000 MHz），
     * 整个调谐链（拖动、步进、输入）都按该范围夹紧，避免越界写入硬件被拒。
     */
    private var freqMinHz: Long = MIN_FREQ_HZ
    private var freqMaxHz: Long = MAX_FREQ_HZ

    private fun invalidateDeviceHandle(reason: String) {
        Log.w("SdrController", "invalidate handle: $reason")
        val h = usbHandle
        // 设备还在（驱动拒绝参数、起流失败等）时必须走正常释放：release() 会调
        // source->close()（libusb_release_interface + libusb_close）。若误用 abandon()，
        // libusb 旧 handle 不释放而 Java 侧又关掉了 fd，libusb 的 handle_events 会
        // 一直 poll 到失效 fd，后续任何传输陷入 "reap failed errno=9" 重试死循环，
        // 只能重插设备才能恢复。
        val key = h?.let { "${it.device.vendorId}:${it.device.productId}@${it.device.deviceName}" }
        val detached = key != null && usb.findDevice(key) == null
        runCatching { if (detached) SdrNative.abandonDevice() else SdrNative.release() }
        runCatching { h?.connection?.close() }
        usbHandle = null
        openedDeviceKey = null
    }

    fun disconnect() {
        runCatching { cn.pokebox.droidsdr.SdrService.stop(getApplication()) }
        // 断开后没有可调通道，联动一并停掉：留着只会让跟踪软件往空通道上写命令
        if (_uiState.value.rigServerOn) setRigServerEnabled(false)
        // 解码支路挂在引擎的 worker 线程上，设备关了之后不会再喂数据；
        // 但轮询协程和状态得一起停，否则界面还在"解码中"却一条报文都不来。
        adsb.stop()
        adsb.clear()
        val cur = _uiState.value
        _uiState.value = cur.copy(
            adsbMode = false,
            connection = ConnectionState.Disconnected,
            recording = RecordingState(),
            // 通道录音也要一起落回空闲：只停 recorder 而不清 active 的话，
            // 卡片会永远停在"录制中 mm:ss"，而停止按钮在未连接时是空转的
            // （toggleChannelRecording 开头直接 return），界面就卡成一个点不动的死状态。
            channelRec = cur.channelRec.copy(active = false, elapsedMs = 0L, autoSaved = false),
            vfos = emptyList(),
            selectedVfoId = -1
        )

        // 注意：这里**不释放 USB 句柄**。RSP1 复刻版关闭句柄后再打开，设备会停在
        // 未配置状态（SET_INTERFACE 报 EPROTO）或直接 babble，实测只有拔插能恢复。
        // 所以"断开设备"只结束会话（停流、拆解调链、收录制），句柄留着给下一次连接复用；
        // 真正的释放放在 onCleared（退出应用）与换设备时。
        //
        // 释放是异步的（停读线程、拆链都要时间）。connect() 会先 join 这个 job，
        // 避免"断开→立刻连接"时一边在收尾、另一边已经在起流。
        releaseJob = viewModelScope.launch(Dispatchers.IO) {
            recorders.values.forEach { runCatching { it.stop() } }
            recorders.clear()
            audio.stop()
            if (SdrNative.available) {
                runCatching { SdrNative.recordStop() }
                runCatching { SdrNative.stopSession() }
            }
        }
    }

    fun reportError(err: ConnectionError) {
        _uiState.value = _uiState.value.copy(connection = ConnectionState.Error, connectionError = err)
    }

    // ---------------------------------------------------------------- 录制

    fun toggleRecording() {
        val cur = _uiState.value
        if (cur.connection != ConnectionState.Connected || !SdrNative.available) return

        if (cur.recording.active) {
            val staged = cur.recording.path
            val name = cur.recording.fileName
            val tree = treeUri()
            runCatching { SdrNative.recordStop() }
            _uiState.value = cur.copy(recording = RecordingState())
            if (staged.isNotEmpty()) {
                writeSidecar(File(staged).name, cur.hwCenterHz, cur.sampleRateHz)
            }
            // 本地暂存（没设保存目录）时文件就留在这儿，正好可以发射
            refreshTxFiles()
            // 不再在录制刚结束时弹"给这段录音起个名字"：那一刻用户还在看波形/听结果，
            // 名字里本来就有频率、采样率、时间，而改名已经随时能在文件列表的 ⋮ 菜单里做。
            // （`pendingRename` / `renameTxFile` 保留：改名仍走同一条成组改名逻辑。）
            // IQ 动辄几个 GB，搬运放到后台，搬完再把最终位置写回界面
            if (tree != null && staged.isNotEmpty()) {
                _uiState.value = _uiState.value.copy(
                    recording = RecordingState(fileName = name, saving = true)
                )
                viewModelScope.launch(Dispatchers.IO) {
                    val f = java.io.File(staged)
                    val bytes = f.length()
                    val uri = RecordStorage.publish(app, f, tree)
                    val dest = uri?.toString() ?: staged
                    if (uri != null) {
                        RecordIndex.record(app, tree, uri, f.name, bytes)
                        // 参数文件必须跟着走：只搬主体的话，文件到了自定义目录就永远没有 .json，
                        // 发射时查不到频率——这是"录到自定义目录后提示找不到频率"的根因。
                        publishSidecar(app, tree, f.name)
                    }
                    withContext(Dispatchers.Main) {
                        _uiState.value = _uiState.value.copy(
                            recording = RecordingState(
                                fileName = name,
                                path = dest,
                                saving = false,
                                copyFailed = uri == null
                            )
                        )
                    }
                }
            }
            return
        }

        val dir = RecordStorage.defaultDir(app)
        if (!dir.exists() && !dir.mkdirs()) return

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        // IQ 录制：中心频率与采样率写进文件名，便于事后回放时对上
        val name = "iq_${cur.hwCenterHz / 1000}k_${cur.sampleRateHz / 1000}k_$stamp.wav"
        val file = java.io.File(dir, name)
        val ok = runCatching { SdrNative.recordStart(file.absolutePath) }.getOrDefault(false)
        if (!ok) return

        _uiState.value = cur.copy(
            recording = RecordingState(active = true, fileName = name, path = file.absolutePath)
        )
    }

    private fun treeUri(): android.net.Uri? =
        _uiState.value.recordTreeUri?.let { runCatching { android.net.Uri.parse(it) }.getOrNull() }

    /**
     * 设置录音保存目录（来自系统的目录选择器）。传 null 恢复 app 私有目录。
     *
     * 目录授权必须在这里持久化：URI 本身能存，授权不存的话重启后就写不动。
     */
    fun setRecordTree(uri: android.net.Uri?, label: String?) {
        // 旧目录的持久授权还回去，避免系统里越攒越多
        treeUri()?.let { old -> if (old.toString() != uri?.toString()) RecordStorage.releasePermission(app, old) }

        if (uri == null) {
            _uiState.value = _uiState.value.copy(recordTreeUri = null, recordTreeLabel = "")
            persist()
            return
        }
        val ok = RecordStorage.takePermission(app, uri)
        val shown = label?.takeIf { it.isNotBlank() } ?: RecordStorage.label(app, uri)
        _uiState.value = _uiState.value.copy(
            recordTreeUri = uri.toString(),
            recordTreeLabel = if (ok) shown else tr("{shown}（授权未保持，重启后需重选）", "shown" to shown)
        )
        persist()
    }

    // ---------------------------------------------------------------- 书签

    /**
     * 上一次书签跳转前的频率与模式，供"撤销"用。
     *
     * 只记频率是不够的：书签带着模式，跳过去会把模式也换掉，
     * 撤销时如果只回频率，用户会停在"频率对了但模式是书签那个"的怪状态。
     */
    private var lastRecall: Pair<Long, DemodMode>? = null
    /** 跳转前的带宽，撤销时一起还原。 */
    private var lastRecallBandwidth: Int = 0

    /**
     * 存下当前频率。
     *
     * 只存频率与模式，**不再自动生成标题**：旧版把 `433.920 MHz` 写进 [Bookmark.name]，
     * 那串东西与"没有标题"在界面上完全一样，却让用户改名时得先删掉一段自己没输入过的字。
     *
     * @return 新书签（界面要用它做高亮和「加备注」），没有选中通道时返回 null
     */
    fun addBookmark(folderId: String? = null): Bookmark? {
        val cur = _uiState.value
        val vfo = cur.selectedVfo ?: return null
        val id = (cur.bookmarks.maxOfOrNull { it.id } ?: 0L) + 1
        val b = Bookmark(
            id = id,
            frequencyHz = vfo.freqHz,
            name = "",
            mode = vfo.mode,
            // 带宽一起存，否则回访窄带频点时会被当前模式的默认带宽撑开
            bandwidthHz = vfo.bandwidthHz,
            note = "",
            folderId = folderId
        )
        _uiState.value = cur.copy(bookmarks = cur.bookmarks + b)
        persist()
        return b
    }

    /** 导出成书签 JSON 文本（写文件由界面层用 SAF 完成）。 */
    fun exportBookmarksJson(): String = BookmarkIo.export(_uiState.value.bookmarks)

    /**
     * 导入书签 JSON。
     *
     * **按名字去重**（同名跳过），导入的条目落在"未分类"。
     * 返回 (新增条数, 跳过条数)；解析不出 bookmarks 键时两者都是 0。
     */
    fun importBookmarksJson(text: String): Pair<Int, Int> {
        val st = _uiState.value
        val nextId = (st.bookmarks.maxOfOrNull { it.id } ?: 0L) + 1
        val parsed = BookmarkIo.parse(text, nextId)
        val existingNames = st.bookmarks.map { it.name }.toHashSet()
        val fresh = parsed.bookmarks.filter { existingNames.add(it.name) }
        if (fresh.isNotEmpty()) {
            _uiState.value = st.copy(bookmarks = st.bookmarks + fresh)
            persist()
        }
        val dup = parsed.bookmarks.size - fresh.size
        return fresh.size to (parsed.skipped + dup)
    }

    fun removeBookmark(id: Long) {
        val cur = _uiState.value
        _uiState.value = cur.copy(bookmarks = cur.bookmarks.filterNot { it.id == id })
        persist()
    }

    /**
     * 撤销删除：把同一条书签（含原 id）插回**按 id 排好的位置**。
     *
     * 追加到末尾会让它在列表里跳到别处——用户点"撤销"期待的是"刚才那条回来了"，
     * 位置变了就等于没撤销干净。
     */
    fun restoreBookmark(b: Bookmark) {
        val cur = _uiState.value
        if (cur.bookmarks.any { it.id == b.id }) return
        _uiState.value = cur.copy(bookmarks = (cur.bookmarks + b).sortedBy { it.id })
        persist()
    }

    /** 改标题/备注/所属文件夹。标题截到 20 字：再长在列表里必然被省略号吃掉。 */
    fun updateBookmark(id: Long, name: String, note: String, folderId: String?) {
        val cur = _uiState.value
        _uiState.value = cur.copy(
            bookmarks = cur.bookmarks.map {
                if (it.id == id) it.copy(
                    name = name.trim().take(20),
                    note = note.trim(),
                    folderId = folderId
                ) else it
            }
        )
        persist()
    }

    fun moveBookmark(id: Long, folderId: String?) {
        val cur = _uiState.value
        _uiState.value = cur.copy(
            bookmarks = cur.bookmarks.map { if (it.id == id) it.copy(folderId = folderId) else it }
        )
        persist()
    }

    /**
     * 新建文件夹。返回**错误文案**，null = 成功。
     *
     * 重名要挡住：两个同名文件夹在界面上完全无法区分，用户会以为"移进去没生效"。
     */
    fun addBookmarkFolder(name: String): String? {
        if (createBookmarkFolder(name) != null) return null
        return folderNameError(name) ?: tr("新建失败")
    }

    /**
     * 新建文件夹并返回它（名字非法或重名返回 null）。
     *
     * 与 [addBookmarkFolder] 的分工：界面上"新建文件夹"之后要立刻把书签移进去，
     * 那时拿不到 id 就没法完成这一步；而错误文案在调用点已经能自己算（它持有 folders 快照）。
     */
    fun createBookmarkFolder(name: String): BookmarkFolder? {
        val trimmed = name.trim().take(20)
        if (trimmed.isEmpty()) return null
        val cur = _uiState.value
        if (cur.bookmarkFolders.any { it.name == trimmed }) return null
        val nextNum = (cur.bookmarkFolders.maxOfOrNull { it.id.drop(1).toLongOrNull() ?: 0L } ?: 0L) + 1
        val f = BookmarkFolder("f$nextNum", trimmed)
        _uiState.value = cur.copy(bookmarkFolders = cur.bookmarkFolders + f)
        persist()
        return f
    }

    /** 文件夹名字的校验文案（界面内联提示用）；null = 可用。 */
    fun folderNameError(name: String, ignoreId: String? = null): String? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return tr("名字不能为空")
        if (trimmed.length > 20) return tr("名字最多 20 个字")
        if (_uiState.value.bookmarkFolders.any { it.name == trimmed && it.id != ignoreId }) {
            return tr("已有同名文件夹")
        }
        return null
    }

    /** 文件夹改名。同样返回错误文案。 */
    fun renameBookmarkFolder(id: String, name: String): String? {
        folderNameError(name, ignoreId = id)?.let { return it }
        val trimmed = name.trim().take(20)
        val cur = _uiState.value
        _uiState.value = cur.copy(
            bookmarkFolders = cur.bookmarkFolders.map { if (it.id == id) it.copy(name = trimmed) else it }
        )
        persist()
        return null
    }

    /**
     * 删除文件夹。
     *
     * **成员书签不删**，只把 `folderId` 置 null 回到未分类——
     * 用户删的是"分类"，不是里面的频率；顺手删掉书签是不可挽回的。
     */
    fun deleteBookmarkFolder(id: String) {
        val cur = _uiState.value
        _uiState.value = cur.copy(
            bookmarkFolders = cur.bookmarkFolders.filterNot { it.id == id },
            bookmarks = cur.bookmarks.map { if (it.folderId == id) it.copy(folderId = null) else it }
        )
        persist()
    }

    /** 跳到书签。返回是否真的跳了（没有选中通道时为 false，界面据此提示）。 */
    fun recallBookmark(b: Bookmark): Boolean {
        // ADS-B 模式下书签跳转就是"换频点"，同样会让解码失效，直接拒绝且不要弹
        // "通道已锁定"这种会误导的提示。
        if (_uiState.value.adsbMode) return false
        val st = _uiState.value
        val vfo = st.selectedVfo ?: return false
        if (!canEdit(vfo.id)) {
            toast(tr("通道已锁定：请先选中通道后应用书签"))
            return false
        }
        // 跳转前记一笔：撤销要能把频率、模式**和带宽**一起还原
        lastRecall = vfo.freqHz to vfo.mode
        lastRecallBandwidth = vfo.bandwidthHz
        // 书签里存的是精确频率，回访时不应被粒度吸附；
        // 模式也以书签为准，所以这里要关掉频段表自动选模式——否则会先切一次自动模式，
        // 紧接着再切书签模式，白重建两遍解调链。
        setVfoFreq(vfo.id, b.frequencyHz, snap = false, autoMode = false)
        setVfoMode(vfo.id, b.mode)
        // 顺序：先调频，再设模式，最后恢复书签里的带宽——
        // setVfoMode 会把带宽重置成该模式的默认值，带宽必须放在它之后。
        if (b.bandwidthHz > 0) setVfoBandwidth(vfo.id, b.bandwidthHz)
        return true
    }

    /** 撤销上一次书签跳转。返回是否真的还原了（没有跳转记录时为 false）。 */
    fun undoRecall(): Boolean {
        val prev = lastRecall ?: return false
        val vfo = _uiState.value.selectedVfo ?: return false
        val prevBw = lastRecallBandwidth
        lastRecall = null
        lastRecallBandwidth = 0
        setVfoFreq(vfo.id, prev.first, snap = false, autoMode = false)
        setVfoMode(vfo.id, prev.second)
        if (prevBw > 0) setVfoBandwidth(vfo.id, prevBw)
        return true
    }

    /** 数字输入框解析后跳转，支持 kHz/MHz/GHz 后缀。 */
    /**
     * 把输入框里的文字解析成 Hz。**纯函数，不改任何状态**。
     *
     * 单独拆出来是因为界面需要在"输入过程中"判断合法性：以前那里直接调
     * [parseAndGoto]，等于把跳频写在了 composition 里 —— 从 470 删到 100 的路
     * 上会把频率依次跳到 47、4、1，用户根本没法编辑。
     */
    fun parseHz(text: String): Long? {
        val t = text.trim().lowercase().replace(" ", "")
        if (t.isEmpty()) return null
        val mult = when {
            t.endsWith("ghz") -> 1_000_000_000.0
            t.endsWith("mhz") -> 1_000_000.0
            t.endsWith("khz") -> 1_000.0
            t.endsWith("hz") -> 1.0
            else -> 1_000_000.0   // 无单位按 MHz 解释，这是最常用的输入习惯
        }
        val num = t.removeSuffix("ghz").removeSuffix("mhz").removeSuffix("khz").removeSuffix("hz")
            .toDoubleOrNull() ?: return null
        if (num <= 0) return null
        return (num * mult).toLong().coerceIn(freqMinHz, freqMaxHz)
    }

    /** 解析并跳到该频率。**只在用户确认（点"跳转"/回车）时调用**。 */
    fun parseAndGoto(text: String): Boolean {
        val hz = parseHz(text) ?: return false
        val st = _uiState.value
        val vfo = st.selectedVfo ?: return false
        // 通道被锁定/没有可调通道时不能返回 true：调用方会据此关掉对话框，
        // 用户看到的就是"点跳转没反应，框还关了"。
        if (!canEdit(vfo.id)) return false
        // 手输的是精确值，按粒度吸附会把它改掉
        setVfoFreq(vfo.id, hz, snap = false)
        return true
    }

    override fun onCleared() {
        runCatching { getApplication<Application>().unregisterReceiver(detachReceiver) }
        // 界面没了就把前台服务一起撤掉：不然通知栏还挂着"正在接收"，
        // 音频也还在响，而用户已经从最近任务里划掉了，会以为没关掉。
        runCatching { cn.pokebox.droidsdr.SdrService.stop(getApplication()) }
        // 联动端口也要放掉：ViewModel 清了还监听着，下次启动会撞端口占用
        rigServer?.stop()
        rigServer = null
        webServer?.stop()
        webServer = null
        stopMic()
        runCatching { sstv.release() }
        runCatching { if (SdrNative.available) SdrNative.pttStop() }
        renderJob?.cancel()
        levelJob?.cancel()
        // ADS-B 的轮询协程有自己的 scope，必须显式关，否则 ViewModel 清了它还在跑
        adsb.close()
        recorders.values.forEach { runCatching { it.stop() } }
        recorders.clear()
        audio.stop()
        if (SdrNative.available) {
            runCatching { SdrNative.release() }
        }
        runCatching { usbHandle?.connection?.close() }
        usbHandle = null
        super.onCleared()
    }

    companion object {
        /** 瀑布保留行数上限（像素高度由视图决定，这里只是上限）。 */
        const val WATERFALL_ROWS = 512

        /**
         * 通道数上限。
         *
         * 每条通道在 native 侧都是一整套解调线程（VFO + 解调器 + 重采样），
         * 50 条是"能加"的上限，不是"都跑得动"的推荐值 —— 实际同时开到十几条
         * 就该看 CPU 了。
         */
        const val MAX_VFOS = 50

        /** ADS-B 载波频率（1090 MHz，全球统一）。 */
        const val ADSB_FREQ_HZ = 1_090_000_000L

        /**
         * 内录（混音总线）在录制器表里的键。
         *
         * 通道 id 都是 >= 0，取负数不会撞；界面上"哪几路在录"直接用这个键判断，
         * 不需要再给内录单开一套状态。
         */
        const val MASTER_REC_KEY = -1

        /** 电平读不到时的哨兵值（低于任何真实读数即视为无效）。 */
        private const val NO_LEVEL_DB = -119f

        /**
         * 打开功率静噪时，门限自动取当前电平之上这么多 dB。
         *
         * 取 1 dB：底噪的块间起伏就在 1 dB 以内，刚好压住；再高一点就会把弱信号
         * 也一并挡在门外，用户还得手动往下拖。
         */
        private const val SQUELCH_ON_MARGIN_DB = 1f

        /** 门限滑杆的下限，自动定门限时也夹到这里，保证读数与滑块位置一致。 */
        private const val SQUELCH_SLIDER_MIN_DB = -60f

        /**
         * ADS-B 解调的基准采样率（DSB 的 PPM 每比特 2 个样本）。
         *
         * 各源实际取 [SourceKind.adsbSampleRate]：HackRF/RSP1/RTL-SDR 用 2 MSPS；
         * PlutoSDR 的 AD9361 时钟链无法生成精确 2.0 MS/s，改用 2.56 MS/s，
         * native 解调器按 0.5 µs 符号中心插值采样后解调。
         */
        const val ADSB_SAMPLE_RATE = 2_000_000

        /** 重新调谐硬件时，目标信号相对带宽中心的偏移比例（避开 DC 尖峰）。 */
        const val DC_AVOID_RATIO = 0.25f

        /** HackRF One 的调谐范围。 */
        /**
         * 调谐下限。
         *
         * 取 0 而不是 1 MHz：1 MHz 是 HackRF 的硬件下限，不是界面的下限——
         * 卡在这里会让用户以为"最低只能到 1M"，而 RSP1 之类本来就收得到更低。
         * 硬件真收不到的频点，驱动自己会拒绝，不需要界面替它把关。
         */
        const val MIN_FREQ_HZ = 0L
        const val MAX_FREQ_HZ = 6_000_000_000L
    }
}
