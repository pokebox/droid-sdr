package cn.pokebox.droidsdr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 单位显示。
 *
 * 每个用例都写真实值：换算系数错一位，界面上不会报错，只会把 450 kt 显示成
 * 450 km/h 这种"看着像对的"数字。ADS-B 的原始单位固定是 ft / kt / ft-min / km，
 * 这里只验证显示层的换算与文案。
 */
class UnitsTest {

    // ---------------------------------------------------------------- 高度

    @Test
    fun `高度概览 公制到公里 英制到英尺`() {
        // 10 000 ft = 3048 m = 3.048 km，概览取一位小数以内所以是 "3km"
        assertEquals("3km", Units.altitude(10_000, imperial = false))
        assertEquals("10.7km", Units.altitude(35_000, imperial = false))
        assertEquals("10000 ft", Units.altitude(10_000, imperial = true))
        assertEquals("—", Units.altitude(null, imperial = true))
    }

    @Test
    fun `高度详情 公制到米`() {
        // 详情不能停在 km：25 ft 一档 ≈ 7.6 m，报到个位米才有意义
        assertEquals("3048 m", Units.altitudeDetail(10_000, imperial = false))
        assertEquals("7620 m", Units.altitudeDetail(25_000, imperial = false))
        assertEquals("25000 ft", Units.altitudeDetail(25_000, imperial = true))
        assertEquals("—", Units.altitudeDetail(null, imperial = false))
    }

    // ---------------------------------------------------------------- 速度

    @Test
    fun `地速 节与公里每小时`() {
        // 450 kt × 1.852 = 833.4 km/h
        assertEquals("833 km/h", Units.speed(450, imperial = false))
        assertEquals("450 kt", Units.speed(450, imperial = true))
        assertEquals("—", Units.speed(null, imperial = false))
    }

    // ---------------------------------------------------------------- 升降率

    @Test
    fun `升降率 单位与箭头`() {
        // 1500 ft/min × 0.00508 = 7.62 m/s
        assertEquals("↑ 1500 ft/min", Units.verticalRate(1500, imperial = true))
        assertEquals("↑ 7.6 m/s", Units.verticalRate(1500, imperial = false))
        assertEquals("↓ 7.6 m/s", Units.verticalRate(-1500, imperial = false))
        assertEquals("平飞", Units.verticalRate(0, imperial = false))
        assertEquals("—", Units.verticalRate(null, imperial = true))
    }

    @Test
    fun `列表里的升降率保留单位`() {
        // 同一行里高度是 km、速度是 km/h，升降率不带单位会被读成同一套
        assertEquals("↑1500 ft/min", Units.verticalRateShort(1500, imperial = true))
        assertEquals("↑7.6 m/s", Units.verticalRateShort(1500, imperial = false))
        assertEquals("—", Units.verticalRateShort(0, imperial = false))
    }

    // ---------------------------------------------------------------- 距离

    @Test
    fun `距离 公里与海里`() {
        // 40 km ÷ 1.852 = 21.6 NM，≥10 之后取整
        assertEquals("22 NM", Units.distance(40.0, imperial = true))
        assertEquals("40 km", Units.distance(40.0, imperial = false))
        // <10 保留一位小数：8.5 km = 4.59 NM
        assertEquals("4.6 NM", Units.distance(8.5, imperial = true))
        assertEquals("8.5 km", Units.distance(8.5, imperial = false))
        assertEquals("—", Units.distance(null, imperial = true))
    }

    @Test
    fun `距离圈标签 整值不显示小数`() {
        assertEquals("50 km", Units.ringLabel(50.0, imperial = false))
        // 50 km ÷ 1.852 = 26.997 → 显示成 27 NM
        assertEquals("27 NM", Units.ringLabel(50.0, imperial = true))
        assertEquals("2.5 km", Units.ringLabel(2.5, imperial = false))
    }

    @Test
    fun `距离圈间距在显示单位里取整`() {
        // 英制下 50 km 对应的间距应当是整 50 NM（92.6 km），而不是 50 km
        val step = Units.niceRingStep(50.0, imperial = true)
        val nm = step / Units.KM_PER_NM
        assertEquals(50.0, nm, 0.001)
        // 公制保持整数公里
        assertEquals(50.0, Units.niceRingStep(50.0, imperial = false), 0.001)
    }

    // ---------------------------------------------------------------- 图例

    @Test
    fun `高度图例与配色阈值一致`() {
        // 颜色分档是 10 000 / 25 000 ft = 3.05 / 7.62 km
        assertEquals(listOf("<10k ft", "<25k ft", "≥25k ft"), Units.altitudeBands(true).map { it.first })
        assertEquals(listOf("<3km", "<7.6km", "≥7.6km"), Units.altitudeBands(false).map { it.first })
        // 代表高度必须落在各自档位里，否则图例颜色会和地图上的点对不上
        val bands = Units.altitudeBands(true)
        assertTrue(bands[0].second < 10_000)
        assertTrue(bands[1].second in 10_000 until 25_000)
        assertTrue(bands[2].second >= 25_000)
    }
}
