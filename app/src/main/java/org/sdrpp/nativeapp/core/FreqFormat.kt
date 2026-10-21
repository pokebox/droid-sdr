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
    fun axisLabel(hz: Long, spanHz: Long): String {
        val spanMhz = spanHz / 1_000_000.0
        return when {
            spanMhz < 0.5 -> String.format(Locale.US, "%.4f", hz / 1_000_000.0)
            spanMhz < 10 -> String.format(Locale.US, "%.3f", hz / 1_000_000.0)
            spanMhz < 100 -> String.format(Locale.US, "%.2f", hz / 1_000_000.0)
            else -> (hz / 1_000_000L).toString()
        }
    }

    /** 把 span 均分成 n 个整齐的刻度，返回 mHz 值列表。 */
    fun axisTicks(centerHz: Long, spanHz: Long, count: Int): List<Long> {
        if (count <= 1) return listOf(centerHz)
        val start = centerHz - spanHz / 2
        return (0 until count).map { i ->
            start + (spanHz * i) / (count - 1)
        }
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
