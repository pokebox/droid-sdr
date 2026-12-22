package cn.pokebox.droidsdr.core.sstv

import cn.pokebox.droidsdr.core.i18n.tr

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import cn.pokebox.droidsdr.BuildConfig
import cn.pokebox.droidsdr.core.RecordStorage
import cn.pokebox.droidsdr.core.SdrNative
import cn.pokebox.droidsdr.core.Settings
import cn.pokebox.droidsdr.core.channel.AudioConsumer
import cn.pokebox.droidsdr.core.channel.ChannelHub
import cn.pokebox.droidsdr.core.channel.ChannelSource
import cn.pokebox.droidsdr.core.channel.MicAudioBackend
import cn.pokebox.droidsdr.core.channel.VfoAudioBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * 音频通路。
 *
 * [SDR] 走 HackRF（解调后的通道音频 / 电台发射）；[SOUND] 走手机声卡
 * （麦克风采集 / 扬声器播放）——没有 SDR 时用两台手机对着对讲机也能通。
 */
enum class SstvRoute { SDR, SOUND }

/** SSTV 面板的界面状态。 */
data class SstvUiState(
    /** 发射用的模式（也是"强制解码"时选的模式）。 */
    val mode: SstvMode = SstvMode.default,
    /** 待发图片；null 表示还没选图。 */
    val image: SstvImage? = null,
    /** 待发图片的显示位图（由 engine 维护，随 image 一起换）。 */
    val preview: Bitmap? = null,
    val previewVersion: Int = 0,

    val txRunning: Boolean = false,
    val txProgress: Float = 0f,
    val txSeconds: Int = 0,

    val rxRunning: Boolean = false,
    val rxImage: Bitmap? = null,
    val rxVersion: Int = 0,
    /** VIS 识别到的模式（与 [mode] 可能不同：接收以对方为准）。 */
    val rxMode: SstvMode? = null,
    val rxRows: Int = 0,
    val rxLevel: Float = 0f,

    /**
     * 持续解码（瀑布模式）：开着一行一行往上滚，永不判帧边界，和 robot36 一样。
     *
     * 关掉时按整幅刷：收满就停，有新的一幅再从第 0 行重新画。
     * 无论开关如何，点"监听"都会按选定模式一直解（不是只等 VIS）。
     */
    val freeRun: Boolean = false,

    /**
     * 自动识别模式：按同步脉冲宽度分档 + 行间隔统计反推。
     *
     * 和 [freeRun] 是两件独立的事：自动识别负责"认出是哪个模式"，
     * 持续解码负责"认不出也先按选定的模式解"。
     */
    val autoDetect: Boolean = true,

    /** 收完一幅就自动存到 Music/droidSDR/SSTV。 */
    val autoSave: Boolean = false,

    /** 麦克风实际采样率（0 = 没在采集）：与 48k 不同时必须按实际值解码。 */
    val micRate: Int = 0,
    /** 麦克风音源名（MIC / UNPROCESSED），面板上显示，排查用。 */
    val micSource: String = "",
    /** 原始峰值（dBFS，-120 表示静音），电平条按这个显示。 */
    val micDbfs: Float = -120f,
    /** 是否强制"原始音源"（关系统降噪，增益通常更低）。 */
    val rawMic: Boolean = false,
    /** 把麦克风输入同时录成 WAV（排查"为什么解不出来"用）。 */
    val recMic: Boolean = false,

    /** 接收源：SDR 通道 / 手机麦克风。 */
    val rxRoute: SstvRoute = SstvRoute.SDR,
    /** 发射目标：SDR 电台 / 手机扬声器。 */
    val txRoute: SstvRoute = SstvRoute.SDR,
    /** 扬声器发射增益（0.2~1.0）：对讲机 MIC 灵敏度差别很大。 */
    val spkGain: Float = 0.9f,
    /**
     * 自环测试：扬声器发射时**不**关麦克风监听。
     *
     * 只对声卡通路有意义——同一台手机的扬声器就在麦克风旁边，发射出去再收回来，
     * 能当场判断"我发的东西到底能不能被解出来"，不需要第二台设备或对讲机。
     * 电台通路绝不允许：HackRF 半双工，收也收不到。
     */
    val loopback: Boolean = false,

    val busy: String? = null,
    val message: String? = null,
    val error: String? = null
) {
    val rxTotal: Int get() = rxMode?.height ?: 0
    val rxProgress: Float get() = if (rxTotal <= 0) 0f else rxRows.toFloat() / rxTotal
}

/**
 * SSTV 编解码的业务层：接 native 的音频抽头与发射队列，管文件读写。
 *
 * 与 UI 完全解耦（只吐 [SstvUiState]），这样"发一张图"和"收一张图"的时序
 * 可以在不碰界面的情况下单独推演。
 *
 * 收发互斥（半双工）：发射期间接收抽头会关掉——HackRF 同一时刻只能收或发。
 */
class SstvEngine(
    private val ctx: Context,
    private val scope: CoroutineScope,
    private val host: Host
) {

    interface Host {
        /** 当前选中通道（没有返回 null）。 */
        fun selectedVfoId(): Int?

        /** 当前选中通道的频率（Hz）。 */
        fun selectedFreqHz(): Long?

        /** 发射调制方式：0=NFM 1=WFM 2=AM；null=当前模式不支持发射。 */
        fun txMode(): Int?

        fun txGain(): Int
        fun txAmp(): Boolean
        fun txDevHz(): Int
        fun txTrimHz(): Int
        fun connected(): Boolean

        /** 无线电发射总开关是否打开。关着只能走扬声器，不能上电台。 */
        fun txEnabled(): Boolean
    }

    companion object {
        private const val TAG = "SstvEngine"
        private const val RATE = 48_000

        /**
         * 一次推给 native 的量（20 ms）。
         *
         * 用小块不是因为 JNI 开销（一次 960 个 float 的拷贝只有几微秒），
         * 而是块越大、队列深度波动越大：100 ms 一块时队列在 20~180 ms 之间跳，
         * 一跌到 native 的下限就断流，空中就是"断续"。
         */
        private const val TX_CHUNK = 960

        /**
         * 让 native 里始终囤着这么多未播样本（240 ms）。
         *
         * 这是唯一需要盯的数：native 的 IQ 队列空一次，接收端就丢一段同步。
         * 400 ms 足够吃掉一次 GC 或调度的抖动，又远低于 native 那边 1 s 的硬上限。
         */
        private const val TX_QUEUE_HIGH = 11_520

        private const val PULL_FRAMES = 3_840

        /** 麦克风一次读多少帧（约 43 ms，够稳又不至于拖慢状态刷新）。 */
        private const val MIC_CHUNK = 2_048
    }

    private val prefs = Settings(ctx)

    private val _state = MutableStateFlow(
        SstvUiState(
            rxRoute = prefs.sstvRxRoute,
            txRoute = prefs.sstvTxRoute,
            spkGain = prefs.sstvSpkGain,
            loopback = prefs.sstvLoopback,
            rawMic = prefs.sstvRawMic,
            freeRun = prefs.sstvFreeRun,
            autoDetect = prefs.sstvAutoDetect,
            autoSave = prefs.sstvAutoSave,
            // 沿用上次选用的模式：发送按它编码，接收在 VIS 识别失败时按它兜底。
            mode = SstvMode.byId(prefs.sstvModeId) ?: SstvMode.default
        )
    )
    val state: StateFlow<SstvUiState> = _state.asStateFlow()

    private var txJob: Job? = null
    @Volatile private var txCancel = false

    private var rxThread: Thread? = null

    /** 电台接收的消费者（挂在通道上，由通道的取数线程驱动）。 */
    private var rxConsumer: AudioConsumer? = null
    /** 当前挂着的通道 id。 */
    private var tappedVfo = -1

    /** 通道回调里复用的单声道缓冲。 */
    private val mono = FloatArray(4096)

    /** 麦克风通道累计帧数（收尾日志用）。 */
    private var micFrames = 0L
    @Volatile private var rxRun = false
    private var decoder: SstvDecoder? = null

    /** 接收位图：与解码器共用同一块 ARGB，按行增量刷新（整幅拷贝太贵）。 */
    private var rxBitmap: Bitmap? = null
    private var rxPaintedRows = 0

    private var previewBitmap: Bitmap? = null

    /** 麦克风输入录制（调试用）：把采集到的原始音频落盘，事后可以用"解码 WAV"复现。 */
    private var micWav: SstvWav.Writer? = null
    private var micWavFile: File? = null

    // 自动保存
    /** 最近一次"行数有变化"的时刻；连续 3 秒不长就当作这幅解完了。 */
    /** 瀑布模式的显示缓冲：整幅 ARGB，每来一行整体上移一行。 */
    private var rollBuf: IntArray? = null

    /** 最近一次检测到同步脉冲的时刻（毫秒）。自动保存用它判断"发送方停了"。 */
    @Volatile private var lastSyncAt = 0L
    /** 上一轮的同步计数，用来发现"又收到同步了"。 */
    private var lastSyncSeen = 0

    private var lastGrowAt = 0L
    private var lastGrowRows = 0
    /** 这一幅已经存过了，别重复存。 */
    private var autoSaved = false

    // ---------------------------------------------------------------- 选图

    fun setMode(mode: SstvMode) {
        val st = _state.value
        if (st.txRunning) return
        // 换模式要把图重新适配到新尺寸：320×256 与 800×616 的黑边不一样
        val img = st.image?.let { SstvImage.fit(it.argb, it.width, it.height, mode.width, mode.height) }
        _state.value = withPreview(st.copy(mode = mode, image = img))
        // 记住这次选择：下次打开面板仍是这个模式
        prefs.sstvModeId = mode.id
        // 持续解码时换模式要立刻生效，否则用户选了新模式还在用旧模式解
        decoder?.setFallback(mode)
    }

    /**
     * 持续解码开关。正在监听时改，立刻生效（解码器会重新起一张图）。
     */
    fun setFreeRun(on: Boolean) {
        if (_state.value.freeRun == on) return
        val st = _state.value.copy(freeRun = on, error = null)
        _state.value = st
        prefs.sstvFreeRun = on
        // 原来这里把 on 传给了 configure 的 freeRun 参数（那是"按模式硬解"，
        // 现在恒为 true），roll 根本没变——所以按了开关没反应。
        decoder?.setRoll(on)
        val bmp = rxBitmap
        rollBuf = if (on && bmp != null) {
            // 从当前画面接上，切开关时不要黑屏
            IntArray(bmp.width * bmp.height).also {
                runCatching { bmp.getPixels(it, 0, bmp.width, 0, 0, bmp.width, bmp.height) }
            }
        } else {
            null
        }
    }

    /**
     * 自动识别开关。正在监听时改，立刻生效。
     *
     * 关掉后不再按同步宽度/间隔改判，画面保持当前模式继续解。
     */
    fun setAutoDetect(on: Boolean) {
        if (_state.value.autoDetect == on) return
        val st = _state.value.copy(autoDetect = on, error = null)
        _state.value = st
        prefs.sstvAutoDetect = on
        decoder?.configure(st.freeRun, on, st.mode)
    }

    /** 收完自动存图。 */
    fun setAutoSave(on: Boolean) {
        if (_state.value.autoSave == on) return
        _state.value = _state.value.copy(autoSave = on)
        prefs.sstvAutoSave = on
    }

    fun setImage(bmp: Bitmap) {
        val st = _state.value
        val w = bmp.width
        val h = bmp.height
        val argb = IntArray(w * h)
        bmp.getPixels(argb, 0, w, 0, 0, w, h)
        val fitted = SstvImage.fit(argb, w, h, st.mode.width, st.mode.height)
        _state.value = withPreview(st.copy(image = fitted, error = null))
    }

    /**
     * 用 [s] 的图片重建预览位图，返回带新版本号的状态。
     *
     * 必须**一次成型**地返回：先更新 _state 再 copy 旧快照会把 preview 覆盖回去，
     * 现象是换一张图之后画面还是上一张。
     */
    private fun withPreview(s: SstvUiState): SstvUiState {
        previewBitmap = s.image?.let {
            Bitmap.createBitmap(it.argb, it.width, it.height, Bitmap.Config.ARGB_8888)
        }
        return s.copy(preview = previewBitmap, previewVersion = s.previewVersion + 1)
    }

    // ---------------------------------------------------------------- 发射

    // 通路与音量存下来：没有 SDR 的人每次进来都切一遍太烦
    fun setTxRoute(r: SstvRoute) {
        if (_state.value.txRunning) return
        _state.value = _state.value.copy(txRoute = r)
        prefs.sstvTxRoute = r
    }

    fun setRxRoute(r: SstvRoute) {
        if (_state.value.rxRunning) stopRx()
        _state.value = _state.value.copy(rxRoute = r)
        prefs.sstvRxRoute = r
    }

    fun setSpkGain(v: Float) {
        val g = v.coerceIn(0.2f, 1f)
        _state.value = _state.value.copy(spkGain = g)
        prefs.sstvSpkGain = g
    }

    /** 切"原始音源"（关系统降噪/AGC）。正在监听时立即重启采集。 */
    fun setRawMic(on: Boolean) {
        if (_state.value.rawMic == on) return
        _state.value = _state.value.copy(rawMic = on)
        prefs.sstvRawMic = on
        if (_state.value.rxRunning && _state.value.rxRoute == SstvRoute.SOUND) {
            stopRx()
            startRx()
        }
    }

    fun setLoopback(on: Boolean) {
        if (_state.value.txRunning) return
        _state.value = _state.value.copy(loopback = on)
        prefs.sstvLoopback = on
    }

    fun startTx() {
        val st = _state.value
        if (st.txRunning) return
        val img = st.image ?: return fail(tr("先选一张图片"))

        // 半双工：发射期间不接收。声卡通路可以自环（同一台手机发完自己解），
        // 那是唯一会让麦克风留在开门状态的场合，且必须由用户显式打开。
        if (!(st.txRoute == SstvRoute.SOUND && st.loopback)) stopRx()

        if (st.txRoute == SstvRoute.SOUND) startTxSpeaker(st, img) else startTxRadio(st, img)
    }

    /** 走电台发射：NFM/AM 调制。HackRF 半双工占用设备；PlutoSDR 全双工接收继续。 */
    private fun startTxRadio(st: SstvUiState, img: SstvImage) {
        // 总开关关着只能走扬声器：电台发送属于无线电发射，必须有授权与开关。
        // 界面已经把按钮藏了，这里再挡一层，防止旧状态或外部调用绕过。
        if (!host.txEnabled()) { fail(tr("发射功能未开启（菜单 → 发射）")); return }
        if (!SdrNative.available) { fail(tr("native 库不可用")); return }
        val vfoId = host.selectedVfoId() ?: run { fail(tr("先选中一个通道")); return }
        if (!host.connected()) { fail(tr("先连接设备")); return }
        val modeId = host.txMode() ?: run {
            fail(tr("当前解调模式不支持发射，请切换至 NFM 或 AM"))
            return
        }
        val freq = host.selectedFreqHz() ?: run { fail(tr("通道没有频率")); return }

        val enc = SstvEncoder(st.mode, img, RATE)
        val ok = runCatching {
            SdrNative.pttStart(
                modeId, freq, host.txGain(), host.txAmp(),
                85,               // 原始入队不走 AGC，这个值只影响语音链
                host.txDevHz(),
                0,                // SSTV 不带亚音：67~250 Hz 会叠在低频段上
                false, host.txTrimHz()
            )
        }.getOrDefault(false)
        if (!ok) { fail(tr("发射启动失败")); return }

        txCancel = false
        _state.value = _state.value.copy(
            txRunning = true, txProgress = 0f, txSeconds = 0, error = null
        )
        Log.i(TAG, "TX start: ${st.mode.label} vfo=$vfoId freq=$freq")

        txJob = scope.launch(Dispatchers.IO) {
            val buf = FloatArray(TX_CHUNK)
            val started = System.currentTimeMillis()
            var pushed = 0L
            var lastReport = 0L
            var lastZero = 0L
            try {
                while (!txCancel) {
                    // 以 native 的实际积压为准来供料，**不要**按墙钟算节拍。
                    //
                    // 旧写法是"pushed 领先 elapsed*48k 多少就睡多少"：Thread.sleep 一超时
                    // （Android 上很常见），节拍就永久落后，实测每秒只喂 38.4k 而不是 48k，
                    // 队列被越吃越浅，跌到 native 的下限就断流——听感就是断断续续，
                    // 而接收端每一次断流都丢掉一段行同步，整幅图解不出来。
                    // 改成看队列：不够就立刻补，够了就歇 5 ms，供多少由真实消费速度决定。
                    if (SdrNative.pttQueued() >= TX_QUEUE_HIGH) {
                        Thread.sleep(5)
                        continue
                    }
                    val n = enc.read(buf, buf.size)
                    if (n <= 0) break
                    SdrNative.pttPushRaw(buf, n)
                    pushed += n
                    val elapsedMs = System.currentTimeMillis() - started
                    if (System.currentTimeMillis() - lastReport > 500) {
                        lastReport = System.currentTimeMillis()
                        val p = pushed.toFloat() / enc.totalSamples
                        _state.value = _state.value.copy(
                            txProgress = p.coerceIn(0f, 1f),
                            txSeconds = (elapsedMs / 1000).toInt()
                        )
                        if (BuildConfig.DEBUG) {
                            val zero = runCatching { SdrNative.pttZeroFilled() }.getOrDefault(0L)
                            Log.i(
                                TAG, "tx: queued=${SdrNative.pttQueued()} " +
                                    "zero+${zero - lastZero} (总 $zero) pushed=$pushed"
                            )
                            lastZero = zero
                        }
                    }
                }
                if (!txCancel) {
                    // 等队列放空再关 PTT：否则最后半秒（含收尾同步）会被硬切掉
                    val deadline = System.currentTimeMillis() + 3000
                    while (SdrNative.pttQueued() > 0 && System.currentTimeMillis() < deadline) {
                        Thread.sleep(20)
                    }
                    _state.value = _state.value.copy(txProgress = 1f)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "tx loop: ${t.message}")
            } finally {
                runCatching { SdrNative.pttStop() }
                _state.value = _state.value.copy(txRunning = false)
                Log.i(TAG, "TX stop: pushed=$pushed/${enc.totalSamples}")
            }
        }
    }

    /**
     * 走手机扬声器：直接把编码音频放出来，对着对讲机话筒（或音频线进 MIC 口）。
     *
     * 不做任何语音处理——SSTV 的全部信息在频率里，任何 AGC/降噪都是在毁信号。
     * 用 MODE_STREAM + 阻塞写，播放节奏由 AudioTrack 自己决定，不需要墙钟。
     */
    private fun startTxSpeaker(st: SstvUiState, img: SstvImage) {
        val minBuf = AudioTrack.getMinBufferSize(
            RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) { fail(tr("设备扬声器不支持 48 kHz 输出")); return }

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull()
        if (track == null || track.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { track?.release() }
            fail(tr("扬声器不可用（可能被其它应用占用）"))
            return
        }

        // 自环：扬声器开始放之前就把麦克风挂上，开头那 300 ms 引导音也要收到
        if (st.loopback && !_state.value.rxRunning) {
            startRxMic()
            if (!_state.value.rxRunning) {
                fail(tr("自环失败：麦克风不可用（检查录音权限）"))
                return
            }
        }

        val enc = SstvEncoder(st.mode, img, RATE)
        val gain = st.spkGain
        txCancel = false
        runCatching { track.play() }
        _state.value = _state.value.copy(
            txRunning = true, txProgress = 0f, txSeconds = 0, error = null
        )
        Log.i(TAG, "TX(扬声器) start: ${st.mode.label} gain=$gain")

        txJob = scope.launch(Dispatchers.IO) {
            val buf = FloatArray(TX_CHUNK)
            val pcm = ShortArray(TX_CHUNK * 2)
            val started = System.currentTimeMillis()
            var pushed = 0L
            var lastReport = 0L
            var lastZero = 0L
            try {
                while (!txCancel) {
                    val n = enc.read(buf, buf.size)
                    if (n <= 0) break
                    for (i in 0 until n) {
                        val v = (buf[i] * gain * 32767f).toInt().coerceIn(-32768, 32767)
                        pcm[2 * i] = v.toShort()
                        pcm[2 * i + 1] = v.toShort()
                    }
                    var off = 0
                    val total = n * 2
                    while (off < total && !txCancel) {
                        val w = track.write(pcm, off, total - off)
                        if (w <= 0) break
                        off += w
                    }
                    pushed += n
                    if (System.currentTimeMillis() - lastReport > 500) {
                        lastReport = System.currentTimeMillis()
                        _state.value = _state.value.copy(
                            txProgress = (pushed.toFloat() / enc.totalSamples).coerceIn(0f, 1f),
                            txSeconds = ((System.currentTimeMillis() - started) / 1000).toInt()
                        )
                    }
                }
                if (!txCancel) {
                    // 缓冲里还有最后一小段（收尾同步 + 黑电平），放完再收工
                    Thread.sleep(400)
                    _state.value = _state.value.copy(txProgress = 1f)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "speaker tx: ${t.message}")
            } finally {
                runCatching { track.pause() }
                runCatching { track.flush() }
                runCatching { track.stop() }
                runCatching { track.release() }
                _state.value = _state.value.copy(txRunning = false)
                Log.i(TAG, "TX(扬声器) stop: pushed=$pushed/${enc.totalSamples}")
            }
        }
    }

    fun stopTx() {
        txCancel = true
        txJob = null
    }

    // ---------------------------------------------------------------- 接收

    fun startRx() {
        if (_state.value.rxRunning) return
        if (_state.value.rxRoute == SstvRoute.SOUND) startRxMic() else startRxRadio()
    }

    /**
     * 新建实时接收用的解码器，并把面板上的两个开关配好。
     *
     * 电台和麦克风两条通路都走这里，否则"持续解码"只在其中一条生效，
     * 换个通路行为就变了。（WAV 是离线解码，另有 VIS → 强制模式两遍的流程。）
     */
    private fun makeDecoder(rate: Int): SstvDecoder {
        val st = _state.value
        // 监听一律按选定模式硬解（"打开监听就一直解"），
        // 持续解码开关只决定**显示**是瀑布滚屏还是整幅刷图。
        return SstvDecoder(rate, imageListener())
            .apply { configure(freeRun = true, autoDetect = st.autoDetect, fallback = st.mode, roll = st.freeRun) }
    }

    /** 走 HackRF：解当前选中通道的音频（静噪之后、音量之前）。 */
    private fun startRxRadio() {
        if (!SdrNative.available) { fail(tr("native 库不可用")); return }
        val vfoId = host.selectedVfoId() ?: run { fail(tr("先选中一个通道")); return }

        val dec = makeDecoder(RATE)
        decoder = dec
        rxRun = true
        _state.value = _state.value.copy(rxRunning = true, error = null)

        // 走通用音频通道：SSTV 只是"电台通道"上的一个消费者。
        // 以后要再加一个消费者（FT8 之类），不用动这里，也不用动 native。
        rxConsumer = object : AudioConsumer {
            override val name = "sstv-rx"
            private var lastLevelAt = 0L

            override fun onAudio(pcm: ShortArray, frames: Int) {
                if (!rxRun) return
                var peak = 0f
                for (i in 0 until frames) {
                    val v = pcm[i * 2] / 32768f
                    mono[i] = v
                    if (abs(v) > peak) peak = abs(v)
                }
                dec.feed(mono, frames)
                val now = System.currentTimeMillis()
                if (now - lastLevelAt > 150) {
                    lastLevelAt = now
                    _state.value = _state.value.copy(rxLevel = meterOf(peak))
                    val sp = dec.syncPulses
                    if (sp != lastSyncSeen) {
                        lastSyncSeen = sp
                        lastSyncAt = now
                    }
                    pollAutoSave()
                }
            }
        }.also { consumer ->
            attachRadioConsumer(vfoId, consumer)
        }
    }

    /** 把消费者挂到当前选中通道；用户换通道时由 [retargetRadioChannel] 迁移。 */
    private fun attachRadioConsumer(vfoId: Int, consumer: AudioConsumer) {
        val ch = ChannelHub.audio(ChannelSource.Vfo(vfoId)) {
            VfoAudioBackend(vfoId, ChannelHub.TapId.SSTV)
        }
        ch.attach(consumer)
        tappedVfo = vfoId
    }

    /**
     * 用户在监听途中切了选中通道：把 SSTV 消费者迁到新通道。
     *
     * 以前是在取数循环里发现 `selectedVfoId` 变了就换抽头，现在通道层负责，
     * 这里只需要在选中通道变化时调一次。
     */
    fun retargetRadioChannel() {
        if (!_state.value.rxRunning) return
        val want = host.selectedVfoId() ?: return
        if (want == tappedVfo) return
        val c = rxConsumer ?: return
        ChannelHub.existing(ChannelSource.Vfo(tappedVfo))?.detach(c)
        attachRadioConsumer(want, c)
        Log.i(TAG, "RX 通道切换到 vfo=$want")
    }

    /**
     * 走手机麦克风：把对讲机/另一台手机的扬声器对着手机就能解。
     *
     * 音源优先 UNPROCESSED（完全绕过 AGC/降噪/回声消除）。SSTV 判的是频率，
     * AGC 本身不致命，但降噪会在弱信号时把音调"抹平"，解出来是满屏噪点。
     */
    private fun startRxMic() {
        val raw = _state.value.rawMic
        val backend = MicAudioBackend(raw)
        if (!backend.prepare()) {
            fail(tr("麦克风不可用：检查录音权限或更换设备"))
            return
        }
        // 按**实际**速率解码：设备给 44.1k 而我们按 48k 解释的话，
        // 1500 Hz 会变成 1378 Hz，VIS 与灰度全部错位——电平看着有，图就是出不来。
        val rate = backend.sampleRate
        val srcName = if (raw) "UNPROCESSED" else "MIC"
        val dec = makeDecoder(rate)
        decoder = dec
        rxRun = true
        val recordInput = _state.value.recMic
        if (recordInput) {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val f = File(ctx.cacheDir, "sstv_mic_$stamp.wav")
            micWav = runCatching { SstvWav.Writer(f, rate) }.getOrNull()
            micWavFile = f
        }
        _state.value = _state.value.copy(
            rxRunning = true, error = null, micRate = rate, micSource = srcName
        )
        Log.i(TAG, "RX(麦克风) start: $srcName @ $rate Hz")

        // 麦克风也是通道：SSTV 只是挂在上面的消费者，和电台通道完全同构
        val micBuf = FloatArray(4096)
        rxConsumer = object : AudioConsumer {
            override val name = "sstv-mic"
            private var lastLevelAt = 0L
            private var lastLevelAt2 = 0L
            private var peak = 0f

            override fun onAudio(pcm: ShortArray, frames: Int) {
                if (!rxRun) return
                backend.toFloat(pcm, frames, micBuf)
                var blockPeak = 0f
                for (i in 0 until frames) {
                    val a = abs(micBuf[i])
                    if (a > blockPeak) blockPeak = a
                }
                if (recordInput) runCatching { micWav?.write(micBuf, frames) }
                // 原始样本直接进解码器，**不做任何增益**（见旧实现的踩坑记录）
                dec.feed(micBuf, frames)
                micFrames += frames

                if (blockPeak > peak) peak = blockPeak
                val now = System.currentTimeMillis()
                if (BuildConfig.DEBUG && now - lastLevelAt > 1000) {
                    lastLevelAt = now
                    Log.i(
                        TAG, "rx: pulses=${dec.syncPulses} early=${dec.syncDroppedEarly} " +
                            "rows=${dec.rowsDone} mode=${dec.mode?.label} " +
                            "vis=${dec.modeConfirmed} w=${"%.1f".format(dec.lastSyncWidthMs)}"
                    )
                }
                if (now - lastLevelAt2 > 100) {
                    lastLevelAt2 = now
                    _state.value = _state.value.copy(
                        rxLevel = meterOf(peak),
                        micDbfs = dbfsOf(peak)
                    )
                    peak = 0f
                    val sp = dec.syncPulses
                    if (sp != lastSyncSeen) {
                        lastSyncSeen = sp
                        lastSyncAt = now
                    }
                    pollAutoSave()
                }
            }
        }.also { c ->
            tappedVfo = -1        // 标记"当前是麦克风通道"
            ChannelHub.audio(ChannelSource.Mic) { backend }.attach(c)
        }
    }

    /** 麦克风通道收尾：关 WAV、发布录音、清状态。由 stopRx 调用。 */
    private fun finishMicRx() {
        val total = micFrames
        micFrames = 0
        val wav = micWav
        micWav = null
        runCatching { wav?.close() }
        if (wav != null) {
            micWavFile?.let { f -> publishMicRecording(f) }
            micWavFile = null
        }
        _state.value = _state.value.copy(micRate = 0)
        Log.i(TAG, "RX(麦克风) stop: $total frames")
    }

    /**
     * 打开麦克风。
     *
     * 默认走 **MIC** 而不是 UNPROCESSED：UNPROCESSED 虽然绕开了降噪，
     * 但在很多设备上就是"未经任何增益的 ADC 原始值"，电平比 MIC 低 20~30 dB
     * （实测贴着小扬声器只有 -28 dBFS）。NS/AGC 对 SSTV 的影响远小于"信号太弱"，
     * 所以默认用带系统增益的 MIC；确实被降噪压掉时，用户可以在面板上切"原始音源"。
     *
     * 缓冲区给 minBuf 的 8 倍：解码跑在同一条线程上，一次行解码会有十几毫秒的尖峰，
     * 60 ms 的环一旦被顶住就丢帧，时间轴一断 VIS 与行同步全废。
     */
    private fun openMic(raw: Boolean): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT
        )
        if (minBuf <= 0) return null
        val sources = if (raw) {
            intArrayOf(MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.MIC)
        } else {
            intArrayOf(MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.UNPROCESSED)
        }
        for (src in sources) {
            val rec = runCatching {
                AudioRecord(src, RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_FLOAT, minBuf * 8)
            }.getOrNull() ?: continue
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { rec.release() }
                continue
            }
            val started = runCatching {
                rec.startRecording()
                rec.recordingState == AudioRecord.RECORDSTATE_RECORDING
            }.getOrDefault(false)
            if (!started) {
                runCatching { rec.release() }
                continue
            }
            Log.i(TAG, "麦克风音源 = $src, rate=${rec.sampleRate}")
            return rec
        }
        return null
    }

    fun stopRx() {
        if (!_state.value.rxRunning && rxThread == null && rxConsumer == null) return
        rxRun = false
        val wasMic = tappedVfo < 0
        rxConsumer?.let { c ->
            if (wasMic) {
                ChannelHub.existing(ChannelSource.Mic)?.detach(c)
            } else {
                ChannelHub.existing(ChannelSource.Vfo(tappedVfo))?.detach(c)
            }
        }
        rxConsumer = null
        tappedVfo = -1
        if (wasMic) finishMicRx()
        rxThread?.join(800)
        rxThread = null
        decoder?.flush()
        decoder = null
        // 停止接收时也要补一次自动保存：pollAutoSave 是在采集循环里轮询的，
        // 循环一停就再也不会跑。收了一半（比如 179/256）就点停止的话，
        // 之前那张图会永远不落盘——而这恰恰是"中途加入"最常见的收尾方式。
        if (_state.value.autoSave && !autoSaved && rxPaintedRows > 0) {
            _state.value.rxMode?.let { autoSaveNow(it) }
        }
        _state.value = _state.value.copy(rxRunning = false)
    }

    // ---------------------------------------------------------------- 文件

    /** 把待发图片按当前模式导出成 WAV（给对端 App 或用播放器测试）。 */
    fun exportWav() {
        val st = _state.value
        val img = st.image ?: run { fail(tr("先选一张图片")); return }
        if (st.busy != null) return
        _state.value = st.copy(busy = tr("正在生成 WAV…"))
        scope.launch(Dispatchers.IO) {
            val out = runCatching { writeWav(st.mode, img) }.getOrNull()
            _state.value = _state.value.copy(
                busy = null,
                message = out?.let { tr("已保存 {path}", "path" to it) },
                error = if (out == null) tr("WAV 生成失败") else null
            )
            if (out != null) Log.i(TAG, "wav: $out")
        }
    }

    /** 生成 WAV。返回给用户看的落点说明（相册式路径或绝对路径）。 */
    private fun writeWav(mode: SstvMode, img: SstvImage): String? {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "sstv_${mode.id}_$stamp.wav"
        // 先写缓存：WAV 头要在收尾时回填，只能对着可 seek 的文件写；
        // content:// 的流是单向的，写不了。
        val out = File(ctx.cacheDir, name)
        val enc = SstvEncoder(mode, img, RATE)
        val w = SstvWav.Writer(out, RATE)
        try {
            val buf = FloatArray(16_384)
            while (true) {
                val got = enc.read(buf, buf.size)
                if (got <= 0) break
                w.write(buf, got)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "writeWav: ${t.message}")
            w.close()
            return null
        }
        w.close()

        // 落到 Music/droidSDR：对端 App（以及任何文件选择器）才看得见，
        // 落在 app 私有目录里等于只给自己看，互测就没法做了。
        if (Build.VERSION.SDK_INT >= 29) {
            val published = runCatching { publishAudio(out, name) }.getOrNull()
            runCatching { out.delete() }
            return published
        }
        val dst = File(RecordStorage.defaultDir(ctx), name)
        runCatching { out.copyTo(dst, overwrite = true) }
        runCatching { out.delete() }
        notifyMedia(dst)
        return dst.absolutePath
    }

    private fun publishAudio(tmp: File, name: String): String? {
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, name)
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/wav")
            put(MediaStore.Audio.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MUSIC}/droidSDR")
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = ctx.contentResolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: return null
        val wrote = runCatching {
            ctx.contentResolver.openOutputStream(uri)?.use { os ->
                tmp.inputStream().use { it.copyTo(os) }
            } != null
        }.getOrDefault(false)
        values.clear()
        values.put(MediaStore.Audio.Media.IS_PENDING, 0)
        ctx.contentResolver.update(uri, values, null, null)
        return if (wrote) "Music/droidSDR/$name" else null
    }

    /** 从 WAV 文件解码（对端 App 或本机导出的文件都能读）。 */
    fun decodeWav(uri: Uri) {
        if (_state.value.busy != null) return
        stopRx()
        _state.value = _state.value.copy(busy = tr("正在解码 WAV…"), error = null)
        scope.launch(Dispatchers.IO) {
            val file = runCatching { copyToCache(uri) }.getOrNull()
            if (file == null) {
                _state.value = _state.value.copy(busy = null, error = tr("打不开这个文件"))
                return@launch
            }
            val audio = SstvWav.read(file)
            if (audio == null) {
                _state.value = _state.value.copy(busy = null, error = tr("无效 WAV（需 PCM 或 float32）"))
                return@launch
            }
            val rate = audio.rate.coerceAtLeast(8_000)
            val dec = SstvDecoder(rate, imageListener())
            // 文件里没有 VIS（自己录的片段）时用面板上选的模式硬解
            _state.value = _state.value.copy(busy = tr("正在解码 {name}…", "name" to file.name))
            val chunk = 4096
            var i = 0
            while (i < audio.samples.size) {
                val n = minOf(chunk, audio.samples.size - i)
                dec.feed(audio.samples, i, n)
                i += n
            }
            dec.flush()

            // 没有 VIS（别人从一段传输中间开始录的 WAV）就用面板上选中的模式再解一遍。
            // 宁可多花一遍时间，也好过让用户对着"没识别到"干瞪眼。
            if (_state.value.rxMode == null) {
                _state.value = _state.value.copy(busy = tr("未检测到 VIS，按 {mode} 重试…", "mode" to _state.value.mode.label))
                val forced = SstvDecoder(rate, imageListener()).apply { selectMode(_state.value.mode) }
                var j = 0
                while (j < audio.samples.size) {
                    val n = minOf(4096, audio.samples.size - j)
                    forced.feed(audio.samples, j, n)
                    j += n
                }
                forced.flush()
            }

            runCatching { file.delete() }
            val st = _state.value
            _state.value = st.copy(
                busy = null,
                error = if (st.rxMode == null)
                    tr("未识别到 SSTV 信号（格式不符或信号过弱）") else null
            )
        }
    }

    /**
     * 解码回调 → 界面状态。三条来源（SDR / 麦克风 / WAV 文件）共用同一份，
     * 否则"实时收"和"文件解"会渐渐长得不一样（比如一处刷新了电平、另一处没有）。
     */
    private fun imageListener() = object : SstvDecoder.Listener {
        override fun onMode(mode: SstvMode, image: SstvImage) {
            // 瀑布模式：尺寸没变就**保留**已有画面，编码换了只换几何继续往上顶。
            // 重建位图会把整屏清掉，用户明确不要这个。
            // 两种模式都用同一块滚屏缓冲：整幅模式解满就停、等下一幅再清屏重开，
            // 瀑布模式回绕继续。这样中途切开关画面对象不变，切换是无缝的。
            val roll = _state.value.freeRun
            val old = rxBitmap
            val keep = roll && old != null &&
                old.width == mode.width && old.height == mode.height && rollBuf != null
            if (!keep) {
                rxBitmap = Bitmap.createBitmap(mode.width, mode.height, Bitmap.Config.ARGB_8888)
                rollBuf = IntArray(mode.width * mode.height)
            }
            rxPaintedRows = 0
            autoSaved = false
            lastGrowRows = 0
            lastGrowAt = System.currentTimeMillis()
            _state.value = _state.value.copy(
                rxMode = mode, rxImage = rxBitmap, rxRows = 0,
                rxVersion = _state.value.rxVersion + 1, mode = mode
            )
        }

        override fun onProgress(mode: SstvMode, image: SstvImage, rows: Int) {
            // 像素统一由 onLine 滚进去，这里只管进度数字。
            // 两条路都画会互相打架（一条整体上移、一条按行覆盖）。
            rxPaintedRows = rows
            lastGrowRows = rows
            lastGrowAt = System.currentTimeMillis()
            // 电平不在这里更新：解码进度几秒才来一次，而"对准麦克风"需要 10 Hz 的反馈，
            // 见两条采集循环里的电平计算。
            _state.value = _state.value.copy(
                rxRows = rows,
                rxVersion = _state.value.rxVersion + 1
            )
        }

        override fun onLine(mode: SstvMode, image: SstvImage, row: Int) {
            val bmp = rxBitmap ?: return
            val buf = rollBuf ?: return
            val w = mode.width
            val h = mode.height
            // 整体上移一行，新行补在底部——就是 robot36 的瀑布效果
            System.arraycopy(buf, w, buf, 0, w * (h - 1))
            System.arraycopy(image.argb, row * w, buf, w * (h - 1), w)
            runCatching { bmp.setPixels(buf, 0, w, 0, 0, w, h) }
            rxPaintedRows = h
            lastGrowRows = h
            lastGrowAt = System.currentTimeMillis()
            _state.value = _state.value.copy(
                rxRows = h, rxVersion = _state.value.rxVersion + 1
            )
        }

        override fun onComplete(mode: SstvMode, image: SstvImage) {
            _state.value = _state.value.copy(
                rxRows = mode.height, rxVersion = _state.value.rxVersion + 1
            )
            autoSaveNow(mode)
        }
    }

    /**
     * 自动保存当前这一幅（如果开着、且还没存过）。
     *
     * 触发有两处：解满 240 行（[onComplete]），以及"行数 3 秒没再增长"（见 [pollAutoSave]）。
     * 后者是必需的——从空中收到 237/240 太常见了（开局晚了几百毫秒、或者末行被静噪吃掉），
     * 只认"满行"的话用户会觉得自动保存根本不工作。
     */
    private fun autoSaveNow(mode: SstvMode) {
        if (!_state.value.autoSave || autoSaved) return
        val bmp = rxBitmap ?: return
        if (rxPaintedRows <= 0) return
        autoSaved = true
        val name = "sstv_${mode.id}_" +
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".png"
        scope.launch(Dispatchers.IO) {
            val where = runCatching { saveToShared("droidSDR/SSTV", name, bmp) }
                .onFailure { Log.w(TAG, "自动保存失败: ${it.message}") }
                .getOrNull()
            if (where != null) {
                Log.i(TAG, "自动保存: $where (${rxPaintedRows}/${mode.height})")
                _state.value = _state.value.copy(message = tr("已存 {where}", "where" to where))
            } else {
                Log.w(TAG, "自动保存失败：MediaStore 返回空")
                _state.value = _state.value.copy(error = tr("自动保存失败"))
            }
        }    }

    /**
     * 采集循环里每 0.1~0.15 秒调一次：**发送方停了**就自动保存。
     *
     * 判据必须是"没有新的同步脉冲"，不能是"行数不再增长"——
     * 瀑布模式和整幅模式都按样本时钟自由运行，没有信号时也在出噪声行，
     * 行数永远在涨，原来那条"3 秒不长"的判据永远不会成立（所以存不下来）。
     */
    private fun pollAutoSave() {
        val st = _state.value
        if (!st.autoSave || autoSaved) return
        val mode = st.rxMode ?: return
        if (lastGrowRows <= 0) return
        val quietMs = maxOf(3000L, (mode.lineMs * 2.5).toLong())
        val now = System.currentTimeMillis()
        val silentFor = now - lastSyncAt
        if (silentFor < quietMs) return
        // 只有"之前确实收到过同步"才存：纯噪声下不出图，别存一堆雪花
        if (lastSyncAt <= 0L) return
        autoSaveNow(mode)
    }

    /** 把收到的图存到相册（Pictures/droidSDR）。返回给用户看的说明。 */
    fun saveRxImage(): String? {
        val bmp = rxBitmap ?: return null
        val mode = _state.value.rxMode ?: return null
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "sstv_${mode.id}_$stamp.png"
        val ok = runCatching { saveBitmap(bmp, name) }.getOrDefault(false)
        _state.value = _state.value.copy(
            message = if (ok) tr("已保存至 Pictures/droidSDR/{name}", "name" to name) else null,
            error = if (ok) null else tr("保存失败")
        )
        return if (ok) name else null
    }

    /**
     * 存到共享目录：`Pictures/droidSDR/<subDir>`。
     *
     * 本来想跟着导出的 WAV 放到 `Music/droidSDR/SSTV`，让图和音频在一个树里，
     * 但 Android 不允许：普通 App 往 `Music/` 下写**图片数据**会被 MediaProvider 挡掉
     * （`MediaStore.Images` 直接 insert 返回 null；换 `MediaStore.Files` 建记录能过，
     * 但 `openOutputStream` 写不进去。用 adb shell 能写是因为 shell 有特权）。
     * 所以图片照平台的规矩落在 Pictures 下，和音频目录同名、结构一致：
     *
     *   Music/droidSDR/xxx.wav            导出的发射音频
     *   Pictures/droidSDR/SSTV/xxx.png    自动保存的接收图像
     */
    private fun saveToShared(subDir: String, name: String, bmp: Bitmap): String? {
        if (Build.VERSION.SDK_INT >= 29) {
            return saveVia(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                "${Environment.DIRECTORY_PICTURES}/$subDir", name, bmp
            )
        }
        // Android 8/9 没有 RELATIVE_PATH：先写 app 外部目录，再交给系统扫描
        val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_PICTURES), subDir).apply { mkdirs() }
        val f = File(dir, name)
        val ok = runCatching {
            f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }.getOrDefault(false)
        if (!ok) return null
        notifyMedia(f)
        return f.absolutePath
    }

    /** 往指定集合插一条图片记录并写入数据，成功返回给人看的路径。 */
    private fun saveVia(collection: Uri, relPath: String, name: String, bmp: Bitmap): String? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/png")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = runCatching { ctx.contentResolver.insert(collection, values) }.getOrNull()
        if (uri == null) {
            Log.w(TAG, "插入失败：$collection $relPath")
            return null
        }
        val err = runCatching {
            ctx.contentResolver.openOutputStream(uri)?.use {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
            } ?: false
        }.getOrNull()
        if (err != true) {
            // 半成品留在相册里比不存更糟
            runCatching { ctx.contentResolver.delete(uri, null, null) }
            Log.w(TAG, "写入失败：$relPath/$name")
            return null
        }
        val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        ctx.contentResolver.update(uri, done, null, null)
        return "$relPath/$name"
    }

    private fun saveBitmap(bmp: Bitmap, name: String): Boolean {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/droidSDR")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return false
            val written = runCatching {
                ctx.contentResolver.openOutputStream(uri)?.use {
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
                } ?: false
            }.getOrDefault(false)
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            ctx.contentResolver.update(uri, values, null, null)
            return written
        }
        // Android 8/9：相册要走权限，干脆落到 app 外部目录，再交给系统扫描
        val dir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_PICTURES), "sstv").apply { mkdirs() }
        val f = File(dir, name)
        val w = runCatching { f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) } }
            .getOrDefault(false)
        if (w) notifyMedia(f)
        return w
    }

    private fun notifyMedia(f: File) {
        runCatching {
            MediaScannerConnection.scanFile(ctx, arrayOf(f.absolutePath), null, null)
        }
    }

    private fun copyToCache(uri: Uri): File? {
        val name = uri.lastPathSegment?.substringAfterLast('/') ?: "sstv_import.wav"
        val f = File(ctx.cacheDir, "sstv_" + name.replace(Regex("[^A-Za-z0-9._-]"), "_"))
        val input = ctx.contentResolver.openInputStream(uri) ?: return null
        input.use { ins -> f.outputStream().use { ins.copyTo(it) } }
        return f
    }

    /** 把调试录音搬到 Music/droidSDR，方便直接拖回电脑分析。 */
    private fun publishMicRecording(f: File) {
        runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                publishAudio(f, f.name)
            } else {
                val dst = File(RecordStorage.defaultDir(ctx), f.name)
                f.copyTo(dst, overwrite = true)
                notifyMedia(dst)
            }
        }
        runCatching { f.delete() }
        _state.value = _state.value.copy(message = tr("录音已保存至 Music/droidSDR/{name}", "name" to f.name))
    }

    /** 打开/关闭"录下麦克风输入"。 */
    fun setRecMic(on: Boolean) {
        if (_state.value.rxRunning && _state.value.rxRoute == SstvRoute.SOUND) {
            // 采集已经在跑：先停再起，用新的开关状态重开一路
            stopRx()
            _state.value = _state.value.copy(recMic = on)
            startRx()
            return
        }
        _state.value = _state.value.copy(recMic = on)
    }

    /**
     * 峰值 → 0..1 的显示值。
     *
     * 乘 2.5 是为了让正常说话/音调电平（0.1~0.4）落满半条以上：
     * 直接按 0..1 显示，麦克风收到的 SSTV 平时只到 10%，看起来像"没信号"。
     */
    private fun meterOf(peak: Float): Float {
        // -60 dBFS..0 dBFS 映射到 0..1：麦克风收到的 SSTV 常在 -30 dBFS 附近，
        // 按线性显示只有 3%，看起来像"没信号"，实际完全够解。
        val db = dbfsOf(peak)
        return if (db <= -60f) 0f else ((db + 60f) / 60f).coerceIn(0f, 1f)
    }

    private fun dbfsOf(peak: Float): Float =
        if (peak <= 1e-6f) -120f else (20f * kotlin.math.log10(peak)).coerceIn(-120f, 0f)

    // ---------------------------------------------------------------- 杂项

    fun consumeMessage() {
        _state.value = _state.value.copy(message = null, error = null)
    }

    private fun fail(msg: String) {
        _state.value = _state.value.copy(error = msg)
    }

    fun release() {
        stopTx()
        stopRx()
    }
}
