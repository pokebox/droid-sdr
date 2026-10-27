package cn.pokebox.droidsdr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 扫描器电平测量的纯 JVM 测试。
 *
 * 这里最容易错的是**频率 → bin** 的映射：偏一个 bin 在 65536 点下只有 244 Hz，
 * 肉眼看不出来，但"扫到的东西对不上"这类现象就是它造成的。
 * 所以用合成频谱把边界逐条钉住：正中间、偏左、偏右、视口外、通带跨视口边缘。
 */
class ScanMathTest {

    /** 1000 个 bin，覆盖 1 MHz：每 bin 1 kHz，viewStart = 100 MHz。 */
    private val viewStart = 100_000_000L
    private val span = 1_000_000.0
    private val bins = FloatArray(1000) { -100f }

    /** 在 [hz] 处放一个宽 [widthBins] 的"信号"。 */
    private fun putPeak(hz: Long, db: Float, widthBins: Int = 3) {
        val center = ((hz - viewStart) / span * bins.size).toInt()
        for (i in (center - widthBins / 2)..(center + widthBins / 2)) {
            if (i in bins.indices) bins[i] = db
        }
    }

    @Test
    fun maxLevel_findsPeakAtExactFrequency() {
        putPeak(100_500_000L, -40f)
        assertEquals(-40f, ScanMath.maxLevel(bins, viewStart, span, 100_500_000L, 12_000.0), 0.01f)
    }

    @Test
    fun maxLevel_returnsFloorWhenNoSignal() {
        assertEquals(-100f, ScanMath.maxLevel(bins, viewStart, span, 100_123_000L, 12_000.0), 0.01f)
    }

    /** 通带宽度决定取几个 bin：12 kHz ≈ 12 个 bin，能把旁边的峰包进来。 */
    @Test
    fun maxLevel_widthCoversNeighbouringBin() {
        // 峰在 +6 kHz 处，测点中心在 0：宽 12 kHz 时应覆盖到，宽 2 kHz 时覆盖不到
        putPeak(100_506_000L, -30f)
        assertEquals(
            -30f,
            ScanMath.maxLevel(bins, viewStart, span, 100_500_000L, 12_000.0),
            0.01f
        )
        assertEquals(
            -100f,
            ScanMath.maxLevel(bins, viewStart, span, 100_500_000L, 2_000.0),
            0.01f
        )
    }

    /** 视口外的频点不能读到 -200 之外的假值，也不能崩。 */
    @Test
    fun maxLevel_outOfViewIsClampedNotCrashing() {
        val lvl = ScanMath.maxLevel(bins, viewStart, span, 200_000_000L, 12_000.0)
        assertEquals(-100f, lvl, 0.01f)
    }

    @Test
    fun seek_stepsUpAndFindsFirstHit() {
        putPeak(100_700_000L, -40f)
        val hit = ScanMath.seek(
            bins, viewStart, span, from = 100_500_000L, dir = 1, stepHz = 25_000L,
            startHz = 100_000_000L, endHz = 100_900_000L, passWidth = 12_000.0, levelDb = -60f
        )
        // 从 100.5 起步进 25k 向上：100.525 → ... → 100.700 命中
        assertEquals(100_700_000L, hit)
    }

    @Test
    fun seek_downwardsWorks() {
        putPeak(100_300_000L, -40f)
        val hit = ScanMath.seek(
            bins, viewStart, span, from = 100_500_000L, dir = -1, stepHz = 25_000L,
            startHz = 100_000_000L, endHz = 100_900_000L, passWidth = 12_000.0, levelDb = -60f
        )
        assertEquals(100_300_000L, hit)
    }

    @Test
    fun seek_returnsNullWhenOnlyNoise() {
        assertNull(
            ScanMath.seek(
                bins, viewStart, span, from = 100_100_000L, dir = 1, stepHz = 25_000L,
                startHz = 100_000_000L, endHz = 100_900_000L, passWidth = 12_000.0, levelDb = -60f
            )
        )
    }

    /** 信号在区间外（stop 之后）时不该命中。 */
    @Test
    fun seek_respectsRangeBounds() {
        putPeak(100_800_000L, -40f)
        assertNull(
            ScanMath.seek(
                bins, viewStart, span, from = 100_100_000L, dir = 1, stepHz = 25_000L,
                startHz = 100_000_000L, endHz = 100_500_000L, passWidth = 12_000.0, levelDb = -60f
            )
        )
    }

    /**
     * 通带伸出视口边缘时必须放弃，而不是拿半截数据去判。
     *
     * 这条是上游 `findSignal` 里的 `break`：视口外没有 FFT 数据，
     * 越界读到的边界 bin 会把"没信号"误判成"有信号"。
     */
    @Test
    fun seek_stopsAtViewEdge() {
        // 视口左边界 100.000 MHz，通带 12 kHz：从 100.020 向下找，
        // 100.005 时通带左侧已经出界（99.999 < 100.000）→ 应返回 null
        bins.fill(-100f)
        val hit = ScanMath.seek(
            bins, viewStart, span, from = 100_020_000L, dir = -1, stepHz = 5_000L,
            startHz = 99_000_000L, endHz = 101_000_000L, passWidth = 12_000.0, levelDb = -60f
        )
        assertNull(hit)
    }

    /**
     * 默认区间必须内缩半个通带。
     *
     * 这条对应一个真实卡死：默认区间取成整段视图时，首个候选点的通带就压在视口边界上，
     * [ScanMath.seek] 直接放弃 → 扫描器一格一格爬却永不判定。
     */
    @Test
    fun range_insetsByHalfPassbandWhenDefaulted() {
        val (s0, e0) = ScanMath.range(
            viewStart = 86_405_000L,
            viewEnd = 102_405_000L,
            stepHz = 25_000L,
            vfoWidthHz = 150_000L,
            cfgStart = 0L,
            cfgEnd = 0L
        )
        assertEquals(86_405_000L + 75_000L + 25_000L, s0)
        assertEquals(102_405_000L - 75_000L - 25_000L, e0)
    }

    /**
     * 用户设过的范围也要夹进"内缩后"的区间。
     *
     * 夹到 100.000 MHz 是不行的：通带 12.5 kHz 里有一半在视口外，
     * 那一半拿不到真实数据，判出来的电平是边界 bin 顶出来的假值。
     */
    @Test
    fun range_clampsUserRangeIntoInsetSpan() {
        val (s0, e0) = ScanMath.range(
            viewStart = 100_000_000L,
            viewEnd = 102_000_000L,
            stepHz = 25_000L,
            vfoWidthHz = 12_500L,
            cfgStart = 99_000_000L,
            cfgEnd = 101_000_000L
        )
        // lo = viewStart + 6250 + 25000
        assertEquals(100_031_250L, s0)
        // hi = viewEnd - 6250 - 25000；用户设的 101.000 MHz 落在里面，保持不变
        assertEquals(101_000_000L, e0)
    }

    /** 视图窄到放不下通带时退回整段视图，不能塌成负区间。 */
    @Test
    fun range_narrowViewFallsBackToFullView() {
        val (s0, e0) = ScanMath.range(
            viewStart = 100_000_000L,
            viewEnd = 100_100_000L,
            stepHz = 25_000L,
            vfoWidthHz = 150_000L,
            cfgStart = 0L,
            cfgEnd = 0L
        )
        assertEquals(100_000_000L, s0)
        assertEquals(100_100_000L, e0)
    }
}
