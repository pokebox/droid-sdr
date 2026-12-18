package cn.pokebox.droidsdr.core

import cn.pokebox.droidsdr.core.i18n.tr

/**
 * ADS-B 的数据模型。
 *
 * 分工与 native 侧一致：`adsb_demod.cpp` 只负责把 IQ 变成十六进制报文，
 * 这里负责把报文变成"一架飞机"。分层的好处是这一层可以完整单测 ——
 * 已知报文进去、期望字段出来，不需要手机也不需要电台。
 */

/** 一条已通过 CRC 的原始帧。 */
data class AdsbFrame(
    /** 28 或 14 个十六进制字符（长/短报文）。 */
    val hex: String,
    /** 下行格式（Downlink Format），17/18 是 ADS-B 扩展 squitter。 */
    val df: Int,
    /** 24 位 ICAO 地址，6 位十六进制大写。 */
    val icao: String,
    /** 相对信号强度（dBFS），只用于排序/显示，不是校准过的 dBm。 */
    val rssiDb: Float,
    /** 是否靠单比特纠错才通过的校验（弱信号指标）。 */
    val corrected: Boolean
)

/** 一帧 CPR 编码的位置。经纬度各 17 位，单独一帧解不出绝对位置。 */
data class CprFrame(
    val lat: Int,
    val lon: Int,
    val odd: Boolean,
    /** 这一帧的接收时刻（毫秒，单调时钟）。 */
    val timeMs: Long
)

data class LatLon(val lat: Double, val lon: Double)

/**
 * 航迹上的一个点。
 *
 * 带时间戳是为了做**跳点判定**：判断"这次位移是不是物理上可能"，必须知道
 * 与上一个点隔了多久。只留坐标的话，10 秒后的正常位移和 0.5 秒后的解码错误
 * 长得一模一样。
 *
 * 带高度是为了给航迹按高度上色（地面 / 爬升 / 巡航三段强调色）—— 也是抽稀
 * 必须考虑的一维，否则"水平笔直但一直在爬升"的航段会被当成直线整段压掉。
 */
data class TrailPoint(
    val lat: Double,
    val lon: Double,
    val timeMs: Long,
    /** 该点的气压高度（英尺）。没收到高度报文时沿用上一点，全都没有就是 null。 */
    val altitudeFt: Int? = null
)

/**
 * 一条报文解析出的字段集合。
 *
 * 所有字段都可空：ADS-B 把信息拆在不同类型的报文里（呼号、位置、速度各一种），
 * 单条报文只带其中一部分。缺失即"这条没提到"，不是"值为 0"。
 */
data class AdsbUpdate(
    val icao: String,
    val callsign: String? = null,
    /** 机型类别（TC 1-4 的 emitter category 文字）。 */
    val category: String? = null,
    /** 类别编号（dump1090 编码，见 [EmitterCategory]）。0 = 未申报。 */
    val emitterCat: Int = 0,
    val altitudeFt: Int? = null,
    val onGround: Boolean = false,
    val cpr: CprFrame? = null,
    val groundSpeedKt: Int? = null,
    val trackDeg: Float? = null,
    val verticalRateFpm: Int? = null,
    val squawk: String? = null
)

/** 信号丢失后多久开始淡出（此前保持完全不透明）。 */
const val FADE_START_MS = 10_000L

/** 信号丢失后多久完全消失；与 AdsbEngine 的清理超时保持一致。 */
const val FADE_END_MS = 60_000L

/**
 * 一架飞机的当前状态。
 *
 * 位置单独记 [lastPositionMs]：ADS-B 的位置报文比呼号/速度稀疏，
 * 界面判断"这个点是不是过期的"要看位置自己的时间，不是整架飞机的时间。
 */
data class Aircraft(
    val icao: String,
    val callsign: String? = null,
    val category: String? = null,
    /** 类别编号（dump1090 编码，见 [EmitterCategory]）。0 = 未申报。 */
    val emitterCat: Int = 0,
    /** 机型代码（B738 等），来自离线机型库；库里没有就是 null。 */
    val typeCode: String? = null,
    /** 机型全称（离线库里的英文写法，如 "BOEING 737-800"）。 */
    val typeName: String? = null,
    val lat: Double? = null,
    val lon: Double? = null,
    val altitudeFt: Int? = null,
    val onGround: Boolean = false,
    val groundSpeedKt: Int? = null,
    val trackDeg: Float? = null,
    val verticalRateFpm: Int? = null,
    val squawk: String? = null,
    /**
     * 当前信号强度（dBFS，逐帧指数滑动平均）。
     *
     * 不取最大值是有原因的：ADS-B 每帧取的是前导脉冲的峰值，逐帧会抖动几 dB，
     * 裸值在列表里乱跳；而取历史最大值会把"过顶那一刻"的最强值一直记住，
     * 目标飞远也不下降——看起来就是一个从不变化的数字。
     *
     * 它是**相对满量程**的 dB，不是校准过的 dBm（缺天线增益与馈线损耗），
     * 只能看同一目标的趋势，不能跨设备/跨时刻比较。
     */
    val rssiDb: Float = -140f,
    /** 见过的最强一帧（dBFS）。与 [rssiDb] 一起看，才知道"现在比最强时弱多少"。 */
    val rssiPeakDb: Float = -140f,
    val messages: Int = 0,
    val firstSeenMs: Long = 0L,
    val lastSeenMs: Long = 0L,
    val lastPositionMs: Long = 0L,
    /** 与接收机的距离（km）。没有接收机位置时为 null。 */
    val distanceKm: Double? = null,
    /** 相对正北的方位角（度）。 */
    val bearingDeg: Float? = null,
    /**
     * 历史位置，按时间从旧到新，最多 [AdsbEngine.TRAIL_MAX] 个点。
     *
     * 只在地图上用来画航迹。三个处理规则都在 AdsbEngine.appendTrail()：
     * 位移过小不记（避免同一点反复解出画出毛刺）、位移大得不合理判为解码
     * 跳点丢弃、超容量时把最老的一段抽稀而不是整段扔掉（长航迹才留得住）。
     */
    val trail: List<TrailPoint> = emptyList(),
    /**
     * 连续被判定为"跳点"的次数。
     *
     * 一次跳点是解码错误，丢掉就完事；连着三四次都"跳"，说明不是解码错，
     * 而是先前那半条轨迹本身就错了（比如刚开机时全局解码解出的镜像点）。
     * 到阈值就清空轨迹、从新位置重新起头，否则轨迹会永远停在错误的位置上。
     */
    val trailRejects: Int = 0
) {
    /** 有没有可用于地图/雷达的坐标。 */
    val hasPosition: Boolean get() = lat != null && lon != null

    /** 位置是否还算新鲜（10 秒内更新过）。 */
    fun positionFresh(nowMs: Long): Boolean =
        hasPosition && nowMs - lastPositionMs < 10_000L

    /** 显示用的标题：呼号优先，没有就退化成 ICAO 地址。 */
    val title: String get() = callsign?.takeIf { it.isNotBlank() } ?: icao

    /** 航空公司中文名。呼号前三位是 ICAO 三字代码，表里没有就是 null。 */
    val airline: String? get() = AircraftTypes.airlineOf(callsign)

    /** 航司完整信息（名称 + 二字码 + 品牌色），地图上的航司徽章用它。 */
    val airlineInfo: Airline? get() = AircraftTypes.airlineInfoOf(callsign)

    /**
     * 呼号本身就是注册号（M-SUNY、N500XX、B-72FP）时的注册号，否则 null。
     * 这类目标没有任何航司信息，界面显示"注册号"而不是硬凑一个航空公司。
     */
    val registration: String? get() = AircraftTypes.registrationOf(callsign)

    /** 图标大类。类别与机型都查不到时为 null —— 界面画红点，不猜形状。 */
    val iconClass: AircraftClass?
        get() = EmitterCategory.classOf(emitterCat) ?: AircraftTypes.classOf(typeCode)

    /**
     * 类型说明（"直升机""固定翼飞机""无人机"这类）。
     *
     * 先看 ADS-B 类别 —— 那是飞机自己广播的，比按机型代码猜可靠；
     * 没有类别时退回机型代码的前缀推断；两者都没有就是"未识别"。
     */
    val kindLabel: String
        get() = EmitterCategory.kind(emitterCat)
            ?: AircraftTypes.kindOf(typeCode)
            ?: tr("未识别")

    /**
     * 信号强度的显示文案。
     *
     * 单位写 **dBFS** 而不是 "dB"：这是相对满量程的比值，写成 dB 会被当成绝对功率。
     * 同时给出峰值——只看当前值不知道这台机最强时有多强，只看峰值又看不出正在变远。
     */
    val signalLabel: String
        get() = tr("{cur} dBFS（峰值 {peak}）", "cur" to "%.0f".format(rssiDb), "peak" to "%.0f".format(rssiPeakDb))

    /**
     * 丢失信号后的不透明度：10 s 内保持 1，之后线性降到 60 s 时的 0。
     * 再次收到报文时 lastSeenMs 被刷新，透明度立刻回到 1。
     *
     * **[nowMs] 必须和 [lastSeenMs] 同一个时钟**（都是 `SystemClock.elapsedRealtime()`）。
     * 混用墙钟和单调时钟会让 age 变成几十年，整层目标透明度归零 —— 表现是"地图上
     * 什么都看不见，只看得见选中圈"，极难从界面反推原因。
     */
    fun fadeAlpha(nowMs: Long): Float {
        val age = nowMs - lastSeenMs
        if (age < 0L) return 1f      // 时钟回拨/重启：当作刚收到，而不是判成过期
        if (age <= FADE_START_MS) return 1f
        val t = (age - FADE_START_MS).toFloat() / (FADE_END_MS - FADE_START_MS)
        return (1f - t).coerceIn(0f, 1f)
    }
}

/** native 侧解调统计。 */
data class AdsbStats(
    val candidates: Long = 0,
    val decoded: Long = 0,
    val corrected: Long = 0,
    val badCrc: Long = 0,
    val noiseDb: Float = -100f,
    val peakDb: Float = -100f,
    /**
     * 采样率是否正好 2 MSPS。
     *
     * 解调器按 dump1090 的「1 样本 = 0.5 µs」写死，采样率不对时解不出任何东西 ——
     * 这不是"信号弱"，界面必须明确提示去改，否则用户会一直调天线。
     */
    val rateOk: Boolean = true
)

/** ADS-B 页面的完整状态。 */
data class AdsbState(
    val enabled: Boolean = false,
    val aircraft: List<Aircraft> = emptyList(),
    val selectedIcao: String? = null,
    val stats: AdsbStats = AdsbStats(),
    /** 最近一秒解出的报文数（帧/秒）。 */
    val framesPerSec: Int = 0,
    /**
     * 最近一秒的前导码命中数。
     *
     * 这是**判断"有没有信号"的唯一可靠指标**：它统计的是"2 MSPS 流里出现了多少个
     * 像 Mode S 前导码的东西"，与 CRC 无关。为 0 说明 1090 MHz 上一个脉冲都没有
     * （天线没接对/频率不对）；几百而解出为 0 说明有信号但太弱或干扰太大。
     */
    val candidatesPerSec: Int = 0,
    /** 本次会话累计解出的报文数。 */
    val totalFrames: Long = 0,
    /** 接收机自身位置，用来算距离/方位与雷达图。null = 没授权或还没定位。 */
    val receiverLat: Double? = null,
    val receiverLon: Double? = null,
    /**
     * 定位精度（米，68% 置信半径）。
     *
     * 网络定位常见 50–500 m，GPS 5–20 m。地图上按它画一个半透明圈 ——
     * 否则用户会把"定位本来就在这里抖"当成应用把位置算错了。
     */
    val receiverAccuracyM: Float? = null,
    /** 最后一次错误（native 不可用、USB 没连等）。 */
    val error: String? = null
) {
    val selected: Aircraft? get() = aircraft.firstOrNull { it.icao == selectedIcao }
    val withPosition: Int get() = aircraft.count { it.hasPosition }
    val maxDistanceKm: Double? get() = aircraft.mapNotNull { it.distanceKm }.maxOrNull()
}

/**
 * 至少收到这么多帧才让它上屏。
 *
 * 单帧目标绝大多数是干扰：1090 MHz 上的偶发位错、CRC 碰撞、以及解出来的"伪地址"，
 * 共同点是只出现一次、没有位置、也没有呼号。留 2 帧的门槛几乎不损失真实目标
 * （真实飞机每秒都有好几帧），但能把这类幽灵挡在列表和地图之外。
 */
internal const val MIN_MESSAGES_TO_SHOW = 2

/** 过滤掉帧数不足的干扰目标。帧率、候选数这些统计不受影响，只是不显示。 */
internal fun List<Aircraft>.visibleTargets(): List<Aircraft> =
    filter { it.messages >= MIN_MESSAGES_TO_SHOW }
