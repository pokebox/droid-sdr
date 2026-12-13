package cn.pokebox.droidsdr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 信号强度的聚合规则。
 *
 * 这条规则曾经是错的：`rssiDb` 与峰值都用 `maxOf`，数字只增不减，飞机飞远也停在
 * 过顶时的读数，界面上看起来就是"信号强度从来不变化"。
 */
class AdsbRssiTest {

    @Test
    fun `变弱时跟着下降 而不是停在上一次的最大值`() {
        // 过顶 -30 dBFS，两秒后 -50 dBFS：必须往弱的方向走
        var v = -30f
        repeat(10) { v = AdsbEngine.smoothRssi(v, -50f) }
        assertTrue("平滑后应接近新样本，实际 $v", v < -46f)
        assertTrue("不该一次跳到底（那是没做平滑）", v > -50f)
    }

    @Test
    fun `变强时也会上升`() {
        var v = -80f
        repeat(10) { v = AdsbEngine.smoothRssi(v, -40f) }
        // 10 帧后残留 0.8^10 ≈ 11% 的差距，落在 -44 附近
        assertTrue("平滑后应接近新样本，实际 $v", v > -46f)
        assertTrue(v < -40f)
    }

    @Test
    fun `单帧突变只走五分之一`() {
        // 一帧的权重是 20%：-100 → -50 应当落在 -90 附近
        assertEquals(-90f, AdsbEngine.smoothRssi(-100f, -50f), 0.01f)
    }

    @Test
    fun `持续同值时收敛到该值`() {
        var v = -100f
        repeat(60) { v = AdsbEngine.smoothRssi(v, -20f) }
        assertEquals(-20f, v, 0.5f)
    }

    @Test
    fun `峰值不会被平滑影响`() {
        // 峰值是独立的 maxOf，平滑只作用于当前值
        var current = -60f
        var peak = -60f
        repeat(20) {
            current = AdsbEngine.smoothRssi(current, -30f)
            peak = maxOf(peak, -30f)
        }
        assertEquals(-30f, peak, 0.001f)
        assertTrue(current > -32f)
    }
}
