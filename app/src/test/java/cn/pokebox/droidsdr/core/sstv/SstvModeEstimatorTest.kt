package cn.pokebox.droidsdr.core.sstv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 模式估计器测试 —— 重点是用户报的那个 bug：**Scottie DX 被判成 PD 90**。
 *
 * 两者的行长度差着 33%，本来不该混，但一个假同步脉冲就会把 1050 ms 的一行
 * 切成 ~700 ms，正好落在 PD 90 上。robot36 靠"先按同步宽度分档"从根上排除了这种可能：
 * Scottie 的同步 9 ms、PD 的同步 20 ms，差一倍以上。
 */
class SstvModeEstimatorTest {

    private val rate = 48_000

    private fun ms(v: Double): Long = (v * rate / 1000.0).toLong()

    /** 按给定宽度和间隔喂一串同步脉冲，返回最后一次识别结果。 */
    private fun run(widthMs: Double, lineMs: Double, count: Int = 6): SstvMode? {
        val est = SstvModeEstimator(rate)
        var pos = 0L
        var last: SstvMode? = null
        repeat(count) {
            last = est.onSync(widthMs, pos) ?: last
            pos += ms(lineMs)
        }
        return last
    }

    @Test
    fun scottieDxIsIdentifiedByItsNineMsSync() {
        assertEquals("Scottie DX", run(9.06, 1049.7)?.label)
    }

    @Test
    fun pd90IsIdentifiedByItsTwentyMsSync() {
        assertEquals("PD 90", run(20.06, 703.04)?.label)
    }

    /**
     * 同样的行长度（703 ms），只把脉冲宽度从 20 ms 换成 9 ms，就绝不能再判成 PD 90。
     *
     * 这一条就是分档的意义：宽度是模式自带的硬约束，比间隔可靠。
     */
    @Test
    fun sameIntervalWithNarrowSyncIsNeverPd() {
        val m = run(9.06, 703.04)
        assertNotEquals("PD 90", m?.label)
        assertNotEquals("PD 120", m?.label)
    }

    /** 9 ms 档里只该出现 Robot / Scottie，20 ms 档里只该出现 PD。 */
    @Test
    fun classesNeverMix() {
        for (mode in SstvMode.all) {
            val width = when {
                mode.syncMs < 7.0 -> 5.0
                mode.syncMs < 14.0 -> 9.0
                else -> 20.0
            }
            val got = run(width, mode.lineMs)
            assertEquals("${mode.label} 没认出来", mode.id, got?.id)
        }
    }

    /** 间隔忽长忽短（有噪声）时不认，而不是硬凑一个最像的。 */
    @Test
    fun jitteryIntervalsAreRejected() {
        val est = SstvModeEstimator(rate)
        var pos = 0L
        var last: SstvMode? = null
        val seq = doubleArrayOf(690.0, 716.0, 685.0, 720.0, 693.0, 713.0)
        for (line in seq) {
            last = est.onSync(20.06, pos) ?: last
            pos += ms(line)
        }
        assertNull("抖成这样不该认", last)
    }

    /** 宽度不在任何一档（比如 VIS 停止位和首行同步连成 45 ms）就整条丢掉。 */
    @Test
    fun pulseOutsideEveryClassIsIgnored() {
        val est = SstvModeEstimator(rate)
        var pos = 0L
        var any: SstvMode? = null
        repeat(8) {
            any = est.onSync(45.0, pos) ?: any
            pos += ms(446.4)
        }
        assertNull(any)
    }

    /** 4 个间隔之前不给结论。 */
    @Test
    fun needsFourIntervals() {
        val est = SstvModeEstimator(rate)
        var pos = 0L
        // 第 1 个脉冲只当基准，之后每来一个才多一个间隔
        assertNull(est.onSync(9.06, pos)); pos += ms(1049.7)
        assertNull(est.onSync(9.06, pos)); pos += ms(1049.7)
        assertNull(est.onSync(9.06, pos)); pos += ms(1049.7)
        assertNull(est.onSync(9.06, pos)); pos += ms(1049.7)
        // 第 5 个脉冲 = 第 4 个间隔，这时才够
        assertEquals("Scottie DX", est.onSync(9.06, pos)?.label)
    }
}
