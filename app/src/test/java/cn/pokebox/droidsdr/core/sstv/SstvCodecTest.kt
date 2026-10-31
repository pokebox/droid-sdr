package cn.pokebox.droidsdr.core.sstv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 编解码往返测试。
 *
 * 这是整个 SSTV 功能唯一能脱离电台验证的地方：编码器产出的样本直接喂给解码器，
 * 一条链路里没有声卡、没有调制、没有噪声。**往返不成立，上机就一定是白屏**，
 * 所以宁可在这里多跑几秒，也不靠两台手机对拍来定位。
 */
class SstvCodecTest {

    private fun pattern(w: Int, h: Int): SstvImage {
        val img = SstvImage(w, h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val r = x * 255 / (w - 1)
                val g = y * 255 / (h - 1)
                // 棋盘格给横向/纵向都留高频，纯渐变会让"整行错位"这种 bug 看不出来
                val b = if (((x / 16) + (y / 16)) % 2 == 0) 255 else 0
                img.argb[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return img
    }

    private class Result(val mode: SstvMode?, val image: SstvImage?, val rows: Int)

    /** 编码 → 按块喂给解码器；[limitSamples] 用来只解前几行，跑得快。 */
    private fun roundTrip(
        mode: SstvMode,
        src: SstvImage,
        rate: Int = 48_000,
        limitSamples: Int = Int.MAX_VALUE
    ): Result {
        val enc = SstvEncoder(mode, src, rate)
        val dec = SstvDecoder(rate)
        val chunk = FloatArray(4096)
        var fed = 0
        while (fed < limitSamples) {
            val n = enc.read(chunk, chunk.size)
            if (n <= 0) break
            val take = minOf(n, limitSamples - fed)
            dec.feed(chunk, take)
            fed += take
        }
        return Result(dec.mode, dec.image, dec.rowsDone)
    }

    private fun meanError(a: SstvImage, b: SstvImage, rows: Int): Double {
        var sum = 0.0
        var count = 0
        for (y in 0 until rows) {
            for (x in 0 until a.width) {
                val pa = a.argb[y * a.width + x]
                val pb = b.argb[y * b.width + x]
                // 只比亮度：SSTV 的色度是隔行/隔像素抽样的，本身就不该逐像素对齐
                sum += abs(SstvImage.luma(pa) - SstvImage.luma(pb))
                count++
            }
        }
        return if (count == 0) 999.0 else sum / count
    }

    @Test
    fun visIsRecognisedForEveryMode() {
        val headerSamples = 48_000 // 1 s：够覆盖 880 ms 的 VIS 头（300+10+300+270）
        for (m in SstvMode.all) {
            val r = roundTrip(m, SstvImage(m.width, m.height), limitSamples = headerSamples)
            assertNotNull("VIS 未识别：${m.label}", r.mode)
            assertEquals("VIS 识别成别的模式：${m.label}", m.id, r.mode?.id)
        }
    }

    @Test
    fun martinM1RoundTrip() {
        val m = SstvMode.MARTIN_M1
        val src = pattern(m.width, m.height)
        val r = roundTrip(m, src)
        assertEquals(m.id, r.mode?.id)
        val img = r.image!!
        assertEquals(m.height, r.rows)
        val err = meanError(src, img, m.height)
        println("Martin M1 亮度平均误差 = ${"%.2f".format(err)}")
        assertTrue("Martin M1 误差过大：$err", err < 8.0)
    }

    @Test
    fun robot36RoundTrip() {
        val m = SstvMode.ROBOT_36
        val src = pattern(m.width, m.height)
        val r = roundTrip(m, src)
        assertEquals(m.id, r.mode?.id)
        val err = meanError(src, r.image!!, m.height)
        println("Robot 36 亮度平均误差 = ${"%.2f".format(err)}")
        assertTrue("Robot 36 误差过大：$err", err < 10.0)
    }

    @Test
    fun pd120PartialRoundTrip() {
        val m = SstvMode.PD_120
        val src = pattern(m.width, m.height)
        // 只喂 12 秒：约 24 行，足以暴露行时序/同步判定的问题
        val r = roundTrip(m, src, limitSamples = 48_000 * 12)
        assertEquals(m.id, r.mode?.id)
        assertTrue("PD 120 解出的行数太少：${r.rows}", r.rows > 10)
        val err = meanError(src, r.image!!, (r.rows / 2) * 2)
        println("PD 120 前 ${r.rows} 行亮度平均误差 = ${"%.2f".format(err)}")
        assertTrue("PD 120 误差过大：$err", err < 10.0)
    }

    @Test
    fun scottieS1PartialRoundTrip() {
        val m = SstvMode.SCOTTIE_S1
        val src = pattern(m.width, m.height)
        // Scottie 的 G/B 在同步之前，专门验证"往回取像素"没有越界/错位
        val r = roundTrip(m, src, limitSamples = 48_000 * 10)
        assertEquals(m.id, r.mode?.id)
        assertTrue("Scottie S1 解出的行数太少：${r.rows}", r.rows > 8)
        val err = meanError(src, r.image!!, r.rows)
        println("Scottie S1 前 ${r.rows} 行亮度平均误差 = ${"%.2f".format(err)}")
        assertTrue("Scottie S1 误差过大：$err", err < 12.0)
    }

    @Test
    fun wraaseHasNoSeparators() {
        val m = SstvMode.WRAASE_180
        assertEquals(711.0225, m.lineMs, 0.001)
        // 三段扫描之间不能有 1500 Hz 分隔，否则 235 ms 的段会被切碎
        val scans = m.segments.filter { it.comp == SstvComp.RED || it.comp == SstvComp.GREEN || it.comp == SstvComp.BLUE }
        assertEquals(3, scans.size)
        assertEquals(235.0, scans[0].durMs, 0.001)
        assertEquals(scans[0].endMs, scans[1].startMs, 0.0001)
    }

    @Test
    fun everyModeHasConsistentGeometry() {
        for (m in SstvMode.all) {
            assertEquals("${m.label} 行数不能被每同步行数整除", 0, m.height % m.linesPerSync)
            // 段必须连续且落在行内，否则编码会跳时、解码会取到邻行
            val sorted = m.segments.sortedBy { it.startMs }
            for (i in 1 until sorted.size) {
                assertEquals(
                    "${m.label} 第 $i 段不连续",
                    sorted[i - 1].endMs, sorted[i].startMs, 0.0001
                )
            }
            assertEquals("${m.label} 行时长与段总长不符", m.lineMs, sorted.last().endMs - sorted.first().startMs, 0.001)
            assertTrue("${m.label} VIS 越界", m.vis in 0..127)
        }
    }
}
