package cn.pokebox.droidsdr.core

import cn.pokebox.droidsdr.core.i18n.tr

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 单位显示。
 *
 * 只做"显示"这一层的换算：引擎与状态里永远是 ADS-B 原始单位
 * （英尺 / 节 / 英尺每分钟 / 公里），这里按开关换成公制或英制。
 *
 * 为什么不在数据层换算：高度分档配色、距离圈间距、雷达比例尺都直接吃原始值，
 * 一旦在数据层改单位，这些判定会跟着漂（比如 10000 ft 的分档变成 3048 m 之后
 * 阈值对不上）。显示层换算是纯函数，切开关不重算、不丢精度。
 *
 * 英制用航空惯用的一套：ft / kt / ft/min / 海里（NM）。
 */
object Units {

    private const val FT_TO_M = 0.3048
    private const val KT_TO_KMH = 1.852
    private const val FPM_TO_MS = 0.00508
    const val KM_PER_NM = 1.852

    /**
     * 高度的**概览**写法。入参是 ADS-B 原始英尺。公制一律 km。
     *
     * 列表行、地图气泡、雷达图标签用它：一行里还要塞速度和航迹，km 的粗粒度
     * 正好当"几千英尺"的档次看。
     */
    fun altitude(ft: Int?, imperial: Boolean): String = when {
        ft == null -> "—"
        imperial -> "$ft ft"
        else -> kmText(ft * FT_TO_M / 1000.0)
    }

    /**
     * 高度的**详情**写法：公制到米。
     *
     * 详情卡不是概览——"9.1km"看不出巡航高度差几百米，而 ADS-B 的高度本来就是
     * 25 ft（≈7.6 m）一档、报到个位米不损失真实精度（只是舍入到整数）。
     * 英制本来就只有 ft，与 [altitude] 一致。
     *
     * 雷达图例（[altitudeBands]）与列表行仍走 [altitude]，公制保持 km。
     */
    fun altitudeDetail(ft: Int?, imperial: Boolean): String = when {
        ft == null -> "—"
        imperial -> "$ft ft"
        else -> "${(ft * FT_TO_M).roundToInt()} m"
    }

    /**
     * km 文案：一位小数，整数省掉 `.0`。
     *
     * ADS-B 高度本来就是 25 ft（≈7.6 m）一档，报到个位米是假精度；一位小数
     * 即 100 m，够用且短。10 000 ft → `3km`，25 000 ft → `7.6km`。
     */
    private fun kmText(km: Double): String {
        val tenths = (km * 10).roundToInt()
        return if (tenths % 10 == 0) "${tenths / 10}km" else "%.1fkm".format(tenths / 10.0)
    }

    /** 地速。入参是节。 */
    fun speed(kt: Int?, imperial: Boolean): String = when {
        kt == null -> "—"
        imperial -> "$kt kt"
        else -> "${(kt * KT_TO_KMH).roundToInt()} km/h"
    }

    /** 升降率。入参是英尺/分钟。0 显示"平飞"，非 0 带箭头。 */
    fun verticalRate(fpm: Int?, imperial: Boolean): String {
        if (fpm == null) return "—"
        if (fpm == 0) return tr("平飞")
        return "${arrowOf(fpm)} ${absText(fpm, imperial)}"
    }

    /**
     * 升降率的列表写法：箭头 + 数值 + 单位。
     *
     * 与 [verticalRate] 的差别只在 0 值写成 "—"：列表里"平飞"两个字太占地方，
     * 而详情卡需要说清楚状态。**单位必须保留**——同一行里高度写 km、速度写 km/h，
     * 数值裸奔会被读成同一套单位（公制下尤其容易误读成 m/s）。
     */
    fun verticalRateShort(fpm: Int, imperial: Boolean): String =
        if (fpm == 0) "—" else "${arrowOf(fpm)}${absText(fpm, imperial)}"

    private fun arrowOf(fpm: Int) = if (fpm > 0) "↑" else "↓"

    private fun absText(fpm: Int, imperial: Boolean): String {
        val v = abs(fpm)
        return if (imperial) "$v ft/min" else "${"%.1f".format(v * FPM_TO_MS)} m/s"
    }

    /** 距离。入参是公里。 */
    fun distance(km: Double?, imperial: Boolean): String {
        if (km == null) return "—"
        return if (imperial) {
            val nm = km / KM_PER_NM
            if (nm < 10) "${"%.1f".format(nm)} NM" else "${nm.roundToInt()} NM"
        } else {
            if (km < 10) "${"%.1f".format(km)} km" else "${km.roundToInt()} km"
        }
    }

    /** 距离圈标签：整数值不显示小数，避免 "10.0 km"。 */
    fun ringLabel(km: Double, imperial: Boolean): String {
        val v = if (imperial) km / KM_PER_NM else km
        val n = if (abs(v - v.roundToInt()) < 0.05) v.roundToInt().toString() else "%.1f".format(v)
        return "$n ${if (imperial) "NM" else "km"}"
    }

    /**
     * 距离圈间距：先在**显示单位**里取 1/2/5×10ⁿ 的整值，再换回公里。
     *
     * 反过来做（先按公里取整再换算）会出现 "1.1 NM / 2.7 NM / 5.4 NM" 这种刻度。
     */
    fun niceRingStep(km: Double, imperial: Boolean): Double {
        val unit = if (imperial) KM_PER_NM else 1.0
        val v = km / unit
        if (v <= 0) return unit
        var p = 1.0
        while (p * 10 < v) p *= 10
        while (p > v) p /= 10
        val candidates = doubleArrayOf(1 * p, 2 * p, 5 * p, 10 * p)
        val step = candidates.firstOrNull { it >= v } ?: (10 * p)
        return step * unit
    }

    /**
     * 雷达图高度图例的三档：文字标签 + 用来取颜色的代表高度（英尺）。
     *
     * 分档阈值与 [altitudeColor] 一致（10 000 / 25 000 ft），所以直接给代表值，
     * 由界面用 altitudeColor() 取色，避免"图例颜色和地图颜色不一致"。
     */
    fun altitudeBands(imperial: Boolean): List<Pair<String, Int>> = if (imperial) {
        listOf("<10k ft" to 0, "<25k ft" to 15_000, "≥25k ft" to 30_000)
    } else {
        listOf("<3km" to 0, "<7.6km" to 15_000, "≥7.6km" to 30_000)
    }
}
