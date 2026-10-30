package cn.pokebox.droidsdr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GCJ-02 转换的正确性。
 *
 * 这里不去比对某个"官方参考值"——公开的参考点各家抄来抄去，出错时无法判断是谁错。
 * 改成验三条自洽性质，任何一条破了都说明公式或迭代写错了：
 * 1. 往返可逆（正向加偏再反向去偏，回到原值）
 * 2. 偏移量落在合理区间（境内 0.001–0.01 度，即百米量级）
 * 3. 境外不偏移
 */
class ChinaCoordTest {

    @Test
    fun `往返转换回到原点`() {
        val samples = listOf(
            LatLon(39.908692, 116.397477),   // 北京
            LatLon(30.572815, 104.066801),   // 成都
            LatLon(31.230416, 121.473701),   // 上海
            LatLon(22.543099, 114.057868),   // 深圳
            LatLon(45.773224, 126.657716)    // 哈尔滨
        )
        for (p in samples) {
            val gcj = ChinaCoord.wgs84ToGcj02(p.lat, p.lon)
            val back = ChinaCoord.gcj02ToWgs84(gcj.lat, gcj.lon)
            // 1e-6 度约 0.11 m，迭代两次足够
            assertEquals("lat @ $p", p.lat, back.lat, 1e-6)
            assertEquals("lon @ $p", p.lon, back.lon, 1e-6)
        }
    }

    @Test
    fun `境内偏移量在百米量级`() {
        val p = LatLon(30.572815, 104.066801)
        val g = ChinaCoord.wgs84ToGcj02(p.lat, p.lon)
        val dLat = Math.abs(g.lat - p.lat)
        val dLon = Math.abs(g.lon - p.lon)
        // 国内实际偏移约 0.001~0.006 度；超出这个范围说明加偏公式跑飞了
        assertTrue("dLat=$dLat 超出预期", dLat in 0.0005..0.01)
        assertTrue("dLon=$dLon 超出预期", dLon in 0.0005..0.01)
    }

    @Test
    fun `境外坐标原样返回`() {
        val samples = listOf(
            LatLon(48.8566, 2.3522),      // 巴黎
            LatLon(35.6762, 139.6503),    // 东京
            LatLon(-33.8688, 151.2093)    // 悉尼
        )
        for (p in samples) {
            val g = ChinaCoord.wgs84ToGcj02(p.lat, p.lon)
            assertEquals(p.lat, g.lat, 0.0)
            assertEquals(p.lon, g.lon, 0.0)
        }
    }

    @Test
    fun `机场附近的偏移方向不会把点甩到海里`() {
        // 白云机场：转换后仍应在广州市范围内
        val p = LatLon(23.392436, 113.298786)
        val g = ChinaCoord.wgs84ToGcj02(p.lat, p.lon)
        assertTrue(g.lat in 23.0..24.0)
        assertTrue(g.lon in 113.0..114.0)
    }
}
