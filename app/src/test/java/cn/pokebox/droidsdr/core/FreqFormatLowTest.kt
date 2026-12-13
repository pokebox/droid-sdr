package cn.pokebox.droidsdr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 1 MHz 以下统一用 kHz：读数、紧凑形式、坐标轴刻度三处必须一致。 */
class FreqFormatLowTest {

    @Test
    fun `主读数额度低于 1MHz 时用 kHz`() {
        val p = FreqFormat.forDisplay(500_000)
        assertEquals("500", p.major)
        assertEquals("000", p.minor)
        assertEquals("kHz", p.unit)
    }

    @Test
    fun `紧凑形式低于 1MHz 用 kHz 且去掉尾零`() {
        assertEquals("500 kHz", FreqFormat.compact(500_000, 4))
        assertEquals("5.5 kHz", FreqFormat.compact(5_500, 4))
        // 到了 MHz 就回到 MHz，小数位沿用调用方给的值
        assertEquals("1.0000 MHz", FreqFormat.compact(1_000_000, 4))
    }

    @Test
    fun `坐标轴刻度在低频段用 k 后缀`() {
        val ticks = FreqFormat.axisTicks(0, 2_000_000, 5)
        assertTrue(ticks.isNotEmpty())
        // 窗口跨过 1 MHz 时，低于 1 MHz 的刻度用 k，≥1 MHz 的仍用 M
        val low = ticks.filter { it.hz in 1L until 1_000_000L }
        assertTrue(low.isNotEmpty())
        assertTrue(low.all { it.label.endsWith("k") })
        assertEquals("0", ticks.first().label)
    }

    @Test
    fun `高频段仍是 M 后缀`() {
        val ticks = FreqFormat.axisTicks(144_000_000, 2_000_000, 5)
        assertTrue(ticks.all { it.label.endsWith("M") })
    }
}
