package cn.pokebox.droidsdr.ui.map

import androidx.compose.ui.geometry.Offset
import cn.pokebox.droidsdr.core.LatLon
import kotlin.math.abs

/**
 * 经纬度 → 屏幕的仿射投影器。
 *
 * 用完整矩阵而不是两个独立缩放：底图可以旋转，早先"屏幕向右 = 地理向东"的假设
 * 一旦旋转 90° 就会让 dLon 趋近 0，反推的比例变成天文数字，叠加元素全部乱飞。
 * 精度：Web Mercator 在小范围内线性，本页视野最多几百公里，仿射近似误差 < 1 px。
 * 倾斜会让它失效，所以地图容器把倾斜手势关掉了。
 */
internal class LocalProjector(
    private val lat0: Double,
    private val lon0: Double,
    private val x0: Float,
    private val y0: Float,
    /** 矩阵：屏幕 x = x0 + m11·Δlon + m12·Δlat */
    private val m11: Double,
    private val m12: Double,
    /** 矩阵：屏幕 y = y0 + m21·Δlon + m22·Δlat */
    private val m21: Double,
    private val m22: Double
) {
    fun toScreen(lat: Double, lon: Double): Offset {
        val dLon = lon - lon0
        val dLat = lat - lat0
        return Offset(
            (x0 + m11 * dLon + m12 * dLat).toFloat(),
            (y0 + m21 * dLon + m22 * dLat).toFloat()
        )
    }

    /** 屏幕像素 → 经纬度。矩阵退化时返回 null。 */
    fun toGeo(x: Float, y: Float): LatLon? {
        val det = m11 * m22 - m12 * m21
        if (abs(det) < 1e-20) return null
        val dx = (x - x0).toDouble()
        val dy = (y - y0).toDouble()
        val dLon = (m22 * dx - m12 * dy) / det
        val dLat = (-m21 * dx + m11 * dy) / det
        return LatLon(lat0 + dLat, lon0 + dLon)
    }

    /** 每度经度在屏幕上对应多少像素（取向量长度，含旋转）。 */
    fun lonPxPerDeg(): Float = kotlin.math.hypot(m11, m21).toFloat()

    /** 一个经/纬度跨度为 [latSpan]×[lonSpan] 的图形，在屏幕上大致的像素半径。 */
    fun approxRadiusPx(latSpan: Double, lonSpan: Double): Float {
        val ax = m11 * lonSpan
        val ay = m21 * lonSpan
        val bx = m12 * latSpan
        val by = m22 * latSpan
        return ((kotlin.math.hypot(ax, ay) + kotlin.math.hypot(bx, by)) / 2.0).toFloat()
    }
}

internal fun solveAffine(
    a1: Double, b1: Double,
    a2: Double, b2: Double
): DoubleArray? {
    val det = a1 * b2 - a2 * b1
    val len1 = kotlin.math.hypot(a1, b1)
    val len2 = kotlin.math.hypot(a2, b2)
    // 任一采样退化成一个点，或两个方向几乎平行（夹角 < ~6°）时无解
    if (len1 < 1e-12 || len2 < 1e-12) return null
    if (abs(det) / (len1 * len2) < 0.1) return null
    return doubleArrayOf(
        100.0 * b2 / det,
        -100.0 * a2 / det,
        -100.0 * b1 / det,
        100.0 * a1 / det
    )
}
