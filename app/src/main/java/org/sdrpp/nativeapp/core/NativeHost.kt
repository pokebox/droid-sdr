package org.sdrpp.nativeapp.core

import android.util.Log

/**
 * JNI 宿主。SDR++ 的 C++ core 通过这里被 Kotlin 驱动。
 *
 * 设计要点：native 库加载失败不能导致应用启动失败。P1 阶段没有编译 native，
 * 或者用户装了不带 .so 的构建时，必须优雅退化到演示数据，否则界面直接白屏。
 * 所以 [available] 是启动时算出来的，不是编译期常量。
 */
object SdrNative {

    private const val TAG = "SdrNative"

    /** 加载失败的原因，null 表示可用。UI 的"关于"页可以直接显示它，省去猜。 */
    val loadError: String?

    val available: Boolean

    init {
        var err: String? = null
        try {
            System.loadLibrary("sdrhost")
        } catch (t: Throwable) {
            err = t.message ?: t.javaClass.simpleName
            Log.w(TAG, "native host unavailable, falling back to demo data: $err")
        }
        loadError = err
        available = err == null
    }

    /**
     * 初始化 core。
     *
     * @param root 应用私有目录（对应 SDR++ 的 root，插件、配置都在其下）
     * @param resDir 资源目录（colormaps、bandplans）
     */
    external fun initialize(root: String, resDir: String): Boolean

    /** 已加载的信号源模块名列表，来自 ModuleManager。 */
    external fun availableSources(): Array<String>

    /**
     * USB 设备句柄。
     *
     * Android 不允许 native 直接枚举 /dev/bus/usb，必须先由 Kotlin 侧
     * UsbManager.requestPermission → openDevice → getFileDescriptor，
     * 再把 fd 交给 libusb_wrap_sys_device。vid/pid 用于匹配驱动。
     */
    external fun setUsbDevice(fd: Int, vid: Int, pid: Int): Boolean

    external fun selectSource(moduleName: String): Boolean
    external fun start(): Boolean

    /**
     * 停止数据流。
     * 注意：只是 stop_rx，设备句柄仍然开着。要真正释放设备（让下次能重新打开）
     * 必须调 [release]。
     */
    external fun stop()

    /**
     * 关闭设备并释放句柄（stop_rx + hackrf_close）。
     * 断开连接时必须调这个，否则 libhackrf 一直持有设备，
     * 下次 hackrf_open_by_fd 会失败——表现为"设备被占用"。
     */
    external fun release()

    external fun setCenterFrequency(hz: Long)
    external fun setVfoOffset(hz: Long)
    external fun setSampleRate(hz: Int)

    // 增益是三个独立控件，与 HackRF 模块暴露的 LNA/VGA/AMP 一一对应。
    // 不存在"总增益"——那是应用层自造的抽象，会和模块参数打架。
    external fun setLnaGain(db: Int)
    external fun setVgaGain(db: Int)
    external fun setAmpEnable(on: Boolean)
    external fun setBiasTee(on: Boolean)

    external fun setDemodulation(mode: String, bandwidthHz: Int)

    /**
     * 读一帧 FFT（dBFS）。
     * @return 实际写入的 bin 数；0 表示本帧无新数据（不要当成静音处理）。
     */
    external fun readFft(out: FloatArray): Int

    /** 运行时状态，JSON 字符串（掉帧、采样率、错误）。前端轮询频率 1Hz。 */
    external fun statusJson(): String
}

/**
 * 真实设备的数据源。与 [MockSpectrumProducer] 实现同一接口，
 * 所以 [SdrController] 不需要知道自己拿的是真数据还是演示数据。
 */
class NativeSpectrumProducer(
    override val bins: Int = SdrController.FFT_BINS
) : SpectrumProducer {

    /**
     * 初值必须是噪声底而不是 0。
     * 0 在 dBFS 里等于满量程，映射到色图高端会是一整片高亮色（Turbo 下是红的），
     * 看起来像"所有频点都有强信号"——这是最容易被误读的假象。
     */
    private val out = FloatArray(bins) { -120f }
    private var lastNonZero = 0

    /** 与 [SPECTRUM_FLOOR_DB] 保持一致：动态范围决定瀑布纹理是否可辨。 */
    override val floorDb: Float = SPECTRUM_FLOOR_DB
    override val ceilingDb: Float = SPECTRUM_CEIL_DB

    override fun next(): FloatArray {
        val n = SdrNative.readFft(out)
        if (n > 0) lastNonZero = n
        // 无新数据时返回上一帧：瀑布会静止，但不会闪成噪声底（那会被误读成断流）。
        return out
    }
}
