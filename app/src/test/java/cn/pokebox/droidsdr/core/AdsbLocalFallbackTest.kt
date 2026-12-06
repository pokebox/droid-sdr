package cn.pokebox.droidsdr.core

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 局部 CPR 兜底规则的边界。
 *
 * 这条规则决定"设备在移动时会不会把飞机画到几百公里外"：参考点过期、或者解出来的点
 * 接不上已有航迹，都必须拒绝。拒绝的代价只是这一帧没有位置（下一帧还有全局解），
 * 误接的代价是整条航迹报废。
 */
class AdsbLocalFallbackTest {

    private val prev = LatLon(31.2304, 121.4737)   // 上海

    /** 纬度 0.01° ≈ 1.11 km。 */
    private fun northOfPrev(deg: Double) = LatLon(prev.lat + deg, prev.lon)

    @Test
    fun `没有上一位置时不采纳局部解`() {
        // 首次定位一律等奇偶配对：拿一个可能过期的参考点去赌分区，错了就是整区偏
        assertFalse(AdsbEngine.localFixAcceptable(null, northOfPrev(0.001), 0L))
    }

    @Test
    fun `参考点过期后不采纳局部解`() {
        val p = northOfPrev(0.001)
        assertTrue(AdsbEngine.localFixAcceptable(prev, p, AdsbEngine.RECEIVER_TTL_MS))
        assertFalse(AdsbEngine.localFixAcceptable(prev, p, AdsbEngine.RECEIVER_TTL_MS + 1))
    }

    @Test
    fun `解出来的点接不上航迹就拒绝`() {
        // 0.5 s 内飞不出 8 km：差这么远说明解到了别的分区
        assertTrue(AdsbEngine.localFixAcceptable(prev, northOfPrev(0.001), 0L))
        assertFalse(AdsbEngine.localFixAcceptable(prev, northOfPrev(0.5), 0L))
    }

    @Test
    fun `参考点差一整个分区时一定被拒`() {
        // 6° 纬度 ≈ 666 km，正是参考点偏掉后局部解的典型错误
        assertFalse(AdsbEngine.localFixAcceptable(prev, northOfPrev(6.0), 0L))
    }
}
