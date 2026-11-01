package cn.pokebox.droidsdr.core.sstv

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 扫描行长度估计器 —— 移植自 xdsopl/robot36 的 `scanline_estimator.rsh`（Apache-2.0）。
 *
 * 核心不是"量个间隔去全表里找最像的"，而是**先按同步脉冲宽度分档**：
 *
 * | 档 | 同步宽度 | 该档的模式 |
 * |----|----------|-----------|
 * | 0  | ~5 ms    | Martin M1/M2、Wraase SC2-180 |
 * | 1  | ~9 ms    | Robot 36/72、Scottie S1/S2/DX |
 * | 2  | 20 ms    | PD 50/90/120/160/180/240/290 |
 *
 * 宽度是模式名自带的硬约束，比行长度可靠得多：Scottie DX（9 ms 同步、1050 ms 行）
 * 和 PD 90（20 ms 同步、703 ms 行）同步宽度差一倍以上，一个假同步把 1050 切成 700，
 * 只比间隔就会判成 PD 90——先分档就永远不会发生。
 *
 * 档内再用**最近 4 个间隔的均值**比对（robot36 的 SMA），并且要求这 4 个间隔的
 * 标准差足够小（robot36 的 `sma_variance`）——间隔抖得厉害说明刚才那个脉冲是噪声，
 * 这一轮不认，等下一轮。
 *
 * 这里不碰音频，只吃"脉冲宽度 + 位置"，所以可以脱离解码器单独测。
 */
internal class SstvModeEstimator(private val rate: Int) {

    companion object {
        /** 三个宽度档的标称值（毫秒）。 */
        private val CLASS_MS = doubleArrayOf(5.0, 9.0, 20.0)

        /** robot36 的 sma_N：4 个间隔就够了，再多反而跟不上换模式。 */
        private const val SMA_N = 4

        /**
         * 宽度归到这档的前提：与标称值相差不超过 35%。
         *
         * 宽度来自"低于 1340 Hz 的那段有多长"，边沿被滤波器拖过一点，
         * 实测 4.86 ms 的 Martin 同步会量成 5.5~6.5 ms，所以要给足余量。
         * 档与档之间本身隔得很开（5 / 9 / 20），35% 不会串档。
         */
        private const val WIDTH_TOL = 0.35

        /** 行长度相对偏差上限（robot36 的 scanline_tolerance = 0.05）。 */
        private const val LINE_TOL = 0.05

        /** 4 个间隔的标准差上限，相对行长。超过就当这一批是噪声。 */
        private const val MAX_REL_STD = 0.012
    }

    /** 每一档各自一条间隔序列——20 ms 的脉冲不能污染 9 ms 那条。 */
    private val lastPos = LongArray(CLASS_MS.size) { -1L }
    private val ring = Array(CLASS_MS.size) { LongArray(SMA_N) }
    private val ringPos = IntArray(CLASS_MS.size)
    private val filled = IntArray(CLASS_MS.size)

    fun reset() {
        for (i in CLASS_MS.indices) {
            lastPos[i] = -1L
            ringPos[i] = 0
            filled[i] = 0
        }
    }

    /** 宽度（毫秒）落在哪一档；超出全部档的容差返回 -1。 */
    fun classOf(widthMs: Double): Int {
        var best = -1
        var bestErr = Double.MAX_VALUE
        for (i in CLASS_MS.indices) {
            val err = abs(widthMs - CLASS_MS[i]) / CLASS_MS[i]
            if (err < bestErr) {
                bestErr = err
                best = i
            }
        }
        return if (bestErr <= WIDTH_TOL) best else -1
    }

    /** 某个模式属于哪一档。 */
    fun classOfMode(m: SstvMode): Int = when {
        m.syncMs < 7.0 -> 0
        m.syncMs < 14.0 -> 1
        else -> 2
    }

    /** 这一档攒够的间隔数（测试用）。 */
    fun samples(cls: Int): Int = filled[cls]

    /**
     * 喂一个刚检测到的同步脉冲。
     *
     * @param widthMs 脉冲宽度（毫秒）
     * @param pos 脉冲后沿的位置（样本）
     * @return 认出来的模式；认不出返回 null（多数情况都返回 null，这是正常的）
     */
    fun onSync(widthMs: Double, pos: Long): SstvMode? {
        val cls = classOf(widthMs)
        if (cls < 0) return null

        val prev = lastPos[cls]
        lastPos[cls] = pos
        if (prev < 0) return null

        val gap = pos - prev
        if (gap <= 0) return null
        ring[cls][ringPos[cls]] = gap
        ringPos[cls] = (ringPos[cls] + 1) % SMA_N
        if (filled[cls] < SMA_N) filled[cls]++
        if (filled[cls] < SMA_N) return null

        // 均值与标准差（robot36 用平方和增量维护，这里 4 个数直接算，够快也够清楚）
        var sum = 0.0
        for (v in ring[cls]) sum += v
        val mean = sum / SMA_N
        var sq = 0.0
        for (v in ring[cls]) {
            val d = v - mean
            sq += d * d
        }
        val std = sqrt(sq / (SMA_N - 1))
        // 抖得厉害 = 这批脉冲里有噪声，宁可这一轮不认
        if (std > mean * MAX_REL_STD) return null

        val meanMs = mean * 1000.0 / rate
        var best: SstvMode? = null
        var bestDev = Double.MAX_VALUE
        for (m in SstvMode.all) {
            if (classOfMode(m) != cls) continue
            val dev = abs(meanMs - m.lineMs)
            if (dev < bestDev) {
                bestDev = dev
                best = m
            }
        }
        val pick = best ?: return null
        return if (bestDev <= pick.lineMs * LINE_TOL) pick else null
    }
}
