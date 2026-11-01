package cn.pokebox.droidsdr.core.sstv

import org.junit.Test

/**
 * 标定：量一下本机解调链量出来的同步脉冲宽度。
 *
 * [SstvModeEstimator] 靠"宽度落在哪一档"来排除掉大半的模式，
 * 档位边界必须对着**实测**宽度定，不能照着标称值拍脑袋——
 * 后沿过门限的时刻被低通拖后，实测总比标称宽一点。
 */
class SstvSyncWidthCalibrationTest {

    @Test
    fun printMeasuredSyncWidths() {
        val rate = 48_000
        println("模式             标称  实测宽度(ms)  分布")
        for (m in SstvMode.all) {
            val widths = ArrayList<Double>()
            val dec = SstvDecoder(rate).apply {
                autoDetect = false
                syncProbe = { w, _ -> widths.add(w) }
                configure(freeRun = true, autoDetect = false, fallback = m)
            }
            val enc = SstvEncoder(m, SstvImage(m.width, m.height), rate)
            val buf = FloatArray(4096)
            var fed = 0
            // 解 12 秒就够，每种模式都能收到十几个同步
            while (fed < 12 * rate) {
                val n = enc.read(buf, buf.size)
                if (n <= 0) break
                dec.feed(buf, n)
                fed += n
            }
            val sorted = widths.sorted()
            val med = if (sorted.isEmpty()) 0.0 else sorted[sorted.size / 2]
            val min = sorted.firstOrNull() ?: 0.0
            val max = sorted.lastOrNull() ?: 0.0
            println(
                "%-16s %6.2f  %8.2f  [%.2f .. %.2f] n=%d".format(
                    m.label, m.syncMs, med, min, max, widths.size
                )
            )
        }
    }
}
