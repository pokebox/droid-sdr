package org.sdrpp.nativeapp.core

import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * 频率与带宽的显示格式化。
 *
 * 关键约束：频率读数必须是等宽数字，且整数部分与小数部分用不同字号呈现，
 * 所以这里返回结构化的分段而不是拼好的字符串——拼好的字符串没法分段排版。
 */
object FreqFormat {

    /** 频率读数的分段结果：整数 MHz 部分 + 小数部分 + 单位。 */
    data class FrequencyParts(
        val major: String,
        val minor: String,
        val unit: String
    )

    /**
     * 格式化为 MHz，固定 6 位小数（Hz 级精度）。
     * 例：433_920_000 → ("433", "920 000", "MHz")
     */
    fun forDisplay(hz: Long): FrequencyParts {
        val absHz = abs(hz)
        val mhz = absHz / 1_000_000
        val remainder = absHz % 1_000_000
        val minor = String.format(Locale.US, "%06d", remainder)
        // 每 3 位插一个空格，读起来比连续 6 位数字快得多
        val grouped = "${minor.substring(0, 3)} ${minor.substring(3)}"
        return FrequencyParts(
            major = (if (hz < 0) "-" else "") + mhz.toString(),
            minor = grouped,
            unit = "MHz"
        )
    }

    /** 紧凑单行形式，用于列表、书签、状态栏。例：433.920 MHz */
    fun compact(hz: Long, decimals: Int = 3): String {
        val mhz = hz / 1_000_000.0
        return String.format(Locale.US, "%.${decimals}f MHz", mhz)
    }

    /** 只保留有效小数位，去掉尾随 0。例：12.5 kHz / 200 kHz / 2.4 MHz */
    fun bandwidth(hz: Int): String {
        val abs = abs(hz)
        return when {
            abs >= 1_000_000 -> trimZeros(abs / 1_000_000.0) + " MHz"
            abs >= 1_000 -> trimZeros(abs / 1_000.0) + " kHz"
            else -> "$abs Hz"
        }
    }

    /** 采样率显示，例：2.4 MS/s */
    fun sampleRate(hz: Int): String = trimZeros(hz / 1_000_000.0) + " MS/s"

    /** 频率轴刻度标签：根据跨度决定精度，窄跨度下显示 kHz 才有意义。 */
    /** 频率刻度上的一条：频率、它在窗口里的相对位置（0..1）、显示文本。 */
    data class AxisTick(val hz: Long, val frac: Float, val label: String)

    /**
     * 生成刻度：按 1/2/5 × 10ⁿ 的"整齐步进"，不是把窗口等分。
     *
     * 这样刻度值永远是 100.0 / 100.5 / 101.0 这类固定值，缩放时步进自动变（密度自适应）。
     *
     * @param maxTicks 期望的最多条数，实际会按步进取整后落在它附近
     */
    fun axisTicks(startHz: Long, spanHz: Long, maxTicks: Int): List<AxisTick> {
        if (spanHz <= 0L) return emptyList()
        val step = niceStep(spanHz, maxTicks)
        val end = startHz + spanHz
        // 第一个落在窗口内的步进整数倍
        var hz = ((startHz + step - 1) / step) * step
        val out = ArrayList<AxisTick>(maxTicks + 2)
        var guard = 0
        while (hz <= end && guard++ < 64) {
            val frac = (hz - startHz).toFloat() / spanHz.toFloat()
            out += AxisTick(hz, frac, labelFor(hz, step))
            hz += step
        }
        return out
    }

    /** 1/2/5 × 10ⁿ 里不小于 raw 的最小值。 */
    private fun niceStep(spanHz: Long, maxTicks: Int): Long {
        val raw = spanHz.toDouble() / maxTicks.coerceAtLeast(1)
        val exp = kotlin.math.floor(kotlin.math.log10(raw))
        val base = Math.pow(10.0, exp)
        val n = raw / base
        val mult = when {
            n <= 1.0 -> 1.0
            n <= 2.0 -> 2.0
            n <= 5.0 -> 5.0
            else -> 10.0
        }
        return (mult * base).toLong().coerceAtLeast(1L)
    }

    /** 小数位由步进决定：步进够大就用整数，够细才给 1~2 位小数。 */
    private fun labelFor(hz: Long, stepHz: Long): String {
        val decimals = when {
            stepHz >= 1_000_000L -> 0
            stepHz >= 100_000L -> 1
            else -> 2
        }
        // 带 M 后缀，和 SDR++ 原版一致（90.1M / 100.5M）
        return String.format(Locale.US, "%.${decimals}f", hz / 1_000_000.0) + "M"
    }

    /** 把下拉框里的采样率选项转成可读文案。 */
    fun sampleRateOptions(rates: List<Int>): List<String> = rates.map { sampleRate(it) }

    private fun trimZeros(v: Double): String {
        val s = String.format(Locale.US, "%.3f", v)
        return s.trimEnd('0').trimEnd('.')
    }

    /** dB 值显示，固定一位小数，用于信号强度与静噪阈值。 */
    fun db(v: Float): String = String.format(Locale.US, "%.1f dB", v)

    /** 握手速率等小数值。 */
    fun percent(v: Float): String = "${(v * 100).roundToLong()}%"
}
