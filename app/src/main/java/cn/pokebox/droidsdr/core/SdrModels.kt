package cn.pokebox.droidsdr.core

import cn.pokebox.droidsdr.core.i18n.tr
import cn.pokebox.droidsdr.core.i18n.trn

import androidx.compose.ui.graphics.Color

/**
 * 解调模式。
 *
 * [nativeId] 必须与 `radio_engine.h` 的 DemodId 完全一致——native 侧按 int 分发，
 * 重排会静默解错模式。
 *
 * 带宽上下限、默认值、VFO 参考点都有依据（SSB 2.8k、CW 200Hz、WFM 150k），
 * 不要按"听起来差不多"随手改。
 */
enum class DemodMode(
    val id: String,
    val nativeId: Int,
    val label: String,
    val defaultBw: Int,
    val minBw: Int,
    val maxBw: Int,
    val deempAllowed: Boolean,
    val ref: VfoRef,
    val snapHz: Long
) {
    NFM("NFM", 0, "NFM", 12_500, 1_000, 50_000, true, VfoRef.CENTER, 2_500),
    WFM("WFM", 1, "WFM", 150_000, 50_000, 250_000, true, VfoRef.CENTER, 100_000),
    AM("AM", 2, "AM", 10_000, 1_000, 15_000, false, VfoRef.CENTER, 1_000),
    DSB("DSB", 3, "DSB", 4_600, 1_000, 12_000, false, VfoRef.CENTER, 100),
    USB("USB", 4, "USB", 2_800, 500, 12_000, false, VfoRef.LOWER, 100),
    // CW 的 snap 是 10 Hz 不是 100：200 Hz 带宽里 100 Hz 一格等于只有两个落点。
    CW("CW", 5, "CW", 200, 50, 500, false, VfoRef.CENTER, 10),
    LSB("LSB", 6, "LSB", 2_800, 500, 12_000, false, VfoRef.UPPER, 100),
    // RAW 的带宽锁死在音频采样率上，snap 取 2500。
    RAW("RAW", 7, "RAW", 48_000, 48_000, 48_000, false, VfoRef.CENTER, 2_500);

    /** 该模式是否真的能出声（RAW 只是把 IQ 当音频放，不算解调）。 */
    val audible: Boolean get() = this != RAW

    /**
     * 该模式是否有可调的 AGC（AM/USB/LSB/DSB/CW 有 Attack/Decay，
     * NFM/WFM/RAW 没有）。UI 据此决定是否显示"AGC"分区。
     */
    val agcEditable: Boolean get() = this == AM || this == DSB || this == USB || this == LSB || this == CW

    /** 只有 AM 有"载波 AGC"（音频 AGC 与载波 AGC 的输出特性完全不同）。 */
    val carrierAgcEditable: Boolean get() = this == AM

    /** 只有 CW 有侧音频率。 */
    val cwToneEditable: Boolean get() = this == CW

    /** 只有 NFM 有解调器内部低通（WFM 的那个是 15 kHz 音频低通，另一个控件）。 */
    val nfmLowPassEditable: Boolean get() = this == NFM

    /** AGC 攻击时间默认值：CW 100 ms，其余 50 ms。 */
    val defaultAgcAttackMs: Float get() = if (this == CW) 100f else 50f

    companion object {
        fun fromNative(id: Int): DemodMode = entries.firstOrNull { it.nativeId == id } ?: NFM
        fun fromId(id: String): DemodMode = entries.firstOrNull { it.id == id } ?: NFM
    }
}

/** VFO 标记的参考点：SSB 用边带边沿，其余用中心。 */
enum class VfoRef { CENTER, LOWER, UPPER }

/**
 * 调谐模式：VFO 跟随视图移动，或固定居中。
 *
 * [NORMAL]：VFO 在硬件带宽内移动，必要时平移视图；VFO 仍放不下才搬中心频率。
 * [CENTER]：VFO 永远在屏幕正中，调谐等于搬硬件中心（"旋钮就是频率"的手感）。
 */
enum class TuningMode { NORMAL, CENTER }

/**
 * 去加重档位。数值必须与 `radio_engine.h` 的 DeempModeId 一致。
 *
 * 中国/欧洲的调频广播用 50 µs；美洲用 75 µs；22 µs 是部分亚洲电台的旧标准。
 * 选错只会让高音偏亮或偏闷，不会听不出声——但和发射端的预加重配错就是"声音发尖/发闷"。
 */
enum class DeempMode(val id: Int, val labelKey: String, val hintKey: String) {
    NONE(0, "关闭", "不做去加重（高音会明显发尖）"),
    US22(1, "22 µs", "22 µs 预加重"),
    US50(2, "50 µs", "50 µs（欧洲/中国 FM 标准）"),
    US75(3, "75 µs", "75 µs（美洲 FM 标准）");

    // 只有「关闭」需要 off 变体（避免和其它「关闭」译法冲突）；其余档位直接取原文
    val label: String get() = if (this == NONE) trn(labelKey, "off") else tr(labelKey)
    val hint: String get() = tr(hintKey)

    companion object {
        fun fromId(id: Int): DeempMode = entries.firstOrNull { it.id == id } ?: US50
    }
}

/**
 * RDS 解出来的内容（只读，由控制器轮询 native 侧刷新）。
 *
 * 每个字段都有自己的有效位：PS 与 RadioText 是分组的，收到完整一轮之前不该显示半截。
 */
data class RdsInfo(
    val ps: String = "",
    val radioText: String = "",
    val pi: String = "",
    val pty: String = "",
    val psValid: Boolean = false,
    val rtValid: Boolean = false,
    val piValid: Boolean = false,
    val ptyValid: Boolean = false
) {
    /** 有没有任何一项可显示。 */
    val any: Boolean get() = psValid || rtValid || piValid || ptyValid
}

/**
 * 信号源种类。
 *
 * 四种硬件的差别是**真实的**，不做归一化：能不能发射、采样率范围、模拟带宽档位、
 * 有几个增益旋钮，全都按硬件原样列在这里。界面据此决定显示哪些控件，
 * 而不是给一个"看起来都能用"的统一面板。
 *
 * [id] 必须与 native 侧 `Source::id()` 一致（`selectSource` 靠它对表）。
 */
enum class SourceKind(
    val id: String,
    val displayName: String,
    /** 能不能发射。RSP1 / RTL-SDR 只有接收链路，恒为 false。 */
    val canTransmit: Boolean,
    /** 该硬件可用的采样率档位（Hz）。 */
    val sampleRates: List<Int>,
    /** 模拟基带带宽档位（Hz），`0` = Auto；空表 = 该硬件没有这个旋钮。 */
    val basebandBws: List<Int>,
    /** 有没有天线端口供电（Bias Tee）。RSP1 复刻版没有。 */
    val hasBiasTee: Boolean,
    /** 连接时的默认采样率。 */
    val defaultSampleRate: Int,
    /** 发射时接收能否继续（全双工）。仅 PlutoSDR（AD9363 1T1R）为 true。 */
    val fullDuplexTx: Boolean = false,
    /**
     * 进入 ADS-B 模式时使用的采样率（Hz）。
     *
     * ADS-B 是 1 Mbit/s 的 PPM，解调器以 2 MSPS 为基准网格。HackRF/RSP1/RTL-SDR
     * 直接切到 2 MSPS；PlutoSDR 的 AD9361 时钟链无法生成精确 2.0 MS/s（最小合法档
     * 2.56 MS/s），因此用 2.56 MS/s，由 native 解调器按符号中心插值解调。
     */
    val adsbSampleRate: Int = 2_000_000
) {
    /** HackRF：2–20 MS/s，7 个常用档。 */
    HACKRF(
        id = "hackrf_source",
        displayName = "HackRF",
        canTransmit = true,
        sampleRates = listOf(2_000_000, 4_000_000, 5_000_000, 8_000_000, 10_000_000, 16_000_000, 20_000_000),
        basebandBws = listOf(
            0,
            1_750_000, 2_500_000, 3_500_000, 5_000_000, 5_500_000, 6_000_000, 7_000_000,
            8_000_000, 9_000_000, 10_000_000, 12_000_000, 14_000_000, 15_000_000,
            20_000_000, 24_000_000, 28_000_000
        ),
        hasBiasTee = true,
        defaultSampleRate = 2_000_000
    ),

    /**
     * RSP1 系列（MSi2500 + MSi001），含国内复刻版。
     *
     * 采样率不是任意值：MSi2500 的 ADC 在 1.3–15 MS/s 内可配，但 RSP1 的
     * 官方规格上限是 **10 MS/s**，再往上 MSi001 的中频链路跟不上（复刻版更甚）。
     * 8 bit 的 504 格式本身允许到 12.096 MS/s，这里只取到 10。
     *
     * 带宽是 MSi001 的 8 档带通（最大 8 MHz），与采样率**不是**一回事：
     * 10 MS/s + 8 MHz 带宽时，两侧各约 1 MHz 是滤波器的滚降区，不是真实信号。
     */
    RSP1(
        id = "rsp1_source",
        displayName = "RSP1",
        canTransmit = false,
        sampleRates = listOf(
            1_536_000, 2_000_000, 2_400_000, 3_200_000, 4_000_000, 6_000_000, 8_000_000, 10_000_000
        ),
        basebandBws = listOf(200_000, 300_000, 600_000, 1_536_000, 5_000_000, 6_000_000, 7_000_000, 8_000_000),
        hasBiasTee = false,
        defaultSampleRate = 2_000_000
    ),

    /**
     * RTL-SDR（RTL2832U + R820T/R828D/E4000）。
     *
     * 0.9–3.2 MS/s：R820T 超过 3.2 会丢样，低于 0.9 驱动会自己抬回来。
     * 没有可编程模拟滤波器——中频带宽由 tuner 与采样率共同决定。
     */
    RTLSDR(
        id = "rtlsdr_source",
        displayName = "RTL-SDR",
        canTransmit = false,
        sampleRates = listOf(1_024_000, 1_200_000, 1_536_000, 2_000_000, 2_048_000, 2_400_000, 3_200_000),
        basebandBws = emptyList(),
        hasBiasTee = true,
        defaultSampleRate = 2_400_000
    ),

    /**
     * PlutoSDR（ADALM-PLUTO：AD9363 + Zynq），经 USB IIO-over-USB（iiod 协议）直连。
     *
     * 芯片本身可到 61.44 MS/s，但采样率受 AD9361 时钟链（BBPLL + 抽取器）约束，
     * 只能精确生成 61.44 MHz 的整数分频值；2.0/2.4/3.2 MS/s 这类任意值会被驱动
     * 以 -EINVAL 拒绝。且 ADC 时钟有 25 MHz 下限：0.96 / 1.28 / 1.92 MS/s 需要
     * 超过 24 倍（61.44/24=2.56）的抽取，同样被驱动拒绝。这里在 USB 2.0 稳定
     * 档位放开全部合法值（2.56 / 3.84 / 5.12 / 7.68 / 10.24 / 15.36 / 20.48 / 30.72 /
     * 61.44 MS/s），不按单台设备的实测吞吐裁上限：USB 2.0 理论上限约 10 MS/s（4 B/帧），
     * 本平板在 7.68 MS/s 实测吞吐仅约 6.05 MS/s 会卡，但换主机可能不同。
     * 模拟带宽写的是 AD9363 的 RX RF 滤波器（200 kHz–56 MHz 连续），这里给常用档位，
     * Auto 跟随采样率。硬件增益 -10–71 dB，可在手动与 slow_attack AGC 间切换。
     * 发射：AD9363 1T1R 全双工（RX/TX 独立 LO，共用采样时钟与 USB 2.0 带宽），
     * 发射功率用衰减 0–89 dB 控制（0 为最大输出）。
     */
    PLUTOSDR(
        id = "plutosdr_source",
        displayName = "PlutoSDR",
        canTransmit = true,
        sampleRates = listOf(
            2_560_000, 3_840_000, 5_120_000, 7_680_000,
            10_240_000, 15_360_000, 20_480_000, 30_720_000, 61_440_000
        ),
        basebandBws = listOf(0, 1_000_000, 2_000_000, 4_000_000, 8_000_000, 16_000_000),
        hasBiasTee = false,
        defaultSampleRate = 2_560_000,
        fullDuplexTx = true,
        adsbSampleRate = 2_560_000
    );

    /**
     * ADS-B 本振相对 1090 MHz 偏移 [offsetHz] 时需要的采样率（Hz）；0 = 该源不支持。
     *
     * 离开中心后信号在基带占据 ±([ADSB_HALF_BAND_HZ] + |offset|)，采样率必须覆盖
     * 这一段，否则偏出去的那半边边带会混叠回带内。取档位表里满足条件的最小档：
     * 居中原样用 [adsbSampleRate]；±500 kHz 时 PlutoSDR 落到 3.84 MS/s、
     * HackRF/RSP1 落到 4 MS/s，RTL-SDR 最高 3.2 MS/s 不满足（返回 0，界面不提供该选项）。
     */
    fun adsbRateForOffset(offsetHz: Int): Int {
        if (offsetHz == 0) return adsbSampleRate
        val absHz = if (offsetHz < 0) -offsetHz else offsetHz
        val need = 2 * (ADSB_HALF_BAND_HZ + absHz)
        return sampleRates.firstOrNull { it >= need } ?: 0
    }

    companion object {
        /** ADS-B 信号单边占用的基带宽度（Hz）：Mode S 的 0.5 µs 脉冲主要能量在 ±1.25 MHz 内。 */
        const val ADSB_HALF_BAND_HZ = 1_250_000

        /**
         * ADS-B 模式本振偏移档（Hz）：本振相对 1090 MHz 挪开 ±500 kHz，
         * 让零中频残余直流离开信号中心（瀑布上信号反向偏移 500 kHz）。
         */
        const val ADSB_LO_OFFSET_HZ = 500_000

        fun fromId(id: String): SourceKind? = entries.firstOrNull { it.id == id }

        /**
         * 按 USB VID 判断。
         *
         * 复刻版 RSP1 与正品共用 1df7:2500（MSi2500 的芯片 ID），所以按厂商整段认领；
         * 0bda 是 Realtek（RTL2832U），1d50 是 HackRF 项目的 VID，
         * 0456 是 Analog Devices（ADALM-PLUTO；其它 ADI 设备没有 "IIO" 接口，打开时报失败）。
         */
        fun fromVendorId(vid: Int): SourceKind? = when (vid) {
            0x1d50 -> HACKRF
            0x1df7 -> RSP1
            0x0bda -> RTLSDR
            0x0456 -> PLUTOSDR
            else -> null
        }
    }
}

/** 枚举里的 USB 设备。连接前让用户看清楚插的是哪一个。 */
data class UsbSourceDevice(
    val kind: SourceKind,
    val vendorId: Int,
    val productId: Int,
    /** 系统给的设备名（`/dev/bus/usb/001/002`），同型号多台时用来区分。 */
    val deviceName: String
) {
    val key: String get() = "$vendorId:$productId@$deviceName"
    val label: String
        get() = "%s (%04x:%04x)".format(kind.displayName, vendorId, productId)
}

enum class ConnectionState { Disconnected, Scanning, Connecting, Connected, Error }

enum class ConnectionError {
    UsbPermissionDenied,
    NoDevice,
    DeviceBusy,
    AudioFailure,
    /** 设备打开了但起流拿不到数据（驱动层没样本，与"被别的程序占用"是两回事）。 */
    SourceStartFailed,
    /**
     * `libsdrhost.so` 没加载成功——通常是打包时漏了 `-PwithNative`，
     * APK 里根本没有这个库。和"设备打不开"是两回事，混在一起只会误导。
     */
    NativeMissing,
    Unknown
}

/**
 * 信号源参数。
 *
 * 字段按硬件分组：HackRF 的 LNA/VGA/AMP 只在 [SourceKind.HACKRF] 下有意义，
 * RSP1 的三段增益只在 [SourceKind.RSP1] 下有意义，RTL-SDR 只有 tuner 增益，
 * PlutoSDR 是单级硬件增益 + AGC 模式（[plutoGainDb] / [plutoGainAuto]）。
 * 共用的是采样率、抽取、IQ 校正、调谐偏移——这些是引擎侧的，与硬件无关。
 *
 * 没有"总增益"：合成参数会让两个入口互相覆盖，所以分开暴露。
 */
data class SourceConfig(
    val kind: SourceKind = SourceKind.HACKRF,
    val sampleRateHz: Int = 2_000_000,
    /** LNA：0–40 dB，步进 8 dB。HackRF 专用。 */
    val lnaGainDb: Int = 24,
    /** VGA：0–62 dB，步进 2 dB。HackRF 专用。 */
    val vgaGainDb: Int = 20,
    /** RF 放大器 +14 dB。HackRF 专用。 */
    val ampEnabled: Boolean = false,
    val biasTee: Boolean = false,
    /**
     * 模拟基带滤波器带宽（Hz）。**0 = Auto**（仅 HackRF 有 Auto 档）。
     *
     * HackRF：决定进 ADC 之前那段模拟滤波（MAX2837），17 档；
     * RSP1：MSi001 的 8 档带通，设宽了邻道强信号会糊进来，设窄了目标信号高频被砍；
     * RTL-SDR：没有这个旋钮，恒为 0。
     */
    val basebandBwHz: Int = 0,
    /** RSP1 基带增益 0–59 dB（连续档，ADC 之前那一段）。 */
    val rsp1BasebandGainDb: Int = 43,
    /** RSP1 LNA 衰减 24 dB（射频端，影响噪声系数）。 */
    val rsp1LnaReduced: Boolean = false,
    /** RSP1 混频器衰减 19 dB。 */
    val rsp1MixerReduced: Boolean = false,
    /** RTL-SDR tuner 增益（0.1 dB 为单位）；驱动会吸附到最近档并回报实际值。 */
    val rtlTunerGainTenthDb: Int = 280,
    /** RTL-SDR tuner 自动增益（R820T 内部 AGC），打开时手动值不生效。 */
    val rtlGainAuto: Boolean = true,
    /** PlutoSDR RX 手动增益（AD9363 hardwaregain，-10–71 dB）。 */
    val plutoGainDb: Int = 40,
    /** PlutoSDR 自动增益（slow_attack AGC）；打开时手动值不生效。 */
    val plutoGainAuto: Boolean = true,
    /**
     * 抽取比（1/2/4/8/16/32/64）。
     *
     * 采样率先在 IQ 前端降下来，FFT 与 VFO 都跑在 `采样率/抽取比` 上：
     * CPU 降一个量级，每 bin 的动态范围也跟着改善。看到的就是带宽变窄——
     * 16 MS/s 抽 8 倍只剩 ±1 MHz，想听带外的东西得把抽取关掉。
     */
    val decimation: Int = 1,
    /**
     * IQ 校正（直流抑制）。HackRF 的 LO 泄漏在 0 Hz 是一根尖峰，
     * 打开后它会从频谱和音频里一起消失（拐点约 50 Hz，0 Hz 附近的真实信号也会被削）。
     */
    val iqCorrection: Boolean = false,
    /**
     * 调谐偏移（Hz）：
     * **硬件实际调到的频率 = 界面上显示的频率 + 这个值**。
     *
     * 用在变频器 / LNB 上（SpyVerter、Ku 波段 LNB 等）：中频进来后，
     * 你希望界面显示"真实频率"，而不是变频器输出的那个频率。
     * 引擎内部的中心频率仍是显示频率，所以频谱刻度、VFO 偏移都不用特殊处理。
     */
    val tuningOffsetHz: Long = 0L
) {
    /** 当前源能不能发射。 */
    val canTransmit: Boolean get() = kind.canTransmit
}

/**
 * 一个 VFO（一条独立解调通道）。
 *
 * 每个 VFO 有自己的频率、模式、带宽、静噪、音量，
 * native 侧就是一条独立的 RxVFO→demod→resample 链，音频在引擎里混音。
 */
data class VfoState(
    val id: Int,
    val slot: Int,
    val freqHz: Long,
    val mode: DemodMode = DemodMode.NFM,
    val bandwidthHz: Int = DemodMode.NFM.defaultBw,
    /**
     * 噪声抑制（Noise Blanker）。压脉冲噪声（点火、开关电源、电机）。
     * 强度 = 允许的瞬时/平均幅度比，越小压得越狠（1.5–8，默认 3）。
     */
    val noiseBlanker: Boolean = false,
    val noiseBlankerLevel: Float = 3f,
    /** 通道配色索引（0..5）；-1 = 跟随槽位。用来在频谱上区分多个通道。 */
    val colorIndex: Int = -1,
    val volume: Float = 0.7f,
    /**
     * 旧的"音频静噪"门限，**仅为兼容已保存配置保留**，已不再参与任何处理。
     * 静噪统一在 IF 域做（见 [rfSquelchDb] 与 [squelchMode]），字段留着只为不改快照列序。
     */
    val squelchDb: Float = -120f,
    /**
     * 功率静噪门限，口径为 `10*log10(平均幅度)`，范围 -100..0 dB；
     * -100 等于不静音。
     */
    val rfSquelchDb: Float = -100f,
    /** FM IF 噪声抑制（仅 NFM/WFM），默认关。 */
    val ifNrOn: Boolean = false,
    /** IF NR 预设：0=NOAA APT(9) / 1=Voice(15) / 2=Narrow Band(31)，默认 Voice。 */
    val ifNrPreset: Int = 1,
    /**
     * 静噪模式：
     * 0=Off / 1=Power / 2=CTCSS (Mute) / 3=CTCSS (Decode Only)。
     */
    val squelchMode: Int = 0,
    /** CTCSS 音调：-2=Any / -1=None / 0..50 为 51 个标准音调索引（默认 0 = 67.0 Hz）。 */
    val ctcssTone: Int = 0,
    /** 当前检测到的 CTCSS 音调（只读，轮询回来；-1 = 无）。 */
    val ctcssDetected: Int = CtcssTones.NONE,
    /** 当前通道功率（dBFS），只读，用来看着调门限。 */
    val rfLevelDb: Float = -140f,
    /** 通道电平：解调之后的音频电平（音量之前），静音/移出窗口时仍有值。 */
    val rawLevelDb: Float = -140f,
    /** 静音：只停扬声器输出，解调与录制照常（与静噪是两回事）。 */
    val muted: Boolean = false,
    /**
     * 通道落在采样带之外（视图被平移走）——**瞬时状态，不持久化**。
     *
     * 与 [muted] 分开的理由：这是"没数据可解"的客观结果，不是用户意图。
     * 混进 muted 会被当成用户意图，下次恢复播放时判断错误。
     */
    val outOfBand: Boolean = false,
    /** 去加重档位（[DeempMode.id]）。非 FM 系模式会忽略它。 */
    val deempMode: Int = DeempMode.US50.id,

    // ---- WFM 专属解码选项 ----
    /** 立体声解码。关掉＝强制单声道，弱信号时噪声更少。 */
    val stereo: Boolean = true,
    /** 解调器内部 15 kHz 音频低通。 */
    val lowPass: Boolean = true,
    /** 300 Hz 高通。**默认关**——打开会削掉 200 Hz 以下，人声会更清楚但音乐发薄。 */
    val highPass: Boolean = false,
    /** RDS 解码（需要电台真的发 RDS）。WFM 默认开，节目名一出来就有内容。 */
    val rds: Boolean = true,
    /** RDS 解出来的电台名/文本，只读。 */
    val rdsInfo: RdsInfo = RdsInfo(),

    // ---- NFM / AM / SSB / CW 的解调器参数 ----
    /** NFM 解调器内部低通，默认开。 */
    val nfmLowPass: Boolean = true,
    /** AGC 攻击时间（毫秒），范围 1–200。仅 [DemodMode.agcEditable] 的模式有意义。 */
    val agcAttackMs: Float = 50f,
    /** AGC 释放时间（毫秒），范围 1–20。 */
    val agcDecayMs: Float = 5f,
    /** AM 载波 AGC。关 = 音频 AGC。 */
    val carrierAgc: Boolean = false,
    /** CW 侧音频率（Hz），范围 250–1250，默认 800。 */
    val cwToneHz: Int = 800,

    val levelDb: Float = -140f,
    /**
     * 本条通道的调谐粒度（Hz）。拖动/点选频谱时按它吸附，
     * 每个 VFO 独立——多通道时通常一路听广播（100k）、一路对讲（12.5k）。
     */
    val stepHz: Long = 1_000L,
    /**
     * 扬声器输出延迟（毫秒）。只延迟播放，不影响录音——想录原速、听延迟后的，
     * 就靠这个。0 = 关闭（直通），>0 时范围 10~20000。
     */
    val delayMs: Int = 0,
    /** 本通道是否正在录音频（只读，由控制器按录制器表刷新，给 VFO 条画红点）。 */
    val recording: Boolean = false
) {
    /**
     * 调谐参考点（界面上的竖线与标签位置）。
     *
     * **这是用户调谐的那个频率**，对 SSB 来说就是载波/边带边沿，不是通带中心；
     * 界面上的竖线与标签画在参考边上（REF_LOWER 画左边、REF_UPPER 画右边）。
     */
    val markerHz: Long get() = freqHz

    /** 通带下沿。SSB 的通带整个在参考点一侧。 */
    val passbandLowHz: Long
        get() = when (mode.ref) {
            VfoRef.CENTER -> freqHz - bandwidthHz / 2
            VfoRef.LOWER -> freqHz
            VfoRef.UPPER -> freqHz - bandwidthHz
        }

    /** 通带上沿。 */
    val passbandHighHz: Long
        get() = when (mode.ref) {
            VfoRef.CENTER -> freqHz + bandwidthHz / 2
            VfoRef.LOWER -> freqHz + bandwidthHz
            VfoRef.UPPER -> freqHz
        }
}

/** VFO 配色。多通道时靠颜色区分。 */
val VFO_COLORS: List<Color> = listOf(
    Color(0xFFFF9E3D),
    Color(0xFF58C8E8),
    Color(0xFF9CE86F),
    Color(0xFFE86FD8),
    Color(0xFFF7C948),
    Color(0xFF7F9CFF)
)

fun vfoColor(slot: Int): Color = VFO_COLORS[slot % VFO_COLORS.size]

/** 通道配色：用户在界面里选过的索引优先，-1 时跟随槽位。 */
fun vfoColorOf(slot: Int, colorIndex: Int): Color =
    if (colorIndex in VFO_COLORS.indices) VFO_COLORS[colorIndex] else vfoColor(slot)

/**
 * 显示窗口。
 *
 * [centerHz]/[spanHz] 是**屏幕上看得到的范围**，可以比硬件带宽窄（缩放）也可以平移。
 * 硬件中心频率在 [SdrUiState.hwCenterHz]，两者分离是缩放能成立的前提。
 */
data class ViewState(
    val centerHz: Long = 100_000_000L,
    val spanHz: Long = 2_000_000L
) {
    val startHz: Long get() = centerHz - spanHz / 2
    val endHz: Long get() = centerHz + spanHz / 2
}

/**
 * 通道音频录制的状态。
 *
 * [format] 与 [sampleRate] 同时也是"下次录制用什么"的选择值，未录制时也有效。
 */
data class ChannelRecording(
    val active: Boolean = false,
    val vfoId: Int = -1,
    val fileName: String = "",
    val path: String = "",
    val format: String = "WAV",
    val sampleRate: Int = 48000,
    val elapsedMs: Long = 0L,
    /** 停止时没能复制到所选文件夹（目录被删/无权限/空间不足），文件仍在私有目录。 */
    val copyFailed: Boolean = false,
    /**
     * 单声道录制（只写左声道，WAV 头标 1 声道）。语音/对讲录音体积直接减半。
     * OGG(Opus) 固定立体声，选它时该项不可用。
     */
    val mono: Boolean = false,
    /**
     * 忽略静音：整块采样全为零时不写入。
     *
     * 阈值 10e-6（float 满幅），换算到 int16 只可能是"数字静音"——
     * 也就是静噪关断、静音、或解调输出全零的那些块。这也是它真正的用途：
     * 守候一个中继台 8 小时，静默时不要写几个 GB 的空白进去。
     */
    val skipSilence: Boolean = false,
    /**
     * 设备被拔掉时自动收尾保存完成（与 [active] 互斥）。
     *
     * 为 true 时卡片显示绿色「已自动保存 mm:ss」，[elapsedMs] 定格在拔线那一刻。
     * 一直留到下次开始录制或重新连上设备——拔线那一刻用户多半在看波形、抽屉可能
     * 还收着，闪几秒就等于没提示。
     */
    val autoSaved: Boolean = false
)

data class RecordingState(
    val active: Boolean = false,
    val elapsedMs: Long = 0L,
    val fileName: String = "",
    val frames: Long = 0L,
    val path: String = "",
    /** 正在把成品复制到用户选的目录（IQ 体积大，这一步可能持续几秒到几十秒）。 */
    val saving: Boolean = false,
    /** IQ 复制到所选目录失败，文件留在 app 私有目录。 */
    val copyFailed: Boolean = false,
    /**
     * 设备被拔掉时自动收尾保存完成。
     *
     * 与 [active] 互斥：为 true 时界面显示绿色"已自动保存"徽标，[elapsedMs] 定格在
     * 拔线那一刻的时长。一直留到下次开始录制或重新连上设备（见 `SdrController.connect`），
     * 不闪几秒就消失。
     */
    val autoSaved: Boolean = false
)

/** 录制时长文案（mm:ss / h:mm:ss）。徽标与录制卡片共用同一份格式。 */
fun recordingElapsed(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

/**
 * 一个书签。
 *
 * [name] 的语义是**用户可编辑的短标题**（≤20 字，可空），不再是自动生成的频率串：
 * 自动频率串在列表里与"没有标题"是同一件事，却被当成数据存了下来，
 * 结果用户想改名时得先删掉一段自己从没输入过的文字。
 * 空标题时界面用频率当标题显示。
 */
data class Bookmark(
    val id: Long,
    val frequencyHz: Long,
    val name: String = "",
    val mode: DemodMode,
    /**
     * 保存时的通道带宽（Hz）。0 = 没记录。
     *
     * 应用书签时连带宽一起恢复：只恢复频率和模式的话，
     * 一个 12.5 kHz 的窄带频点用 150 kHz 的 WFM 带宽打开，听到的是一片噪声。
     */
    val bandwidthHz: Int = 0,
    /** 备注，可空。 */
    val note: String = "",
    /** 所属文件夹 id；null = 未分类。文件夹删掉后成员回到 null，书签本身不删。 */
    val folderId: String? = null
)

/** 书签文件夹。只有名字，不嵌套——SDR 场景里两级就够，嵌套会让"记住频率"这件事变重。 */
data class BookmarkFolder(
    val id: String,
    val name: String
)

/** 频谱与瀑布的显示参数。 */
data class DisplayConfig(
    /**
     * FFT 点数。决定缩放上限与横向分辨率。
     *
     * 默认 65536；4096 在 2 MS/s 下是 488 Hz/bin，窄带载波只有一两个像素宽，
     * 看起来会明显更“粗”。
     */
    val fftSize: Int = 65536,
    /** 瀑布刷新率（行/秒）。决定瀑布的时间跨度，不是性能选项。 */
    val fftRateHz: Int = 20,
    /**
     * FFT 窗（[FftWindow.id]），默认 Nuttall。
     *
     * 窗决定旁瓣：矩形窗分辨率最高但旁瓣 -13 dB，强台旁边的弱信号会被糊掉；
     * Nuttall 旁瓣 -93 dB，主瓣宽一倍。听不出差别时不用动它。
     */
    val fftWindow: Int = FftWindow.NUTTALL.id,
    /**
     * FFT Hold：每个 bin 记住历史最大值，缓慢回落。
     *
     * 与"峰保持"不是一回事：peak 线是整条曲线的包络，
     * 而 Hold 是**逐 bin** 保持，用来观察间歇出现的信号（跳频、雷达、包）。
     */
    val fftHold: Boolean = false,
    /** Hold 回落速度（1–1000，默认 60）。每帧衰减 speed/(rate*10) dB。 */
    val fftHoldSpeed: Int = 60,
    /** FFT 平滑（一阶 dB 域）。默认关；打开后噪声底更实，但弱信号会滞后。 */
    val fftSmoothing: Boolean = false,
    /** 平滑速度（1–1000，默认 100）。alpha = min(speed/(rate*10), 1)。 */
    val fftSmoothingSpeed: Int = 100,
    /**
     * 自动量程：按整个采样带宽取，底边贴最弱信号、顶边取最强信号 +10 dB。
     * 视图缩放/平移不改变它；关掉时用下面手动设置的 Max/Min。
     */
    val autoRange: Boolean = true,
    /**
     * 量程跨度的默认值（dB）。
     *
     * 自动量程现在按内容取跨度（底边贴最弱信号、顶边取最强信号 +10 dB），
     * 这个值只在打开自动量程的瞬间当初始跨度用；手动量程用下面的 Max/Min。
     */
    val rangeDb: Float = 80f,
    /** 自动量程算出来的噪声底，UI 只读。 */
    val floorDb: Float = -100f,
    val ceilDb: Float = -20f,
    /** 手动量程上限（dBFS），默认 0。 */
    val maxDb: Float = 0f,
    /** 手动量程下限（dBFS），默认 -120，须 ≤ max-10。 */
    val minDb: Float = -120f,
    /**
     * 频谱上的书签叠加：0=关 1=顶部 2=底部。
     *
     * 点竖线会跳转到该书签（频率 + 模式 + 带宽一起还原）。
     */
    val bookmarkMode: Int = 1,
    /**
     * 频率刻度的单位：0=自动 1=Hz 2=kHz 3=MHz。
     *
     * 自动时按跨度选（跨度大就 MHz、小就 kHz）；
     * 强制单位用于只看 kHz 的场景。
     */
    val freqUnit: Int = 0,
    /**
     * 瀑布左侧的时间刻度（"多久之前"）。
     *
     * 看间歇信号时，"这条亮线是 5 秒前还是 50 秒前"直接决定要不要继续等。
     */
    val waterfallTimeAxis: Boolean = true
) {
    /** 实际用于绘制的下限：自动量程跟噪声底，否则用用户拖的 Min。 */
    val effFloorDb: Float get() = if (autoRange) floorDb else minDb
    /** 实际用于绘制的上限。 */
    val effCeilDb: Float get() = if (autoRange) ceilDb else maxDb
}

/** FFT 窗档位。id 必须与 native `setFftWindow` 的取值一致。 */
enum class FftWindow(val id: Int, val labelKey: String) {
    RECT(0, "矩形"),
    BLACKMAN(1, "Blackman"),
    NUTTALL(2, "Nuttall");

    val label: String get() = tr(labelKey)

    companion object {
        fun fromId(id: Int): FftWindow = entries.firstOrNull { it.id == id } ?: NUTTALL
    }
}

/**
 * 扫描器参数。
 *
 * | 字段 | 说明 |
 * |---|---|
 * | `startHz`/`endHz` | 扫描区间，**必须在可见跨度内**（只能用当前 FFT 数据判断电平） |
 * | `stepHz` | 相邻测点的间隔 |
 * | `passbandPercent` | 测电平时取多宽：`通道带宽 × 该百分比` |
 * | `tuningMs` | 改频后等多久再测（等 PLL 稳定、等新数据） |
 * | `lingerMs` | 信号掉到门限以下后还停留多久 |
 * | `levelDb` | **绝对电平**门限（dBFS），不是信噪比，范围 -150..0 |
 *
 * 状态机：命中后一直停在该频率，电平跌破门限超过 Linger 才继续扫。
 */
data class ScannerConfig(
    /** 0 表示还没设置过，启动时按当前视图左边界初始化。 */
    val startHz: Long = 0L,
    val endHz: Long = 0L,
    val stepHz: Long = 25_000L,
    val passbandPercent: Int = 50,
    val tuningMs: Int = 200,
    val lingerMs: Int = 2_000,
    val levelDb: Float = -30f
)

/** 扫描器运行状态。只读，由控制器每 100 ms 更新一次。 */
data class ScannerStatus(
    val running: Boolean = false,
    /** true = 已命中并在停留；false = 仍在扫。 */
    val receiving: Boolean = false,
    val currentHz: Long = 0L,
    /** 本次扫描累计命中次数，用来判断"到底扫到过东西没有"。 */
    val hits: Int = 0,
    /** 正在等调谐稳定。 */
    val tuning: Boolean = false
)

/**
 * 调谐偏移的常用档位。
 *
 * 0 = 关闭；±120 MHz 是 SpyVerter 一类 HF 变频器的本振；±9.75 GHz 是 Ku 波段 LNB 的标准本振。
 * 给几个固定档更省事，真要自定义再输入。
 */
val TUNING_OFFSETS: List<Long> = listOf(0L, -120_000_000L, 120_000_000L, -9_750_000_000L, 9_750_000_000L)

/** 扫描步进档位。 */
val SCAN_STEPS: List<Long> = listOf(5_000L, 6_250L, 12_500L, 25_000L, 50_000L, 100_000L)

/**
 * 一帧频谱数据。
 *
 * 曲线、峰值、量程**必须打包成一个对象**：它们在绘制时要用同一组量程，
 * 分成三个 State 会出现"曲线已换、量程还是上一帧"的撕裂。
 * 这也是唯一在 20Hz 更新的状态，界面靠它在**绘制阶段**读取来避免整棵树重组。
 *
 * [hold] 是 FFT Hold 那条独立曲线（单独画一条，不替换主曲线）；
 * 关闭 Hold 时为 null。
 */
class SpectrumFrame(
    val bins: FloatArray,
    val peak: FloatArray,
    val floorDb: Float,
    val ceilDb: Float,
    val hold: FloatArray? = null
)

/**
 * 通道快照：只留"下次启动要还原"的参数，不含实时电平与录制状态。
 *
 * 之所以不直接存 [VfoState]：那边有一堆只读的运行期字段（电平、录制标志），
 * 序列化它们没意义，还会让恢复逻辑误以为能还原"正在录音"。
 */
data class SavedVfo(
    val freqHz: Long,
    val modeId: String,
    val bandwidthHz: Int,
    val volume: Float,
    val squelchDb: Float,
    val rfSquelchDb: Float,
    val muted: Boolean,
    /** 旧快照第 8 列存的布尔去加重，只在没有第 12 列（deempMode）时用来兜底。 */
    val deemp: Boolean,
    val stepHz: Long,
    /** 扬声器输出延迟（毫秒）；0 = 关闭。旧快照没这一列，缺省关闭。 */
    val delayMs: Int = 0,
    /** 去加重档位；旧快照缺省按 50 µs。 */
    val deempMode: Int = DeempMode.US50.id,
    /** WFM 立体声；旧快照缺省开。 */
    val stereo: Boolean = true,
    /** WFM 内部低通；旧快照缺省开。 */
    val lowPass: Boolean = true,
    /** 300 Hz 高通；旧快照缺省关。 */
    val highPass: Boolean = false,
    /** RDS 解码；旧快照缺省开（老版本没有这个功能，按新默认走）。 */
    val rds: Boolean = true,
    /** NFM 解调器内部低通；缺省开。 */
    val nfmLowPass: Boolean = true,
    /** AGC 攻击/释放（毫秒）；缺省 50/5。 */
    val agcAttackMs: Float = 50f,
    val agcDecayMs: Float = 5f,
    /** AM 载波 AGC；缺省关（使用音频 AGC）。 */
    val carrierAgc: Boolean = false,
    /** CW 侧音；缺省 800 Hz。 */
    val cwToneHz: Int = 800,
    /** 噪声抑制；旧快照缺省关。 */
    val noiseBlanker: Boolean = false,
    val noiseBlankerLevel: Float = 3f,
    /** 通道配色索引；-1 = 跟随槽位。 */
    val colorIndex: Int = -1,
    /** FM IF 噪声抑制开关（仅 NFM/WFM）；旧快照缺省关。 */
    val ifNrOn: Boolean = false,
    /** IF NR 预设 0/1/2 = NOAA APT / Voice / Narrow Band；旧快照缺省 Voice。 */
    val ifNrPreset: Int = 1,
    /** 静噪模式（0/1/2/3）；旧快照缺省 Off。 */
    val squelchMode: Int = 0,
    /** CTCSS 音调索引；旧快照缺省 67.0 Hz。 */
    val ctcssTone: Int = 0
) {
    companion object {
        /**
         * 从运行期状态取快照。
         *
         * 单独一个函数而不是就地拼字符串：序列化字段与这里必须一一对应，
         * 写两遍必然漏字段（历史上前 15 列就因为两处各写一遍而分了叉）。
         */
        fun from(v: VfoState): SavedVfo = SavedVfo(
            freqHz = v.freqHz,
            modeId = v.mode.id,
            bandwidthHz = v.bandwidthHz,
            volume = v.volume,
            squelchDb = v.squelchDb,
            rfSquelchDb = v.rfSquelchDb,
            muted = v.muted,
            deemp = v.deempMode != 0,
            stepHz = v.stepHz,
            delayMs = v.delayMs,
            deempMode = v.deempMode,
            stereo = v.stereo,
            lowPass = v.lowPass,
            highPass = v.highPass,
            rds = v.rds,
            nfmLowPass = v.nfmLowPass,
            agcAttackMs = v.agcAttackMs,
            agcDecayMs = v.agcDecayMs,
            carrierAgc = v.carrierAgc,
            cwToneHz = v.cwToneHz,
            noiseBlanker = v.noiseBlanker,
            noiseBlankerLevel = v.noiseBlankerLevel,
            colorIndex = v.colorIndex,
            ifNrOn = v.ifNrOn,
            ifNrPreset = v.ifNrPreset,
            squelchMode = v.squelchMode,
            ctcssTone = v.ctcssTone
        )
    }
}

/**
 * IQ 录制 / 发射状态。
 *
 * 录的是**整个源带宽**的原始 IQ（1:1，无重采样），因此录下来能原样发回去。
 * 代价是体积：2 MS/s 约 8 MB/s、16 MS/s 约 64 MB/s，录制时长要自己掂量。
 */
/**
 * 一条可发射的录音。
 *
 * `freqHz` 从文件名解析（`iq_<kHz>k_<kHz>k_<日期>_<时间>.wav`）——
 * 用户重命名后可能就没有这段前缀了，那时为 null，界面上只是不显示频率。
 * `timeMs` 用文件修改时间，重命名不影响。
 */
data class TxFile(
    val name: String,
    val bytes: Long,
    val freqHz: Long? = null,
    val timeMs: Long = 0L
) {
    val mb: Double get() = bytes / 1048576.0
}

data class TxState(
    val files: List<TxFile> = emptyList(),
    val selected: String? = null,
    /**
     * 选中文件的绝对路径。
     *
     * 私有目录里的文件为 null（按 [name] 在录制目录里找就行）；
     * 外部目录（`content://`）里的文件**必须**有值——native 只吃真实路径，
     * 所以发之前先复制到缓存，再把这里的值换成缓存副本的绝对路径。
     */
    val selectedPath: String? = null,
    /** 选中的文件是否在外部目录（`content://`）——按钮文案据此区分"发射"与"复制并发"。 */
    val selectedExternal: Boolean = false,
    /** 选中文件的字节数（判断要不要长按式二次确认）。 */
    val selectedBytes: Long = 0L,
    /** 选中文件对应的录制频率；null = 查不到（缺 sidecar 且文件名被改过）。 */
    val selectedFreqHz: Long? = null,
    /** 准备进度 0..1；null = 没有在准备。 */
    val prepProgress: Float? = null,
    /** 准备进度文案（`准备中 34%` / `正在保存…`）。 */
    val prepLabel: String? = null,
    val playing: Boolean = false,
    /** 发射进度 0..1。 */
    val progress: Float = 0f,
    /** 对讲：正在按住说话。 */
    val pttOn: Boolean = false,
    /** 对讲不可用的原因（模式不支持、没接设备等）。 */
    val pttError: String? = null,
    /** 非空时弹出重命名对话框（录制刚结束，这个名字是自动生成的）。 */
    val pendingRename: String? = null,
    /** 文件列表弹窗是否打开。 */
    val listOpen: Boolean = false,
    /** HackRF TX VGA 增益（0–47 dB）。 */
    val vgaGainDb: Int = 20,
    /** HackRF TX RF 功放（+14 dB）。 */
    val amp: Boolean = false,
    /**
     * PlutoSDR 发射衰减幅度（0–89 dB）：0 为最大输出，数值越大发射功率越低。
     * 与 [vgaGainDb] 分开存，避免在两种设备之间切换时把增益/衰减语义混用。
     */
    val plutoAttenDb: Int = 10,
    /**
     * 发射音量（0~100）：native 侧的 AGC 把麦克风语音拉到这个电平上，
     * 太小自动放大、太大自动缩小。100% ≈ 满频偏。
     */
    val levelPercent: Int = 85,
    /**
     * 对讲发射频率微调（Hz）。
     *
     * HackRF 的 25MHz 晶振有 ppm 级误差，到 430MHz 就是几 kHz —— 广播 FM 有
     * 200kHz 的余量不在乎，12.5kHz 信道的对讲机就不行了（偏出中频滤波器就是
     * "听得到载波、听不清话"）。这个值用来补掉那点误差。
     */
    val freqTrimHz: Int = 0,
    /**
     * NFM 频偏（Hz）。对讲机的信道宽度决定它能容忍多少频偏：
     * 12.5k 信道配 2.5k、20k 配 4k、25k 配 5k。选小了就是"信号灯亮但听不见"，
     * 选大了就占邻道（接收端反而破音）。
     */
    val nfmDevHz: Int = 2_500,
    /**
     * CTCSS 亚音下标（0 = 关闭，其余对应 native 的 kCtcssHz）。
     *
     * 对讲机开了亚音接收时，只认带对应亚音的载波：没有亚音它一直是静音，
     * 但载波灯照样会亮 —— 这是"灯亮、完全没声音"最常见的原因。
     */
    val ctcssIdx: Int = 0,
    /** 发 1kHz 单音做诊断（忽略麦克风）。 */
    val testTone: Boolean = false,
    val error: String? = null
)

/** 顶层 UI 状态。所有可变字段通过 copy 更新，保证 Compose 能正确触发重组。 */
data class SdrUiState(
    val connection: ConnectionState = ConnectionState.Disconnected,
    /**
     * ADS-B 解调是否在跑。
     *
     * 它不是一条 VFO：ADS-B 占满整个 2 MSPS 带宽，所有音频通道都收不到东西。
     * 界面上要把顶部频率换成 1090 MHz，否则"顶部 433.7 / 频谱 1089–1091M"自相矛盾。
     */
    val adsbMode: Boolean = false,
    /**
     * ADS-B 模式的本振偏移（Hz）：0 = 本振对准 1090 MHz；±[SourceKind.ADSB_LO_OFFSET_HZ]
     * = 本振挪开 500 kHz，让直流偏置不再压在信号中心。只对能提供足够采样率的源生效
     * （见 [SourceKind.adsbRateForOffset]），持久化在 Settings。
     */
    val adsbOffsetHz: Int = 0,
    val connectionError: ConnectionError? = null,
    val source: SourceConfig = SourceConfig(),
    val hwCenterHz: Long = 100_000_000L,
    val view: ViewState = ViewState(),
    val vfos: List<VfoState> = emptyList(),
    val selectedVfoId: Int = -1,
    /**
     * 当前**可编辑**的通道（-1 = 全部锁定）。
     *
     * 与 [selectedVfoId] 分开：选中决定面板显示谁，可编辑决定"谁能被改"。
     * 锁定态下频谱拖动、通带边缘拖拽、面板控件一律不生效——
     * 缩放瀑布时手指蹭到频谱就把频率带走，是最容易发生也最难察觉的误操作。
     * 不持久化：每次启动都是全部锁定。
     */
    val editingVfoId: Int = -1,
    val display: DisplayConfig = DisplayConfig(),
    val recording: RecordingState = RecordingState(),
    val bookmarks: List<Bookmark> = emptyList(),
    /** 书签文件夹。与 [bookmarks] 一起持久化，成员关系靠 [Bookmark.folderId]。 */
    val bookmarkFolders: List<BookmarkFolder> = emptyList(),
    val tx: TxState = TxState(),
    /**
     * 无线电发射总开关（持久化在 Settings.txEnabled）。
     *
     * 关着的时候所有发射入口（PTT、SSTV 电台发送、IQ 文件发射）都不显示，
     * 控制器里也直接拒绝开始发射 —— 界面状态和后台行为必须是同一个开关，
     * 否则会出现"界面上没了、后台还在发"的窗口期。
     */
    val txEnabled: Boolean = false,
    /** 通道音频录制（与上面的 IQ 录制并存，互不影响）。 */
    val channelRec: ChannelRecording = ChannelRecording(),
    /**
     * 正在录音频的通道 id 集合。
     *
     * [channelRec] 只描述最近一次操作，多路同时录时会被后来的覆盖；
     * 界面要按通道画录制状态，必须单独有这份集合。不持久化。
     */
    val channelRecordingIds: Set<Int> = emptySet(),
    /**
     * 独奏的通道 id（-1 = 没有独奏）。
     *
     * 独奏只改输出层：其它通道被临时静音，退出时恢复进入前的静音状态。
     * 不持久化——重启后不该还停在"只有一路出声"的状态里。
     */
    val soloVfoId: Int = -1,
    /** 扫描到的 USB 设备。连接前用它做选择，取代"抓到第一台就开"。 */
    val devices: List<UsbSourceDevice> = emptyList(),
    /** 用户选中的设备 key；null = 还没选（连接时取第一台）。 */
    val selectedDeviceKey: String? = null,
    /** 当前选中 VFO 的音频电平，画电平条用。 */
    val selectedLevelDb: Float = -140f,
    /** 调谐时按频段自动选解调模式（见 [BandPlan]）。 */
    val autoBandPlan: Boolean = true,
    /**
     * 显示单位：false = 公制（m / km/h / m/s / km），true = 英制（ft / kt / ft-min / NM）。
     *
     * 只影响显示，不改任何计算：数据层永远是 ADS-B 原始单位。换算集中在 [Units]。
     */
    val imperialUnits: Boolean = false,
    /** 跟踪模式：每秒主动更新本机位置（见 [LocationTracker]）。 */
    val trackingMode: Boolean = false,
    /**
     * 卫星联动（rigctld 服务）是否在监听。
     *
     * 不持久化：开启等于允许局域网内的跟踪软件改接收频率，每次由用户自己打开。
     */
    val rigServerOn: Boolean = false,
    /** 网页控制服务是否在监听（HTTP + WebSocket 同端口）。持久化，开机自动恢复。 */
    val webServerOn: Boolean = false,
    /** 网页控制实际监听的端口，供界面显示访问地址。 */
    val webPort: Int = 8090,
    /** 网页控制是否启用了登录（用户名与密码都设置了）。 */
    val webAuthOn: Boolean = false,
    /** 自定义前端目录名；空串 = 用内置页面。 */
    val webUiTreeName: String = "",
    /** 调谐模式：跟随视图移动，或固定居中。 */
    val tuningMode: TuningMode = TuningMode.NORMAL,
    /**
     * 录音保存目录（SAF 树 URI，`content://...`）。null = 存 app 私有目录。
     * 通道音频与 IQ 录制共用这一个设置。
     */
    val recordTreeUri: String? = null,
    /** 上面那个目录的显示名，只为了在界面上写清楚存到哪儿。 */
    val recordTreeLabel: String = "",
    /** 扫描器参数（持久化）。 */
    val scanner: ScannerConfig = ScannerConfig(),
    /** 扫描器运行状态（不持久化，每次启动都是空闲）。 */
    val scan: ScannerStatus = ScannerStatus()
) {
    val selectedVfo: VfoState? get() = vfos.firstOrNull { it.id == selectedVfoId } ?: vfos.firstOrNull()
    val sampleRateHz: Int get() = source.sampleRateHz

    /**
     * 抽取之后真正进 DSP 的采样率。
     *
     * 频谱跨度、缩放上下限、VFO 偏移、FFT 的 bin 宽度全按它算；
     * [sampleRateHz] 只用于硬件下发与录制文件名（录制吃的是原始全带宽 IQ）。
     */
    val effectiveSampleRateHz: Int
        get() = (sampleRateHz / source.decimation.coerceAtLeast(1)).coerceAtLeast(1)

    /** 显示窗口中心在硬件带宽内可平移的范围。 */
    val panLimitHz: Long
        get() {
            val halfBand = effectiveSampleRateHz / 2L
            val halfSpan = view.spanHz / 2
            val room = halfBand - halfSpan
            return if (room <= 0) 0L else room
        }
}

/**
 * 带宽档位的显示文案。
 *
 * 整 MHz 用短写法（`8M`）；非整数保留两位再去尾零——`1.75M` 不能被写成 `1.8M`，
 * 这一档是 HackRF 在 2 MS/s 下的 Auto 实际值，写错就等于把硬件行为讲错。
 * 1 MHz 以下用 kHz：RSP1 的 200 kHz 档写成 `0.2M` 会很难读。
 */
fun basebandBwLabel(hz: Int): String {
    if (hz <= 0) return "Auto"
    if (hz < 1_000_000) return "${hz / 1_000}k"
    if (hz % 1_000_000 == 0) return "${hz / 1_000_000}M"
    val s = String.format(java.util.Locale.US, "%.2f", hz / 1_000_000.0)
        .trimEnd('0').trimEnd('.')
    return s + "M"
}

/** 抽取档位。 */
val DECIMATIONS: List<Int> = listOf(1, 2, 4, 8, 16, 32, 64)

/** FFT 点数档位。引擎上限 65536：再往上单帧要 32 万点，手机上 20 fps 撑不住。
 * 16k/32k/64k 只在需要极限缩放时才用，CPU 与内存代价明显更高。
 */
val FFT_SIZES: List<Int> = listOf(1024, 2048, 4096, 8192, 16384, 32768, 65536)

/** 步进档位。1 Hz 用于精确对齐，1 MHz 用于粗调。 */
val STEP_STEPS_HZ: List<Long> = listOf(
    1L, 10L, 100L, 1_000L, 5_000L, 10_000L, 12_500L, 25_000L, 50_000L, 100_000L, 500_000L, 1_000_000L
)

/**
 * 频段表 → 默认解调模式。
 *
 * 存在的理由很实际：用 NFM（12.5kHz）去听 200kHz 宽的调频广播，
 * 听到的只会是噪声，用户会误判成"频率对不上"。按频段自动切模式可以把这类误判消掉。
 *
 * 只收窄带/广播这类"模式几乎确定"的频段；不确定的频段返回 null，不改用户的选择。
 */
object BandPlan {

    /**
     * 数据只有一份：[BandChart.builtin]，显示与自动选模式共用，避免两套表互相打架。
     *
     * 这里只用**内置**表，不看用户导入的自定义表——显示可以随便改，
     * 但改解调方式会让"怎么突然没声音了"变成玄学，不冒这个险。
     */
    fun modeFor(hz: Long): DemodMode? =
        BandChart.builtin.firstOrNull { hz >= it.startHz && hz < it.endHz }?.mode

    fun nameFor(hz: Long): String? =
        BandChart.builtin.firstOrNull { hz >= it.startHz && hz < it.endHz }?.displayName

    /** 内置频段表本身（按频率升序），供"跳到下一频段"这类动作使用。 */
    fun bands(): List<BandEntry> = BandChart.builtin

    /**
     * 该频段推荐的手动调谐步进。
     *
     * 只给"频道间隔确定"的三类：FM 广播 100 kHz（欧美中日常用的整 0.1 MHz），
     * 对讲/海事/业余 12.5 kHz（窄带信道间隔），航空 AM 25 kHz（118–137 MHz 的信道栅格）。
     * SSB/CW 用细步进，10 Hz/100 Hz 级才选得准。
     *
     * 与 [modeFor] 一样只用内置表：自定义频段表只影响显示，不改调谐手感。
     */
    fun stepFor(hz: Long): Long? = modeFor(hz)?.let { stepFor(it) }

    fun stepFor(mode: DemodMode): Long = when (mode) {
        DemodMode.WFM -> 100_000L
        DemodMode.AM -> 25_000L
        DemodMode.NFM -> 12_500L
        DemodMode.DSB -> 10_000L
        DemodMode.USB, DemodMode.LSB -> 1_000L
        DemodMode.CW -> 100L
        DemodMode.RAW -> 1_000L
    }
}

/**
 * CTCSS 音调表。
 *
 * 顺序必须与 native `CtcssSquelch::tones()` 逐项一致，
 * 否则界面上选 88.5 Hz、实际匹配的是别的音调。
 */
object CtcssTones {
    /** 任意有效音调都放行。 */
    const val ANY = -2

    /** 没有检测到音调 / 仅解码模式。 */
    const val NONE = -1

    val HZ = floatArrayOf(
        67.0f, 69.3f, 71.9f, 74.4f, 77.0f, 79.7f, 82.5f, 85.4f, 88.5f, 91.5f,
        94.8f, 97.4f, 100.0f, 103.5f, 107.2f, 110.9f, 114.8f, 118.8f, 123.0f, 127.3f,
        131.8f, 136.5f, 141.3f, 146.2f, 150.0f, 151.4f, 156.7f, 159.8f, 162.2f, 165.5f,
        167.9f, 171.3f, 173.8f, 177.3f, 179.9f, 183.5f, 186.2f, 189.9f, 192.8f, 196.6f,
        199.5f, 203.5f, 206.5f, 210.7f, 218.1f, 225.7f, 229.1f, 233.6f, 241.8f, 250.3f,
        254.1f
    )

    val count: Int get() = HZ.size

    /** 界面标签：整数音调不显示小数，避免 "100.0 Hz" 这种冗余。 */
    fun label(index: Int): String = when (index) {
        ANY -> "Any"
        NONE -> tr("无")
        in HZ.indices -> {
            val hz = HZ[index]
            if (hz == hz.toInt().toFloat()) "${hz.toInt()} Hz" else "%.1f Hz".format(hz)
        }
        else -> tr("无")
    }
}
