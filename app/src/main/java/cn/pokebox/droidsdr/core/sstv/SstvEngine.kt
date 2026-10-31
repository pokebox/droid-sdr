package cn.pokebox.droidsdr.core.sstv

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
import cn.pokebox.droidsdr.core.RecordStorage
import cn.pokebox.droidsdr.core.SdrNative
import cn.pokebox.droidsdr.core.Settings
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
    }

    companion object {
        private const val TAG = "SstvEngine"
        private const val RATE = 48_000

        /** 一次推给 native 的量（100 ms）。 */
        private const val TX_CHUNK = 4_800

        /** 发射时允许领先播放进度的量：太小会断，太大会被 native 的 1 s 上限丢掉。 */
        private const val TX_LEAD_SAMPLES = 9_600L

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
            rawMic = prefs.sstvRawMic
        )
    )
    val state: StateFlow<SstvUiState> = _state.asStateFlow()

    private var txJob: Job? = null
    @Volatile private var txCancel = false

    private var rxThread: Thread? = null
    @Volatile private var rxRun = false
    private var decoder: SstvDecoder? = null

    /** 接收位图：与解码器共用同一块 ARGB，按行增量刷新（整幅拷贝太贵）。 */
    private var rxBitmap: Bitmap? = null
    private var rxPaintedRows = 0

    private var previewBitmap: Bitmap? = null

    /** 麦克风输入录制（调试用）：把采集到的原始音频落盘，事后可以用"解码 WAV"复现。 */
    private var micWav: SstvWav.Writer? = null
    private var micWavFile: File? = null

    // ---------------------------------------------------------------- 选图

    fun setMode(mode: SstvMode) {
        val st = _state.value
        if (st.txRunning) return
        // 换模式要把图重新适配到新尺寸：320×256 与 800×616 的黑边不一样
        val img = st.image?.let { SstvImage.fit(it.argb, it.width, it.height, mode.width, mode.height) }
        _state.value = withPreview(st.copy(mode = mode, image = img))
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
        val img = st.image ?: return fail("先选一张图片")

        // 半双工：发射期间不接收。声卡通路可以自环（同一台手机发完自己解），
        // 那是唯一会让麦克风留在开门状态的场合，且必须由用户显式打开。
        if (!(st.txRoute == SstvRoute.SOUND && st.loopback)) stopRx()

        if (st.txRoute == SstvRoute.SOUND) startTxSpeaker(st, img) else startTxRadio(st, img)
    }

    /** 走 HackRF：NFM/AM 调制，半双工占用设备。 */
    private fun startTxRadio(st: SstvUiState, img: SstvImage) {
        if (!SdrNative.available) { fail("native 库不可用"); return }
        val vfoId = host.selectedVfoId() ?: run { fail("先选中一个通道"); return }
        if (!host.connected()) { fail("先连接设备"); return }
        val modeId = host.txMode() ?: run {
            fail("当前解调模式不支持发射，请把通道切到 NFM 或 AM")
            return
        }
        val freq = host.selectedFreqHz() ?: run { fail("通道没有频率"); return }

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
        if (!ok) { fail("发射启动失败"); return }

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
            try {
                while (!txCancel) {
                    val n = enc.read(buf, buf.size)
                    if (n <= 0) break
                    SdrNative.pttPushRaw(buf, n)
                    pushed += n

                    // 用墙钟给 native 喂料：pushed 领先播放位置一点点即可，
                    // 喂太多会被 native 的 1 秒上限截断（听感是"中间吞字"）。
                    val elapsedMs = System.currentTimeMillis() - started
                    val target = elapsedMs * RATE / 1000 + TX_LEAD_SAMPLES
                    if (pushed > target) {
                        val sleepMs = (pushed - target) * 1000 / RATE
                        if (sleepMs > 0) Thread.sleep(sleepMs)
                    }
                    if (System.currentTimeMillis() - lastReport > 500) {
                        lastReport = System.currentTimeMillis()
                        val p = pushed.toFloat() / enc.totalSamples
                        _state.value = _state.value.copy(
                            txProgress = p.coerceIn(0f, 1f),
                            txSeconds = (elapsedMs / 1000).toInt()
                        )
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
        if (minBuf <= 0) { fail("这台设备的扬声器不支持 48 kHz 输出"); return }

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
            fail("扬声器打不开（可能被其它应用占用）")
            return
        }

        // 自环：扬声器开始放之前就把麦克风挂上，开头那 300 ms 引导音也要收到
        if (st.loopback && !_state.value.rxRunning) {
            startRxMic()
            if (!_state.value.rxRunning) {
                fail("自环失败：麦克风打不开（检查录音权限）")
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

    /** 走 HackRF：解当前选中通道的音频（静噪之后、音量之前）。 */
    private fun startRxRadio() {
        if (!SdrNative.available) { fail("native 库不可用"); return }
        val vfoId = host.selectedVfoId() ?: run { fail("先选中一个通道"); return }

        val dec = SstvDecoder(RATE, imageListener())
        decoder = dec

        SdrNative.sstvTap(vfoId, true)
        rxRun = true
        _state.value = _state.value.copy(rxRunning = true, error = null)

        var tapVfo = vfoId
        rxThread = Thread({
            val buf = ShortArray(PULL_FRAMES * 2)
            val mono = FloatArray(PULL_FRAMES)
            var pulled = 0L
            var lastLevelAt = 0L
            while (rxRun) {
                // 用户换了通道：抽头跟着换，否则会一直解上一个频点的声音
                val want = host.selectedVfoId()
                if (want != null && want != tapVfo) {
                    runCatching { SdrNative.sstvTap(tapVfo, false) }
                    runCatching { SdrNative.sstvTap(want, true) }
                    tapVfo = want
                }
                val frames = try {
                    SdrNative.sstvPull(tapVfo, buf)
                } catch (t: Throwable) {
                    0
                }
                if (frames <= 0) {
                    Thread.sleep(5)
                    continue
                }
                var peak = 0f
                for (i in 0 until frames) {
                    val v = buf[i * 2] / 32768f
                    mono[i] = v
                    if (abs(v) > peak) peak = abs(v)
                }
                dec.feed(mono, frames)
                pulled += frames
                val now = System.currentTimeMillis()
                if (now - lastLevelAt > 150) {
                    lastLevelAt = now
                    _state.value = _state.value.copy(rxLevel = meterOf(peak))
                }
            }
            runCatching { SdrNative.sstvTap(tapVfo, false) }
            Log.i(TAG, "RX stop: $pulled frames")
        }, "sstv-rx").apply { start() }
    }

    /**
     * 走手机麦克风：把对讲机/另一台手机的扬声器对着手机就能解。
     *
     * 音源优先 UNPROCESSED（完全绕过 AGC/降噪/回声消除）。SSTV 判的是频率，
     * AGC 本身不致命，但降噪会在弱信号时把音调"抹平"，解出来是满屏噪点。
     */
    private fun startRxMic() {
        val raw = _state.value.rawMic
        val rec = openMic(raw)
        if (rec == null) {
            fail("麦克风打不开：检查录音权限，或换一台设备")
            return
        }
        // 按**实际**速率解码：设备给 44.1k 而我们按 48k 解释的话，
        // 1500 Hz 会变成 1378 Hz，VIS 与灰度全部错位——电平看着有，图就是出不来。
        val rate = rec.sampleRate.takeIf { it > 0 } ?: RATE
        val srcName = if (raw) "UNPROCESSED" else "MIC"
        val dec = SstvDecoder(rate, imageListener())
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

        rxThread = Thread({
            val buf = FloatArray(MIC_CHUNK)
            var total = 0L
            var peak = 0f
            var lastLevelAt = 0L
            while (rxRun) {
                val n = try {
                    rec.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                } catch (t: Throwable) {
                    -1
                }
                if (n <= 0) {
                    if (n < 0) break
                    // 0 不一定是结束，可能只是这一拍没数据；空转会烧满一个核
                    Thread.sleep(2)
                    continue
                }
                var blockPeak = 0f
                for (i in 0 until n) {
                    val a = abs(buf[i])
                    if (a > blockPeak) blockPeak = a
                }
                if (recordInput) {
                    runCatching { micWav?.write(buf, n) }
                }
                // 原始样本直接进解码器，**不做任何增益**。
                //
                // 曾经在解码前加过自动增益（把 -30 dBFS 拉到 -6），结果反而解不出来：
                // 安静时 AGC 顶到上限 ×64，信号一进来立刻削波，削出来的谐波正好盖掉
                // VIS 头——同一段音频存成 WAV 离线解是好的，实时就是不行。
                // 鉴频器对幅度本来就不敏感（-60 dBFS 都能解），增益纯属帮倒忙。
                dec.feed(buf, n)
                total += n

                if (blockPeak > peak) peak = blockPeak
                val now = System.currentTimeMillis()
                if (now - lastLevelAt > 100) {
                    lastLevelAt = now
                    _state.value = _state.value.copy(
                        rxLevel = meterOf(peak),
                        micDbfs = dbfsOf(peak)
                    )
                    peak = 0f
                }
            }
            runCatching { rec.stop() }
            runCatching { rec.release() }
            val wav = micWav
            micWav = null
            runCatching { wav?.close() }
            if (wav != null) {
                micWavFile?.let { f -> publishMicRecording(f) }
                micWavFile = null
            }
            _state.value = _state.value.copy(micRate = 0)
            Log.i(TAG, "RX(麦克风) stop: $total frames")
        }, "sstv-mic").apply { start() }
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
        if (!_state.value.rxRunning && rxThread == null) return
        rxRun = false
        rxThread?.join(800)
        rxThread = null
        decoder?.flush()
        decoder = null
        _state.value = _state.value.copy(rxRunning = false)
    }

    // ---------------------------------------------------------------- 文件

    /** 把待发图片按当前模式导出成 WAV（给对端 App 或用播放器测试）。 */
    fun exportWav() {
        val st = _state.value
        val img = st.image ?: run { fail("先选一张图片"); return }
        if (st.busy != null) return
        _state.value = st.copy(busy = "正在生成 WAV…")
        scope.launch(Dispatchers.IO) {
            val out = runCatching { writeWav(st.mode, img) }.getOrNull()
            _state.value = _state.value.copy(
                busy = null,
                message = out?.let { "已保存 $it" },
                error = if (out == null) "WAV 生成失败" else null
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
        _state.value = _state.value.copy(busy = "正在解码 WAV…", error = null)
        scope.launch(Dispatchers.IO) {
            val file = runCatching { copyToCache(uri) }.getOrNull()
            if (file == null) {
                _state.value = _state.value.copy(busy = null, error = "打不开这个文件")
                return@launch
            }
            val audio = SstvWav.read(file)
            if (audio == null) {
                _state.value = _state.value.copy(busy = null, error = "不是有效的 WAV（PCM 或 float32）")
                return@launch
            }
            val rate = audio.rate.coerceAtLeast(8_000)
            val dec = SstvDecoder(rate, imageListener())
            // 文件里没有 VIS（自己录的片段）时用面板上选的模式硬解
            _state.value = _state.value.copy(busy = "正在解码 ${file.name}…")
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
                _state.value = _state.value.copy(busy = "没有 VIS，按 ${_state.value.mode.label} 再解一遍…")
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
                    "没识别到 SSTV 信号（可能不是 SSTV，或信号太弱）" else null
            )
        }
    }

    /**
     * 解码回调 → 界面状态。三条来源（SDR / 麦克风 / WAV 文件）共用同一份，
     * 否则"实时收"和"文件解"会渐渐长得不一样（比如一处刷新了电平、另一处没有）。
     */
    private fun imageListener() = object : SstvDecoder.Listener {
        override fun onMode(mode: SstvMode, image: SstvImage) {
            rxBitmap = Bitmap.createBitmap(mode.width, mode.height, Bitmap.Config.ARGB_8888)
            rxPaintedRows = 0
            _state.value = _state.value.copy(
                rxMode = mode, rxImage = rxBitmap, rxRows = 0,
                rxVersion = _state.value.rxVersion + 1, mode = mode
            )
        }

        override fun onProgress(mode: SstvMode, image: SstvImage, rows: Int) {
            val bmp = rxBitmap ?: return
            if (rows <= rxPaintedRows) return
            val from = rxPaintedRows
            // 只刷新增的行：640×496 整幅拷贝一次 1.2 MB，每 4 行做一次太浪费
            runCatching {
                bmp.setPixels(image.argb, from * mode.width, mode.width, 0, from, mode.width, rows - from)
            }
            rxPaintedRows = rows
            // 电平不在这里更新：解码进度几秒才来一次，而"对准麦克风"需要 10 Hz 的反馈，
            // 见两条采集循环里的电平计算。
            _state.value = _state.value.copy(
                rxRows = rows,
                rxVersion = _state.value.rxVersion + 1
            )
        }

        override fun onComplete(mode: SstvMode, image: SstvImage) {
            _state.value = _state.value.copy(
                rxRows = mode.height, rxVersion = _state.value.rxVersion + 1
            )
        }
    }

    /** 把收到的图存到相册（Pictures/droidSDR）。返回给用户看的说明。 */
    fun saveRxImage(): String? {
        val bmp = rxBitmap ?: return null
        val mode = _state.value.rxMode ?: return null
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "sstv_${mode.id}_$stamp.png"
        val ok = runCatching { saveBitmap(bmp, name) }.getOrDefault(false)
        _state.value = _state.value.copy(
            message = if (ok) "已保存到相册 Pictures/droidSDR/$name" else null,
            error = if (ok) null else "保存失败"
        )
        return if (ok) name else null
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
        _state.value = _state.value.copy(message = "输入录音已保存到 Music/droidSDR/${f.name}")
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
