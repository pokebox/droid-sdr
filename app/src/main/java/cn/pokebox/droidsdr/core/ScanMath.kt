package cn.pokebox.droidsdr.core

/**
 * 扫描器的电平测量。
 *
 * 抽成纯函数是为了能逐条断言：**频率 → bin 的映射**是这类代码最容易出错的地方
 * （早先 SSB 通道偏移就是同一类错误：看着像"能出声"，实际整段偏了半个带宽）。
 *
 * 坐标系与频谱曲线完全一致：[bins] 是 fftshift 之后的数组，第 0 个 bin 对应
 * [viewStart]，最后一个对应 `viewStart + span`。
 */
object ScanMath {

    /**
     * 取 `hz ± width/2` 范围内最强的 bin（dBFS）。
     *
     * 取最大值而不是平均：扫描要找的是"这里有信号"，平均会把窄带载波摊薄，
     * 12.5 kHz 的频道在 16 MHz 跨度下只有 ~50 个 bin，平均后能掉 10 dB 以上。
     *
     * 越界部分按边界截断（不是返回 -Infinity）：视口边缘的候选频点仍然要能判，
     * 只是它只覆盖了一半的通带。
     */
    fun maxLevel(bins: FloatArray, viewStart: Long, span: Double, hz: Long, width: Double): Float {
        if (bins.isEmpty() || span <= 0.0) return -200f
        val perHz = bins.size / span
        val lo = (((hz - width / 2) - viewStart) * perHz).toInt().coerceIn(0, bins.size - 1)
        val hi = (((hz + width / 2) - viewStart) * perHz).toInt().coerceIn(lo, bins.size - 1)
        var m = -200f
        for (i in lo..hi) if (bins[i] > m) m = bins[i]
        return m
    }

    /**
     * 沿 [dir]（+1 向上 / -1 向下）从 [from] 开始找第一个电平达标的频点。
     *
     * 与上游 `findSignal` 一致：只在 `[startHz, endHz]` 且**整条通带都落在可见跨度内**
     * 的频点上判断——通带伸出视口的部分没有数据，测出来的电平是假的。
     *
     * @return 命中的频率；扫到区间尽头都没命中返回 null。
     */
    fun seek(
        bins: FloatArray,
        viewStart: Long,
        span: Double,
        from: Long,
        dir: Int,
        stepHz: Long,
        startHz: Long,
        endHz: Long,
        passWidth: Double,
        levelDb: Float
    ): Long? {
        if (stepHz <= 0L) return null
        val viewEnd = viewStart + span
        var f = from + dir * stepHz
        while (f in startHz..endHz) {
            if (f - passWidth / 2 < viewStart || f + passWidth / 2 > viewEnd) return null
            if (maxLevel(bins, viewStart, span, f, passWidth) >= levelDb) return f
            f += dir * stepHz
        }
        return null
    }

    /**
     * 扫描区间：夹进可见跨度，并在"从视图默认"时内缩半个通带。
     *
     * 为什么要内缩：[seek] 会放弃"通带伸出视口"的候选点（越界部分是用边界 bin 顶的，
     * 判出来的电平是假的）。默认区间若正好等于视图，首尾候选点永远在边界上，
     * 扫描器会一格一格爬却永远不判定——第一版就是这么卡住的。
     *
     * @param cfgStart/cfgEnd 用户设过的范围；<= 0 表示没设过，按视图默认。
     */
    fun range(
        viewStart: Long,
        viewEnd: Long,
        stepHz: Long,
        vfoWidthHz: Long,
        cfgStart: Long,
        cfgEnd: Long
    ): Pair<Long, Long> {
        val margin = vfoWidthHz / 2 + stepHz
        val insetStart = viewStart + margin
        val insetEnd = viewEnd - margin
        // 视图太窄时不内缩，否则区间会塌成负数
        val lo = if (insetEnd - insetStart >= stepHz) insetStart else viewStart
        val hi = if (insetEnd - insetStart >= stepHz) insetEnd else viewEnd
        val s0 = if (cfgStart <= 0L) lo else cfgStart.coerceIn(lo, hi)
        val e0 = if (cfgEnd <= 0L) hi else cfgEnd.coerceIn(lo, hi)
        return if (e0 - s0 < stepHz) lo to hi else s0 to e0
    }
}
