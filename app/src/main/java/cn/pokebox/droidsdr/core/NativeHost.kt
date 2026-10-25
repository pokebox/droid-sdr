package cn.pokebox.droidsdr.core

import android.util.Log

/**
 * JNI 宿主。
 *
 * 设计要点：native 库加载失败不能导致应用启动失败，[available] 是运行时算出来的，
 * 不是编译期常量。
 *
 * native 侧（`sdr_host.cpp` + `radio_engine.cpp`）负责：libhackrf 收发、FFT、每条 VFO 的
 * 解调链、音频混音、IQ 录制。Kotlin 侧只做参数转发、手势、绘制。
 */
object SdrNative {

    private const val TAG = "SdrNative"

    /** 加载失败的原因，null 表示可用。 */
    val loadError: String?

    val available: Boolean

    init {
        var err: String? = null
        try {
            // 顺序不能反：libsdrhost 依赖 libusb-1.0 与 libhackrf
            System.loadLibrary("usb-1.0")
            System.loadLibrary("hackrf")
            System.loadLibrary("sdrhost")
        } catch (t: Throwable) {
            err = t.message ?: t.javaClass.simpleName
            Log.w(TAG, "native host unavailable: $err")
        }
        loadError = err
        available = err == null
    }

    external fun initialize(root: String, resDir: String): Boolean
    external fun availableSources(): Array<String>

    /**
     * USB 设备句柄。
     *
     * Android 不允许 native 枚举 /dev/bus/usb，必须先由 Kotlin 侧
     * UsbManager.requestPermission → openDevice → getFileDescriptor，
     * 再把 fd 交给 libusb_wrap_sys_device。
     */
    external fun setUsbDevice(fd: Int, vid: Int, pid: Int): Boolean

    external fun selectSource(moduleName: String): Boolean
    external fun start(): Boolean

    /** 只停 rx，设备句柄仍开着；要真正释放设备必须调 [release]。 */
    external fun stop()

    /** stop_rx + hackrf_close。断开连接时必须调，否则下次 open_by_fd 会报"设备被占用"。 */
    external fun release()

    external fun setCenterFrequency(hz: Long)
    external fun setSampleRate(hz: Int)

    // 三个独立控件，与 HackRF 模块一一对应，不存在"总增益"
    external fun setLnaGain(db: Int)
    external fun setVgaGain(db: Int)
    external fun setAmpEnable(on: Boolean)
    external fun setBiasTee(on: Boolean)

    // ---- FFT ----
    external fun setFftSize(n: Int): Int
    external fun setFftRate(hz: Int): Int

    /** 当前显示窗口：通道落在这之外时只出静音，用户看不见的通道不该还在响。 */
    external fun setViewWindow(startHz: Long, endHz: Long)

    /**
     * 读一帧 FFT（dBFS）。
     * @return 写入的 bin 数；0 表示自上次读取以来没有新帧（**不是**静音）。
     */
    external fun readFft(out: FloatArray): Int

    // ---------------- IQ 录制 / 发射 ----------------

    /** 把 WAV 里的 IQ 通过 HackRF 发出去（半双工：发射期间接收会停）。 */
    external fun txPlay(path: String, centerHz: Long, vgaGain: Int, amp: Boolean): Boolean

    external fun txStop()

    external fun txRunning(): Boolean

    /** 发射进度 0..1。 */
    external fun txProgress(): Float

    // ---------------- 对讲（PTT）----------------

    /**
     * 开始对讲发射（半双工：会先停接收）。
     *
     * @param mode 0=NFM 1=WFM 2=AM。三种模式的频偏、音频带宽、预加重、
     *             是否带 19k 立体声导频都由 native 侧的 profile 决定，
     *             调用方不需要（也不应该）自己算频偏。
     */
    external fun pttStart(mode: Int, centerHz: Long, vgaGain: Int, amp: Boolean): Boolean

    /** 喂麦克风 PCM（48k 单声道，-1..1）。 */
    external fun pttPush(samples: FloatArray, count: Int)

    /** 停止发射并恢复接收。 */
    external fun pttStop()

    external fun pttActive(): Boolean

    // ---- VFO ----
    external fun vfoAdd(freqHz: Double, mode: Int, bandwidthHz: Double): Int
    external fun vfoRemove(id: Int)
    external fun vfoSetFreq(id: Int, hz: Double)
    external fun vfoSetMode(id: Int, mode: Int)
    external fun vfoSetBandwidth(id: Int, hz: Double)
    external fun vfoSetVolume(id: Int, v: Float)
    external fun vfoSetSquelch(id: Int, db: Float)
    /** 射频静噪门限（通道功率 dBFS，解调前）；<= -120 关闭。 */
    external fun vfoSetRfSquelch(id: Int, db: Float)
    /** 静音：只停扬声器，解调与录制照常（与静噪是两回事）。 */
    external fun vfoSetMuted(id: Int, muted: Boolean)

    /** 扬声器输出延迟（毫秒，10~20000）；只影响播放，录音仍是原速。 */
    external fun vfoSetDelay(id: Int, ms: Int)
    /** 打开/关闭该通道的音频录制抽头；rate 为录制采样率（48000 = 原样）。 */
    external fun vfoSetRecord(id: Int, on: Boolean, rate: Int)
    /** 取录制的 PCM（交错立体声 int16），返回帧数。 */
    external fun vfoRecordPull(id: Int, out: ShortArray): Int
    /** 当前通道功率（dBFS），界面上显示与设门限用。 */
    external fun vfoRfLevel(id: Int): Float
    /** 通道电平：解调之后的音频电平（音量之前），静音时仍有值。 */
    external fun vfoRawLevel(id: Int): Float
    external fun vfoSetDeemp(id: Int, on: Boolean)
    external fun vfoLevel(id: Int): Float

    // ---- 音频 ----
    external fun audioSampleRate(): Int

    /** 读交错立体声 int16；不足部分由 native 补零。返回实际有效帧数。 */
    external fun readAudio(out: ShortArray): Int
    external fun flushAudio()

    // ---- 录制 ----
    external fun recordStart(path: String): Boolean
    external fun recordStop()
    external fun recordedFrames(): Long

    /** 运行时状态 JSON，1Hz 轮询用。 */
    external fun statusJson(): String
}
