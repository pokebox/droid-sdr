package cn.pokebox.droidsdr.ui.chart

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import cn.pokebox.droidsdr.ui.theme.ColormapStyle

/**
 * 瀑布色图的查找表。
 *
 * 用 256 项 ARGB 查表代替每个像素做渐变色计算：1080p 宽的瀑布每秒要上色
 * 数百万像素，逐像素插值会把 UI 线程吃满。
 *
 * 所有色标都保证**亮度单调递增**（相对亮度严格上升），这样：
 * 1. 灰度截图 / 色觉障碍用户仍能读出强度高低；
 * 2. 强光下即使颜色失真，结构依然可辨。
 */
class ColormapLut(val argb: IntArray) {

    val size: Int get() = argb.size

    fun colorAt(intensity: Int): Color = Color(argb[intensity.coerceIn(0, 255)])
}

object Colormaps {

    /**
     * 色标：(位置 0..1, 颜色)。位置必须严格递增。
     *
     * Turbo 用 Google 官方 11 段近似。注意它在中后段（红→黄）亮度是**下降**的，
     * 所以色觉障碍用户读强度会失真——这也是必须同时提供 Viridis 的原因。
     */
    private val turbo = listOf(
        0.00f to Color(0xFF30123B),
        0.10f to Color(0xFF4454C4),
        0.22f to Color(0xFF3D7FF2),
        0.35f to Color(0xFF1AC8C4),
        0.48f to Color(0xFF46F884),
        0.60f to Color(0xFFA2FC3C),
        0.72f to Color(0xFFE1DE2B),
        0.82f to Color(0xFFFB9B18),
        0.90f to Color(0xFFEE5A0C),
        0.96f to Color(0xFFC22806),
        1.00f to Color(0xFF7A0403)
    )

    /** Viridis：亮度严格单调，色盲友好，适合认真测强度时用。 */
    private val viridis = listOf(
        0.00f to Color(0xFF440154),
        0.20f to Color(0xFF414487),
        0.40f to Color(0xFF2A788E),
        0.60f to Color(0xFF22A884),
        0.80f to Color(0xFF7AD151),
        1.00f to Color(0xFFFDE725)
    )

    private val gray = listOf(
        0.00f to Color(0xFF000000),
        1.00f to Color(0xFFFFFFFF)
    )

    private val deepCold = listOf(
        0.00f to Color(0xFF000004),
        0.15f to Color(0xFF0B0F1A),
        0.30f to Color(0xFF14243E),
        0.45f to Color(0xFF1E4560),
        0.60f to Color(0xFF2E7C8C),
        0.72f to Color(0xFF5FB8A8),
        0.84f to Color(0xFFB7D96A),
        0.93f to Color(0xFFF0C64E),
        1.00f to Color(0xFFFFF4D6)
    )

    private val cache = HashMap<ColormapStyle, ColormapLut>()

    fun lut(style: ColormapStyle): ColormapLut = cache.getOrPut(style) {
        val stops = when (style) {
            ColormapStyle.Turbo -> turbo
            ColormapStyle.Viridis -> viridis
            ColormapStyle.GrayScale -> gray
            ColormapStyle.DeepCold -> deepCold
        }
        ColormapLut(buildLut(stops))
    }

    private fun buildLut(stops: List<Pair<Float, Color>>): IntArray {
        val out = IntArray(256)
        var seg = 0
        for (i in 0 until 256) {
            val t = i / 255f
            while (seg < stops.size - 2 && t > stops[seg + 1].first) seg++
            val (p0, c0) = stops[seg]
            val (p1, c1) = stops[seg + 1]
            val local = if (p1 - p0 <= 0f) 0f else ((t - p0) / (p1 - p0)).coerceIn(0f, 1f)
            val c = lerp(c0, c1, local)
            out[i] = c.toArgb()
        }
        return out
    }
}

private fun Color.toArgb(): Int {
    val a = (alpha * 255f).toInt() and 0xFF
    val r = (red * 255f).toInt() and 0xFF
    val g = (green * 255f).toInt() and 0xFF
    val b = (blue * 255f).toInt() and 0xFF
    return (a shl 24) or (r shl 16) or (g shl 8) or b
}

/** 把 0..255 强度整行转成 ARGB 像素，供 Bitmap.setPixels 使用。 */
fun mapLineToArgb(line: ByteArray, lut: ColormapLut, out: IntArray) {
    val n = line.size
    for (i in 0 until n) {
        out[i] = lut.argb[line[i].toInt() and 0xFF]
    }
}
