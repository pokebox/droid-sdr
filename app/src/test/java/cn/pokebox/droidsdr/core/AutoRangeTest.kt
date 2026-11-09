package cn.pokebox.droidsdr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

/**
 * 自动量程：底边贴最弱信号、顶边取最强信号之上 10 dB。
 *
 * 固定上下限（0…−80）在只有底噪时会把大半屏幕空着，弱信号在瀑布上分不出来；
 * 这里要求量程跟着内容走，同时跨度要留安全余量。
 */
class AutoRangeTest {

    private fun noiseFrame(
        n: Int = 8192,
        center: Float = -60f,
        spread: Float = 2f,
        seed: Int = 1
    ): FloatArray {
        val r = Random(seed)
        return FloatArray(n) { center + (r.nextFloat() * 2f - 1f) * spread }
    }

    @Test
    fun onlyNoise_bottomSitsAtWeakestSignal() {
        val f = noiseFrame(center = -60f, spread = 2f)
        val (floor, ceil) = autoRangeDb(f)

        // 底边在最低噪声之下一点点（约 2 dB 余量），不是固定 -80
        assertTrue("floor=$floor 应贴近 -62 附近", abs(floor - (-62f)) < 2.5f)
        // 只有底噪时顶边由最小跨度决定，仍远低于固定上限 0
        assertEquals(floor + 30f, ceil, 0.01f)
        assertTrue("ceil=$ceil 不应再顶到 0", ceil < -20f)
    }

    @Test
    fun weakSignalIsVisible_spanNotFixed() {
        val f = noiseFrame(center = -70f, spread = 1.5f)
        val (floor, ceil) = autoRangeDb(f)
        val span = ceil - floor
        // 没有强信号时跨度明显小于 80 dB，屏幕高度都给了噪声与弱信号
        assertTrue("span=$span 应明显小于 80", span < 45f)
        assertTrue("span=$span 不应小于安全下限", span >= 30f - 1e-3f)
    }

    @Test
    fun strongCarrier_topTracksIt() {
        val f = noiseFrame(center = -60f, spread = 1f)
        f[100] = -10f // 一个高出底噪 50 dB 的窄带载波
        val (floor, ceil) = autoRangeDb(f)
        assertEquals(0f, ceil, 0.01f) // -10 + 10 = 0
        assertTrue("底边仍贴着噪声", abs(floor - (-62f)) < 2.5f)
    }

    @Test
    fun spanIsClampedForHugeDynamicRange() {
        val f = noiseFrame(center = -60f, spread = 1f)
        f[0] = -5f
        val (floor, ceil) = autoRangeDb(f, maxSpanDb = 40f)
        assertTrue("跨度应被夹到 40 dB", ceil - floor <= 40f + 1e-3f)
    }

    @Test
    fun deadFrame_doesNotCollapseRange() {
        val f = FloatArray(4096) { -140f }
        val (floor, ceil) = autoRangeDb(f)
        assertTrue("跨度至少保留安全下限", ceil - floor >= 30f - 1e-3f)
        assertTrue("上限不应跑到无意义的值", ceil <= 20f)
    }
}
