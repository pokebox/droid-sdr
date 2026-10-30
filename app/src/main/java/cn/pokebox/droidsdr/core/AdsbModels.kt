package cn.pokebox.droidsdr.core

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
    val rssiDb: Float = -140f,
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
     * 只在地图上用来画航迹。抽稀规则见 AdsbEngine.appendTrail()：位移小于
     * 阈值不记，否则同一点被反复解出来时会画出毛刺。
     */
    val trail: List<LatLon> = emptyList()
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

    /** 图标大类。机型未知时为 null —— 界面画红点。 */
    val iconClass: AircraftClass? get() = AircraftTypes.classOf(typeCode)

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
