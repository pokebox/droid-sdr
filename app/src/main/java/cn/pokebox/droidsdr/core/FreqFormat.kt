package cn.pokebox.droidsdr.core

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
        // 低于 1 MHz 改用 kHz：写成 "0.500 MHz" 既难读，又把前面一位浪费在 0 上。
        // 硬件不一定能收到这么低，但界面不该在这里卡住用户。
        if (absHz < 1_000_000L) {
            val khz = absHz / 1_000
            val rem = absHz % 1_000
            return FrequencyParts(
                major = (if (hz < 0) "-" else "") + khz.toString(),
                minor = String.format(Locale.US, "%03d", rem),
                unit = "kHz"
            )
        }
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

    /** 紧凑单行形式，用于列表、书签、状态栏。例：433.920 MHz / 500 kHz */
    fun compact(hz: Long, decimals: Int = 3): String {
        // 与 forDisplay 同一规则：这一段是 kHz 的地盘
        if (abs(hz) < 1_000_000L) return trimZeros(hz / 1_000.0) + " kHz"
        val mhz = hz / 1_000_000.0
        return String.format(Locale.US, "%.${decimals}f MHz", mhz)
    }

    /**
     * 带单位的频率读数：按量级自动切 kHz / MHz / GHz。
     *
     * 书签列表只写 `439.600` 的话，用户分不清是 MHz 还是 kHz——尤其短波
     * 7.074 MHz 与对讲 439.600 MHz 混在一个列表里时。
     *
     * 精度：kHz 取到 100 Hz（530 kHz / 100.8 kHz，尾零去掉），
     * MHz 与 GHz 固定 3 位小数——频率读数习惯定点，`433.920 MHz` 比 `433.92 MHz`
     * 更像仪表，也和顶部大读数一致。
     */
    fun withUnit(hz: Long): String = when {
        hz < 1_000_000L -> trimZeros(hz / 1_000.0) + " kHz"
        hz < 1_000_000_000L -> String.format(Locale.US, "%.3f MHz", hz / 1_000_000.0)
        else -> String.format(Locale.US, "%.3f GHz", hz / 1_000_000_000.0)
    }

    /**
     * 带宽显示，最多一位小数。
     *
     * 带宽是要"调到整数"的参数（12.5k / 150k / 2.8k / 200 Hz 都是标准值），
     * 所以读数必须收敛到这些常用值上，不能出现 12.49 / 149.97 这类浮点尾巴——
     * 否则用户看到"12.5 kHz"和"12.49 kHz"，会以为滑块坏了。
     *
     * 分级：<1 kHz 用 Hz；<100 kHz 用一位小数 kHz（尾随 .0 去掉）；≥100 kHz 用整数 kHz。
     * 例：200 Hz / 2.8 kHz / 12.5 kHz / 48 kHz / 150 kHz / 250 kHz
     */
    fun bandwidth(hz: Int): String {
        val abs = abs(hz)
        return when {
            abs >= 1_000_000 -> trimZeros(abs / 1_000_000.0) + " MHz"
            abs >= 100_000 -> String.format(Locale.US, "%.0f kHz", abs / 1_000.0)
            abs >= 1_000 -> {
                // 一位小数，整数值时不带 ".0"
                val tenths = Math.round(abs / 100.0).toLong()
                val whole = tenths / 10
                val frac = (tenths % 10).toInt()
                if (frac == 0) "$whole kHz" else "$whole.$frac kHz"
            }
            else -> "$abs Hz"
        }
    }

    /** 采样率显示，例：2.4 MS/s */
    fun sampleRate(hz: Int): String = trimZeros(hz / 1_000_000.0) + " MS/s"

    /**
     * 频率微调读数（**不含单位**，单位由调用处拼 " Hz"）。
     *
     * 必须用 Hz 整数，不能复用 kHz 缩写形式：微调步进是 50 Hz，若按"一位小数 kHz"
     * 显示，8600 → "+8.6 kHz"、8650 → "+8.7 kHz"（相邻两档才变），再细的档位就直接
     * 抹平了——滑一档读数不变，用户会以为控件没响应。
     * 规则：**读数分辨率不得粗于控件分辨率**。
     *
     * 千分位用半角空格（等宽字体下相位稳定，也不会像逗号那样被误读成小数点）；
     * 负号用 U+2212（真减号），字宽与 "+" 一致，连续变化时数值区不会左右跳。
     * 返回纯数值串而不是整串，是为了让"数值槽 + 固定单位槽"的控件能直接复用。
     *
     * 例：0 → "0"、8650 → "+8 650"、−1250 → "−1 250"
     */
    fun trimLabelValue(hz: Int): String {
        if (hz == 0) return "0"
        val sign = if (hz < 0) "\u2212" else "+"
        val grouped = abs(hz).toString().reversed().chunked(3).joinToString(" ").reversed()
        return "$sign$grouped"
    }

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
    fun axisTicks(
        startHz: Long,
        spanHz: Long,
        maxTicks: Int,
        unit: Int = 0
    ): List<AxisTick> {
        if (spanHz <= 0L) return emptyList()
        val step = niceStep(spanHz, maxTicks)
        val end = startHz + spanHz
        // 第一个落在窗口内的步进整数倍
        var hz = ((startHz + step - 1) / step) * step
        val out = ArrayList<AxisTick>(maxTicks + 2)
        var guard = 0
        while (hz <= end && guard++ < 64) {
            val frac = (hz - startHz).toFloat() / spanHz.toFloat()
            out += AxisTick(hz, frac, labelFor(hz, step, unit))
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
    private fun labelFor(hz: Long, stepHz: Long, unit: Int = 0): String {
        val decimals = when {
            stepHz >= 1_000_000L -> 0
            stepHz >= 100_000L -> 1
            else -> 2
        }
        // 单位可强制。自动时低于 1 MHz 换 kHz（否则刻度上全是 "0.10M / 0.30M"），
        // 再往上带 M 后缀（90.1M / 100.5M）；强制 kHz/Hz 用于只看 kHz 的场景。
        return when (unit) {
            1 -> "$hz"
            2 -> String.format(Locale.US, "%.${if (decimals == 0) 0 else 1}f", hz / 1_000.0) + "k"
            else -> when {
                hz <= 0L -> "0"
                hz < 1_000_000L -> trimZeros(hz / 1_000.0) + "k"
                else -> String.format(Locale.US, "%.${decimals}f", hz / 1_000_000.0) + "M"
            }
        }
    }

    /** 把下拉框里的采样率选项转成可读文案。 */
    fun sampleRateOptions(rates: List<Int>): List<String> = rates.map { sampleRate(it) }

    private fun trimZeros(v: Double): String {
        val s = String.format(Locale.US, "%.3f", v)
        return s.trimEnd('0').trimEnd('.')
    }

    /**
     * 频率编辑框的初始文本（MHz，去掉小数末尾的 0）。
     *
     * 读数固定 6 位小数（`107.510000`）是为了对齐与读出 Hz 级变化，但把它塞进
     * 编辑框会让用户每次先删一串 0。编辑框里 6 位小数没有任何意义：`107.51` 解析
     * 结果与 `107.510000` 完全相同，`100` 就是 100 MHz。
     *
     * 只在**打开编辑框时**用一次；用户输入过程中不再改写文本，否则输到一半会被吞掉。
     */
    fun editText(hz: Long): String =
        String.format(Locale.US, "%.6f", hz / 1e6).trimEnd('0').trimEnd('.')

    /** dB 值显示，固定一位小数，用于信号强度与静噪阈值。 */
    fun db(v: Float): String = String.format(Locale.US, "%.1f dB", v)

    /** 握手速率等小数值。 */
    fun percent(v: Float): String = "${(v * 100).roundToLong()}%"
}
