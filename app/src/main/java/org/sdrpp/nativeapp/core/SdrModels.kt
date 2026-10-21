package org.sdrpp.nativeapp.core

/**
 * 解调模式。与 SDR++ 的 DemodID 一一对应，字符串即后端使用的标识，
 * 不要改用枚举 ordinal 传参，后端按字符串匹配。
 */
enum class DemodMode(val id: String, val shortLabel: String) {
    AM("AM", "AM"),
    NFM("NFM", "NFM"),
    WFM("WFM", "WFM"),
    USB("USB", "USB"),
    LSB("LSB", "LSB"),
    CW("CW", "CW"),
    RAW("RAW", "RAW");

    companion object {
        fun fromId(id: String): DemodMode = entries.firstOrNull { it.id == id } ?: RAW
    }
}

/** 信号源种类。P2 阶段由 native 侧返回实际可用列表，这里只作为 UI 展示与 mock 用。 */
enum class SourceKind(val id: String, val displayName: String) {
    HACKRF("hackrf_source", "HackRF"),
    RTL_SDR("rtl_sdr_source", "RTL-SDR"),
    AIRSPY("airspy_source", "Airspy"),
    PLUTOSDR("plutosdr_source", "PlutoSDR"),
    FILE("file_source", "File"),
    RTL_TCP("rtl_tcp_source", "RTL-TCP"),
    SPYSERVER("spyserver_source", "SpyServer");

    companion object {
        fun fromId(id: String): SourceKind? = entries.firstOrNull { it.id == id }
    }
}

enum class ConnectionState { Disconnected, Scanning, Connecting, Connected, Error }

/** 连接层错误，UI 据此显示可恢复的操作路径。 */
enum class ConnectionError { UsbPermissionDenied, NoDevice, DeviceBusy, AudioFailure, Unknown }

/**
 * 信号源参数。
 *
 * 严格对齐 SDR++ 的模型：**参数属于模块，不属于应用**。
 * HackRF 模块暴露的就是 LNA / VGA / AMP 与 bias tee 这几个独立控件，
 * 没有"总增益"这种合成概念——之前我自造了一个总增益滑杆再拆给 LNA/VGA，
 * 结果和模块自己的两个滑杆互相打架，这是错的。
 *
 * 同理没有 antenna / autoGain：HackRF 没有天线切换接口，也没有硬件 AGC。
 * 其他模块（如 RTL-SDR 有 Tuner AGC）将来接入时应由模块自己上报可用控件，
 * 而不是在应用层写死。
 */
data class SourceConfig(
    val kind: SourceKind = SourceKind.HACKRF,
    val deviceName: String = "",
    val sampleRateHz: Int = 2_000_000,
    /** LNA：0–40 dB，步进 8 dB（HackRF 硬件只支持这个粒度）。 */
    val lnaGainDb: Int = 24,
    /** VGA：0–62 dB，步进 2 dB。 */
    val vgaGainDb: Int = 20,
    /** 前端放大器，约 +14 dB，会明显抬噪底。 */
    val ampEnabled: Boolean = false,
    val biasTee: Boolean = false
)

data class DemodConfig(
    val mode: DemodMode = DemodMode.NFM,
    val bandwidthHz: Int = 12_500,
    val squelchDb: Float = -60f,
    val volume: Float = 0.7f,
    val agc: Boolean = true,
    val snapToGrid: Boolean = false
)

/**
 * 调谐状态。centerHz 是硬件中心频率，vfoOffsetHz 是 VFO 相对中心的偏移，
 * 实际收听频率 = centerHz + vfoOffsetHz。分开存是为了支持"中心不动只动 VFO"的操作，
 * 这决定了瀑布是否重绘——中心不变时可以只移动标记，省一次 FFT 重置。
 */
data class TuningState(
    val centerHz: Long = 433_920_000L,
    val spanHz: Long = 2_400_000L,
    val vfoOffsetHz: Long = 0L
) {
    val vfoHz: Long get() = centerHz + vfoOffsetHz
    val minVfoHz: Long get() = centerHz - spanHz / 2
    val maxVfoHz: Long get() = centerHz + spanHz / 2
}

/**
 * 一帧频谱。bins 已换算为 dBFS（0 为满量程，负值越小信号越弱）。
 * 用 FloatArray 是因为长度通常 ≤ 4096，拷贝成本可接受；瀑布行才必须走 direct buffer。
 */
class SpectrumFrame(
    val bins: FloatArray,
    val floorDb: Float,
    val peakDb: Float
)

data class RuntimeStats(
    val droppedSamples: Long = 0,
    val cpuPercent: Float = 0f,
    val audioActive: Boolean = false
)

data class RecordingState(
    val active: Boolean = false,
    val elapsedMs: Long = 0L,
    val fileName: String = ""
)

data class Bookmark(
    val id: Long,
    val frequencyHz: Long,
    val name: String,
    val mode: DemodMode
)

/** 顶层 UI 状态。所有可变字段都通过 copy 更新，保证 Compose 能正确触发重组。 */
data class SdrUiState(
    val connection: ConnectionState = ConnectionState.Disconnected,
    val connectionError: ConnectionError? = null,
    val source: SourceConfig = SourceConfig(),
    val demod: DemodConfig = DemodConfig(),
    val tuning: TuningState = TuningState(),
    val stats: RuntimeStats = RuntimeStats(),
    val recording: RecordingState = RecordingState(),
    val bookmarks: List<Bookmark> = emptyList(),
    val signalStrengthDb: Float = -90f,
    /**
     * FFT / 瀑布刷新率（fps）。对应 SDR++ 的 Display→FFT rate。
     *
     * 这个值直接决定瀑布的"时间感"：60 fps 时 512 行只覆盖 8.5 秒，
     * 每行 16ms 一闪而过，看起来像闪屏而不是历史累积；
     * 20 fps 时覆盖 25 秒，纹理才连得起来。
     */
    val fftRateHz: Int = 20,
    /** HackRF 的常用采样率档位（硬件支持 2–20 MHz 连续可调，这些是常用值）。 */
    val sampleRates: List<Int> = listOf(2_000_000, 4_000_000, 8_000_000, 10_000_000, 16_000_000, 20_000_000)
)
