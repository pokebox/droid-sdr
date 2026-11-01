package cn.pokebox.droidsdr.core.sstv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 全部 15 种模式各跑一遍完整往返：编码器 → 解码器 → 比图。
 *
 * 现有的用例只覆盖了 Martin M1 / Robot 36 / PD 120 / Scottie S1 四种，
 * 剩下的（尤其 640×496 的 PD 120/180/240、800×616 的 PD 290，以及行长 1050 ms 的
 * Scottie DX）从来没有端到端跑过。模式表里任何一个 startMs/durMs 写错，
 * 单看代码是发现不了的——只有解出来对不上才知道。
 *
 * 这个用例会比较慢（合计约 2200 秒音频），但只在本地跑，值得。
 */
class SstvAllModesTest {

    private companion object {
        const val RATE = 48_000
    }

    /** 横向渐变 + 纵向渐变 + 棋盘格：三个方向都有高频，错位/串色藏不住。 */
    private fun pattern(w: Int, h: Int): SstvImage {
        val img = SstvImage(w, h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val r = x * 255 / (w - 1)
                val g = y * 255 / (h - 1)
                val b = if (((x / 16) + (y / 16)) % 2 == 0) 255 else 0
                img.argb[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return img
    }

    private fun meanError(a: SstvImage, b: SstvImage, rows: Int): Double {
        var sum = 0.0
        var n = 0
        val h = minOf(rows, a.height, b.height)
        for (y in 0 until h) {
            for (x in 0 until a.width) {
                sum += abs(SstvImage.luma(a.argb[y * a.width + x]) - SstvImage.luma(b.argb[y * b.width + x]))
                n++
            }
        }
        return if (n == 0) 999.0 else sum / n
    }

    @Test
    fun everyModeRoundTrips() {
        println("模式             尺寸        行  VIS  时长(s)  编码样本   误差")
        val failures = ArrayList<String>()
        for (m in SstvMode.all) {
            val src = pattern(m.width, m.height)
            val enc = SstvEncoder(m, src, RATE)
            val dec = SstvDecoder(RATE)
            val buf = FloatArray(8192)
            var fed = 0L
            while (true) {
                val n = enc.read(buf, buf.size)
                if (n <= 0) break
                dec.feed(buf, n)
                fed += n
            }
            // 真机上收尾（stopRx / WAV 读完）都会调 flush，最后一行靠它出来
            dec.flush()

            val img = dec.image
            val err = if (img == null) 999.0 else meanError(src, img, dec.rowsDone)
            val expected = enc.totalSamples
            println(
                "%-16s %4d×%-4d %4d  %3d  %7.1f  %9d  %6.2f".format(
                    m.label, m.width, m.height, dec.rowsDone, m.vis, fed / RATE.toDouble(), fed, err
                )
            )

            if (dec.mode?.id != m.id) failures += "${m.label}: VIS 认成了 ${dec.mode?.label}"
            if (dec.rowsDone != m.height) failures += "${m.label}: 只解出 ${dec.rowsDone}/${m.height} 行"
            if (fed != expected) failures += "${m.label}: 编码长度 $fed ≠ 预期 $expected"
            // 20 是宽容线：只用来抓"整行错位/整段串色"这种结构性错误
            if (err > 20.0) failures += "${m.label}: 亮度平均误差 $err 过大"
        }
        if (failures.isNotEmpty()) {
            throw AssertionError("有 ${failures.size} 项不合格：\n" + failures.joinToString("\n"))
        }
    }

    /**
     * 编码总时长必须等于 VIS 头 + 行数×行长 + 尾巴。
     *
     * 这条是给模式表上的保险：lineMs 和 segments 是两处独立的数据，
     * 手改一处忘了另一处，图像会在解调端慢慢错位——而这个用例会立刻报出来。
     */
    @Test
    fun encodedLengthMatchesModeTable() {
        for (m in SstvMode.all) {
            val enc = SstvEncoder(m, SstvImage(m.width, m.height), RATE)
            val expect = (910 + m.imageMs + 300) * RATE / 1000
            // 每个扫描段/分隔段各自四舍五入到整样本，一行里有 segments.size 次取整，
            // 最坏累计 = 每行 segments.size 个样本；再留 4 个样本给头尾。
            val slack = (m.segments.size * m.height / 2 + 4).toDouble()
            assertTrue(
                "${m.label}: 编码 ${enc.totalSamples} 样本，模式表算出来 $expect（容差 $slack）",
                abs(enc.totalSamples - expect) <= slack
            )
        }
    }
}
