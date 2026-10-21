package org.sdrpp.nativeapp.core

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * 界面状态与数据流的持有者。
 *
 * 这里刻意把状态拆成三个互不相干的通道，因为它们的变化频率差了三个数量级：
 *
 * | 通道 | 频率 | 用途 |
 * |------|------|------|
 * | [uiState] | 用户操作时（< 5 Hz） | 设备、解调、布局、书签 |
 * | [spectrum] | 30–60 Hz | 频谱曲线，只被 Canvas 订阅 |
 * | [waterfall] | 30–60 行/秒 | 环形缓冲，完全不经过 Flow |
 *
 * 如果全部塞进一个 StateFlow，瀑布每写一行都会让整个界面重组一次，
 * 360dp 的手机上会直接掉到个位数帧率。
 */
class SdrController(app: Application) : AndroidViewModel(app) {

    private val usb = UsbAccess(app)

    /**
     * 必须持有到断开为止。fd 由 UsbDeviceConnection 持有，
     * 一旦这个引用被回收，native 侧的传输会立刻开始失败。
     */
    private var usbHandle: UsbAccess.Handle? = null

    /** 调谐目标值，跨线程读写；-1 表示没有待发目标。 */
    @Volatile
    private var pendingFreq: Long = -1L
    private var tuneJob: Job? = null

    private val _uiState = MutableStateFlow(SdrUiState())
    val uiState: StateFlow<SdrUiState> = _uiState.asStateFlow()

    private val _spectrum = MutableStateFlow<FloatArray>(FloatArray(FFT_BINS))
    val spectrum: StateFlow<FloatArray> = _spectrum.asStateFlow()

    /** 峰值保持轨迹，独立于实时曲线，避免两者互相触发重组。 */
    private val _peakHold = MutableStateFlow<FloatArray>(FloatArray(FFT_BINS).also { it.fill(-120f) })
    val peakHold: StateFlow<FloatArray> = _peakHold.asStateFlow()

    val waterfall = WaterfallBuffer(FFT_BINS, WATERFALL_ROWS)

    /**
     * 有 native core 就用真实设备，否则退回演示数据。
     * 同一个 APK 在两种情况下都能启动，UI 层不需要任何分支。
     */
    private val nativeProducer: SpectrumProducer? =
        if (SdrNative.available) NativeSpectrumProducer(FFT_BINS) else null

    /**
     * 未连接时返回 null，**不产数据**。
     *
     * 早先这里回退到演示数据，是为了让界面在没接硬件时也能走查；
     * 但那会让用户看到波形误以为设备在工作。空着才是诚实的。
     */
    private fun currentProducer(): SpectrumProducer? =
        if (_uiState.value.connection == ConnectionState.Connected) nativeProducer else null
    private val lineBuffer = ByteArray(FFT_BINS)
    private var renderJob: Job? = null

    /** 当前是否处于"界面覆盖层打开"状态，用于把帧率从 60 降到 30。 */
    @Volatile
    private var lowPowerMode = false

    /** 重新开始计算频谱的时间戳，用于模拟重配置导致的短暂中断。 */
    @Volatile
    private var reconfigureUntilMs = 0L

    init {
        startStreaming()
    }

    private fun startStreaming() {
        renderJob?.cancel()
        renderJob = viewModelScope.launch {
            var lastPeakDecay = 0L
            while (isActive) {
                // 帧率取用户设置：这不只是性能选项，它决定瀑布的时间跨度
                val frameHz = _uiState.value.fftRateHz.coerceIn(5, 60)
                val period = 1000L / frameHz
                val t0 = System.currentTimeMillis()

                if (t0 >= reconfigureUntilMs) {
                    val p = currentProducer()
                    if (p == null) {
                        // 未连接：清空频谱，界面显示为空图而不是伪造波形
                        if (_spectrum.value.any { it > -119.5f }) {
                            _spectrum.value = FloatArray(FFT_BINS) { -120f }
                            _peakHold.value = FloatArray(FFT_BINS) { -120f }
                        }
                    } else {
                        val bins = p.next()
                        _spectrum.value = bins
                        WaterfallScale.line(bins, p.floorDb, p.ceilingDb, lineBuffer)
                        waterfall.push(lineBuffer)

                        // 峰值保持：每 500ms 衰减 1dB，模拟真实仪器的慢回落
                        if (t0 - lastPeakDecay > 500) {
                            lastPeakDecay = t0
                            val peak = _peakHold.value
                            val next = FloatArray(bins.size)
                            for (i in bins.indices) {
                                next[i] = max(bins[i], peak[i] - 1f).coerceAtLeast(p.floorDb)
                            }
                            _peakHold.value = next
                        }

                        val pk = peakDb(bins)
                        _uiState.value = _uiState.value.copy(signalStrengthDb = pk)
                    }
                }

                val elapsed = System.currentTimeMillis() - t0
                delay((period - elapsed).coerceAtLeast(1))
            }
        }
    }

    // ---------------------------------------------------------------- 调谐

    /**
     * 按比例调谐。
     *
     * [fraction] 是拖动距离占频谱宽度的比例（正 = 向右 = 频率升高）。
     * 灵敏度以 312dp 的虚拟轴宽为基准：窄跨度时自动降低灵敏度，
     * 否则 200 kHz 跨度下移动 1dp 会跳 600 Hz，根本对不准。
     */
    fun tuneByFraction(fraction: Float) {
        val st = _uiState.value.tuning
        val delta = (st.spanHz * fraction).toLong()
        if (delta == 0L) return
        setVfoFrequency(st.vfoHz + delta)
    }

    /** 绝对设定 VFO 频率；超出当前跨度一半时自动平移中心频率（auto-pan）。 */
    fun setVfoFrequency(hz: Long) {
        val cur = _uiState.value
        val st = cur.tuning

        // 直连模式没有解调链，硬件只接受一个中心频率。
        // 所以"调谐"必须直接改中心频率——否则 VFO 只是在 span 内部偏移，
        // 硬件完全不知道，用户看到的就是"调频率没反应"。
        // 浏览周围频谱用双指平移（只改 center，不动 VFO）。
        if (SdrNative.available) {
            _uiState.value = cur.copy(tuning = st.copy(centerHz = hz, vfoOffsetHz = 0L))
            pushFrequency(hz)
            return
        }

        var offset = hz - st.centerHz
        var center = st.centerHz

        val half = st.spanHz / 2
        if (offset > half) {
            center = hz - half
            offset = half
        } else if (offset < -half) {
            center = hz + half
            offset = -half
        }

        _uiState.value = cur.copy(
            tuning = st.copy(centerHz = center, vfoOffsetHz = offset)
        )
    }

    /**
     * 调谐下发（节流 + 后台线程）。
     *
     * hackrf_set_freq 是同步 USB 控制传输，实测单次 10–20 ms。拖动时如果每帧调一次，
     * UI 线程会被这个调用反复堵住——用户看到的就是"拖指针非常卡"。
     * 这里只保留最新目标值，由 IO 线程按 80 ms 间隔下发；
     * 松手时最后那个目标值一定会被发出去，不会停在中间频率。
     */
    private fun pushFrequency(hz: Long) {
        if (!SdrNative.available) return
        pendingFreq = hz
        if (tuneJob?.isActive == true) return
        tuneJob = viewModelScope.launch(Dispatchers.IO) {
            while (pendingFreq > 0L) {
                val target = pendingFreq
                pendingFreq = -1L
                runCatching { SdrNative.setCenterFrequency(target) }
                delay(80)
            }
        }
    }

    /** 双指捏合缩放。锚点频率在缩放过程中保持不动，这是"放大某根信号"的必要条件。 */
    fun zoomBy(factor: Float, anchorHz: Long) {
        val cur = _uiState.value
        val st = cur.tuning
        val newSpan = clampSpan((st.spanHz / factor).toLong())
        if (newSpan == st.spanHz) return

        val anchorOffset = anchorHz - st.centerHz
        val ratio = newSpan.toDouble() / st.spanHz
        // 锚点相对中心的位置按比例缩放后再反推中心，保证锚点在屏幕上不移动
        val newCenter = anchorHz - (anchorOffset * ratio).toLong()

        val halfNew = newSpan / 2
        val vfoOffset = (st.vfoHz - newCenter).coerceIn(-halfNew, halfNew)

        _uiState.value = cur.copy(
            tuning = st.copy(centerHz = newCenter, spanHz = newSpan, vfoOffsetHz = vfoOffset)
        )
    }

    /** 双指平移：整体搬移频谱窗口，VFO 相对屏幕的位置保持不变。 */
    fun panByFraction(fraction: Float) {
        val cur = _uiState.value
        val st = cur.tuning
        val delta = (st.spanHz * fraction).toLong()
        if (delta == 0L) return
        _uiState.value = cur.copy(tuning = st.copy(centerHz = st.centerHz - delta))
    }

    fun setSpan(hz: Long) {
        val cur = _uiState.value
        val st = cur.tuning
        val newSpan = clampSpan(hz)
        val half = newSpan / 2
        val offset = (st.vfoHz - st.centerHz).coerceIn(-half, half)
        _uiState.value = cur.copy(tuning = st.copy(spanHz = newSpan, vfoOffsetHz = offset))
    }

    /** 步进调谐，供 +/- 按钮与旋钮使用。 */
    fun stepBy(hz: Long) {
        setVfoFrequency(_uiState.value.tuning.vfoHz + hz)
    }

    /** 把 VFO 移到某个绝对频率并保证在视野中央附近。 */
    fun gotoFrequency(hz: Long) {
        val cur = _uiState.value
        _uiState.value = cur.copy(
            tuning = cur.tuning.copy(centerHz = hz, vfoOffsetHz = 0L)
        )
    }

    // ---------------------------------------------------------------- 解调

    fun setDemodMode(mode: DemodMode) {
        val cur = _uiState.value
        // 切换模式时给一个合理的默认带宽，否则 NFM 切到 WFM 会听不出东西
        val bw = when (mode) {
            DemodMode.WFM -> 180_000
            DemodMode.NFM -> 12_500
            DemodMode.AM -> 10_000
            DemodMode.USB, DemodMode.LSB -> 2_700
            DemodMode.CW -> 500
            DemodMode.RAW -> 200_000
        }
        _uiState.value = cur.copy(demod = cur.demod.copy(mode = mode, bandwidthHz = bw))
        if (SdrNative.available) SdrNative.setDemodulation(mode.id, bw)
    }

    fun setBandwidth(hz: Int) {
        val cur = _uiState.value
        _uiState.value = cur.copy(demod = cur.demod.copy(bandwidthHz = hz.coerceIn(100, 500_000)))
    }

    fun setSquelch(db: Float) {
        val cur = _uiState.value
        _uiState.value = cur.copy(demod = cur.demod.copy(squelchDb = db.coerceIn(-120f, 0f)))
    }

    fun setVolume(v: Float) {
        val cur = _uiState.value
        _uiState.value = cur.copy(demod = cur.demod.copy(volume = v.coerceIn(0f, 1f)))
    }

    fun setAgc(on: Boolean) {
        val cur = _uiState.value
        _uiState.value = cur.copy(demod = cur.demod.copy(agc = on))
    }

    fun setSnapToGrid(on: Boolean) {
        val cur = _uiState.value
        _uiState.value = cur.copy(demod = cur.demod.copy(snapToGrid = on))
    }

    // ---------------------------------------------------------------- 信号源

    /**
     * 改变会重建数据流的参数（采样率）时，模拟 1.2s 的重配置中断：
     * 与真实硬件行为一致，也用来验证 UI 在无数据时的表现。
     */
    /**
     * 采样率变更。
     *
     * 除了下发硬件，还必须同步界面 span —— 否则用户改完采样率画面毫无变化，
     * 因为「看的频率范围」还是旧值。原版 SDR++ 改采样率时 waterfall 带宽会跟着变。
     */
    fun setSampleRate(hz: Int) {
        val cur = _uiState.value
        _uiState.value = cur.copy(
            source = cur.source.copy(sampleRateHz = hz),
            tuning = cur.tuning.copy(spanHz = hz.toLong())
        )
        if (SdrNative.available) {
            viewModelScope.launch(Dispatchers.IO) { SdrNative.setSampleRate(hz) }
        } else {
            reconfigureUntilMs = System.currentTimeMillis() + 1_200
        }
    }

    /** FFT / 瀑布刷新率。改这个会重启渲染循环。 */
    fun setFftRate(hz: Int) {
        val v = hz.coerceIn(5, 60)
        if (v == _uiState.value.fftRateHz) return
        _uiState.value = _uiState.value.copy(fftRateHz = v)
        startStreaming()
    }

    /**
     * LNA / VGA / AMP 是 HackRF 模块的三个**独立**控件，互不合成。
     * 步进取硬件支持的粒度：LNA 8 dB、VGA 2 dB —— 传任意值也不会更细，
     * 所以在 UI 层就吸附好，避免用户拖到 23 却实际是 24。
     */
    fun setLnaGain(db: Int) {
        val cur = _uiState.value
        val v = (db / 8 * 8).coerceIn(0, 40)
        _uiState.value = cur.copy(source = cur.source.copy(lnaGainDb = v))
        if (SdrNative.available) SdrNative.setLnaGain(v)
    }

    fun setVgaGain(db: Int) {
        val cur = _uiState.value
        val v = (db / 2 * 2).coerceIn(0, 62)
        _uiState.value = cur.copy(source = cur.source.copy(vgaGainDb = v))
        if (SdrNative.available) SdrNative.setVgaGain(v)
    }

    fun setAmpEnabled(on: Boolean) {
        val cur = _uiState.value
        _uiState.value = cur.copy(source = cur.source.copy(ampEnabled = on))
        if (SdrNative.available) SdrNative.setAmpEnable(on)
    }

    fun setBiasTee(on: Boolean) {
        val cur = _uiState.value
        _uiState.value = cur.copy(source = cur.source.copy(biasTee = on))
        if (SdrNative.available) SdrNative.setBiasTee(on)
    }

    fun selectSourceKind(kind: SourceKind) {
        val cur = _uiState.value
        _uiState.value = cur.copy(
            source = cur.source.copy(kind = kind, deviceName = defaultDeviceName(kind)),
            connection = ConnectionState.Disconnected,
            connectionError = null
        )
    }

    private fun defaultDeviceName(kind: SourceKind): String = when (kind) {
        SourceKind.FILE -> "recordings/sample.wav"
        SourceKind.RTL_TCP -> "127.0.0.1:1234"
        SourceKind.SPYSERVER -> "spyserver.example:5555"
        else -> kind.displayName
    }

    /** 连接状态机。P2 换成 native 回调驱动，接口保持不变。 */
    fun connect() {
        val cur = _uiState.value
        if (cur.connection == ConnectionState.Connecting || cur.connection == ConnectionState.Scanning) return

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(connection = ConnectionState.Scanning, connectionError = null)

            if (!SdrNative.available) {
                // 无 native 时走演示流程，保证 UI 可完整走查
                delay(700)
                _uiState.value = _uiState.value.copy(connection = ConnectionState.Connecting)
                delay(900)
                _uiState.value = _uiState.value.copy(
                    connection = ConnectionState.Connected,
                    connectionError = null
                )
                return@launch
            }

            val app = getApplication<Application>()
            val root = app.filesDir.absolutePath
            if (!withContext(Dispatchers.IO) { SdrNative.initialize(root, "$root/res") }) {
                reportError(ConnectionError.Unknown)
                return@launch
            }

            val devices = usb.findDevices()
            if (devices.isEmpty()) {
                reportError(ConnectionError.NoDevice)
                return@launch
            }

            _uiState.value = _uiState.value.copy(connection = ConnectionState.Connecting)

            // 系统会弹授权框，这里挂起等用户点
            val opened = usb.requestAndOpen(devices.first())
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

            val handle = opened.getOrThrow()
            usbHandle = handle

            val started = withContext(Dispatchers.IO) {
                val s = _uiState.value.source

                // 必须**先打开设备**再下发参数。
                // native 侧每个 set_* 都有 `if (!g_dev) return`，
                // 顺序反了不会报错，只是所有参数被静默丢弃、硬件用上电默认值——
                // 表现就是"改采样率/增益没反应"。
                if (!SdrNative.setUsbDevice(handle.fd, handle.device.vendorId, handle.device.productId)) {
                    return@withContext false
                }

                SdrNative.setSampleRate(s.sampleRateHz)
                SdrNative.setLnaGain(s.lnaGainDb)
                SdrNative.setVgaGain(s.vgaGainDb)
                SdrNative.setAmpEnable(s.ampEnabled)
                SdrNative.setBiasTee(s.biasTee)
                SdrNative.setCenterFrequency(_uiState.value.tuning.vfoHz)
                SdrNative.start()
            }

            if (!started) {
                reportError(ConnectionError.DeviceBusy)
                return@launch
            }
            _uiState.value = _uiState.value.copy(
                connection = ConnectionState.Connected,
                connectionError = null
            )
        }
    }

    fun disconnect() {
        val cur = _uiState.value
        _uiState.value = cur.copy(connection = ConnectionState.Disconnected, recording = RecordingState())

        val handle = usbHandle
        usbHandle = null
        viewModelScope.launch(Dispatchers.IO) {
            // 顺序很重要：先关设备（hackrf_close，否则句柄一直占着，
            // 下次 open_by_fd 会报"设备被占用"），再释放 fd。
            if (SdrNative.available) {
                runCatching { SdrNative.release() }
            }
            runCatching { handle?.connection?.close() }
        }
    }

    fun reportError(err: ConnectionError) {
        _uiState.value = _uiState.value.copy(connection = ConnectionState.Error, connectionError = err)
    }

    // ---------------------------------------------------------------- 录音

    fun toggleRecording() {
        val cur = _uiState.value
        if (cur.connection != ConnectionState.Connected) return

        if (cur.recording.active) {
            _uiState.value = cur.copy(recording = RecordingState())
            return
        }

        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        _uiState.value = cur.copy(
            recording = RecordingState(active = true, elapsedMs = 0, fileName = "rec_$stamp.wav")
        )
        viewModelScope.launch {
            var ms = 0L
            while (_uiState.value.recording.active) {
                delay(200)
                ms += 200
                val s = _uiState.value
                if (!s.recording.active) break
                _uiState.value = s.copy(recording = s.recording.copy(elapsedMs = ms))
            }
        }
    }

    // ---------------------------------------------------------------- 书签

    fun addBookmark() {
        val cur = _uiState.value
        val hz = cur.tuning.vfoHz
        val name = FreqFormat.compact(hz, 3)
        val id = (cur.bookmarks.maxOfOrNull { it.id } ?: 0L) + 1
        _uiState.value = cur.copy(
            bookmarks = cur.bookmarks + Bookmark(id, hz, name, cur.demod.mode)
        )
    }

    fun removeBookmark(id: Long) {
        val cur = _uiState.value
        _uiState.value = cur.copy(bookmarks = cur.bookmarks.filterNot { it.id == id })
    }

    fun recallBookmark(b: Bookmark) {
        gotoFrequency(b.frequencyHz)
        setDemodMode(b.mode)
    }

    // ---------------------------------------------------------------- 帧率

    /** 覆盖层打开时的降帧已由用户的 FFT rate 设置统一控制，这里保留接口但不再单独降帧。 */
    fun setLowPowerMode(on: Boolean) {
        lowPowerMode = on
    }

    /** 数字输入框解析后跳转，支持 kHz/MHz 后缀。 */
    fun parseAndGoto(text: String): Boolean {
        val t = text.trim().lowercase().replace(" ", "")
        if (t.isEmpty()) return false
        val mult = when {
            t.endsWith("ghz") -> 1_000_000_000.0
            t.endsWith("mhz") -> 1_000_000.0
            t.endsWith("khz") -> 1_000.0
            t.endsWith("hz") -> 1.0
            else -> 1_000_000.0   // 无单位按 MHz 解释，这是最常用的输入习惯
        }
        val num = t.removeSuffix("ghz").removeSuffix("mhz").removeSuffix("khz").removeSuffix("hz")
            .toDoubleOrNull() ?: return false
        if (num <= 0) return false
        gotoFrequency((num * mult).toLong())
        return true
    }

    /** 按当前跨度换算：1 dp 对应多少 Hz，供手势灵敏度计算。 */
    fun hzPerDp(axisWidthDp: Float): Float {
        if (axisWidthDp <= 0f) return 0f
        return _uiState.value.tuning.spanHz / axisWidthDp
    }

    override fun onCleared() {
        renderJob?.cancel()
        if (SdrNative.available) {
            // release 内部会先 stop_rx 再 close，不能只调 stop
            runCatching { SdrNative.release() }
        }
        runCatching { usbHandle?.connection?.close() }
        usbHandle = null
        super.onCleared()
    }

    companion object {
        /** FFT 点数。1024 在 1080p 宽度下每个 bin 约 1 像素，视觉密度刚好。 */
        const val FFT_BINS = 1024

        /** 瀑布保留行数。512 行在 60 行/秒下约 8.5 秒历史。 */
        const val WATERFALL_ROWS = 512
    }
}
