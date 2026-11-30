package cn.pokebox.droidsdr.ui.map

import cn.pokebox.droidsdr.core.Aircraft
import cn.pokebox.droidsdr.core.LatLon
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 覆盖范围累积器与"方位+距离 → 经纬度"换算。
 *
 * 这两块决定覆盖图画得对不对：方位格错一格，整张图就偏 45°；
 * 反算经纬度用错公式，扇形会朝反方向长出去。
 */
class RadarCoverageTest {

    private fun ac(icao: String, bearing: Float, km: Double) =
        Aircraft(icao = icao, bearingDeg = bearing, distanceKm = km)

    @Test
    fun `同一方位格只保留最远距离`() {
        val c = RadarCoverage()
        // 10° 与 11° 都落在第 5 格（2° 一格）
        c.ingest(listOf(ac("AAA111", 10f, 50.0), ac("BBB222", 11f, 120.0)))
        val bin = (10f / RadarCoverage.BIN_DEG).toInt()
        assertEquals(120f, c.binAt(bin), 1e-3f)
        assertEquals(120f, c.maxKm, 1e-3f)
        // 两条采样：位置不同，各自留一条连线
        assertEquals(2, c.sampleCount)
    }

    @Test
    fun `方位超出 0-360 会归一化`() {
        val c = RadarCoverage()
        c.ingest(listOf(ac("AAA111", 370f, 30.0)))
        assertEquals(30f, c.binAt(5), 1e-3f)     // 370° ≡ 10°，落在第 5 格
        // 整张图只有一个方位格有数据：证明没有溢出到别的格子里
        var nonEmpty = 0
        for (i in 0 until RadarCoverage.BINS) if (c.binAt(i) > 0f) nonEmpty++
        assertEquals(1, nonEmpty)
    }

    @Test
    fun `没有定位就没有距离和方位，不参与统计`() {
        val c = RadarCoverage()
        c.ingest(listOf(Aircraft(icao = "CCC333"), Aircraft(icao = "DDD444", distanceKm = 80.0)))
        assertEquals(0, c.sampleCount)
        assertEquals(0f, c.maxKm, 1e-3f)
    }

    @Test
    fun `重置后清空并可以重新累积`() {
        val c = RadarCoverage()
        c.ingest(listOf(ac("AAA111", 90f, 200.0)))
        assertEquals(200f, c.maxKm, 1e-3f)

        c.reset()
        assertEquals(0f, c.maxKm, 1e-3f)
        assertEquals(0, c.sampleCount)
        assertEquals(0f, c.binAt(45), 1e-3f)

        c.ingest(listOf(ac("BBB222", 90f, 60.0)))
        assertEquals(60f, c.maxKm, 1e-3f)
    }

    @Test
    fun `连线数量有上限，老的先丢`() {
        val c = RadarCoverage()
        // 逐架不同方位、不同距离，制造大量互不相同的采样
        repeat(RadarCoverage.MAX_SPOKES + 50) { i ->
            val b = (i % 360).toFloat()
            val d = 10.0 + (i % 60)
            c.ingest(listOf(ac("T%05d".format(i), b, d)))
        }
        assertEquals(RadarCoverage.MAX_SPOKES, c.sampleCount)
    }

    @Test
    fun `方位与距离可以还原成经纬度`() {
        val me = LatLon(22.6, 113.8)
        for (bearing in floatArrayOf(0f, 45f, 123f, 180f, 270f, 359f)) {
            val p = destination(me.lat, me.lon, bearing, 150f)
            // 大圆距离必须回到 150 km（球面公式的误差远小于 1 km）
            assertEquals("方位 $bearing", 150.0, greatCircleKm(me, p), 1.0)
        }
        // 往正北 100 km：纬度增加约 0.9°，经度基本不变
        val north = destination(me.lat, me.lon, 0f, 100f)
        assertEquals(0.9, north.lat - me.lat, 0.02)
        assertEquals(0.0, north.lon - me.lon, 0.01)
    }
}
