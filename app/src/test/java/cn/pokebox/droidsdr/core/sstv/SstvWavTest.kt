package cn.pokebox.droidsdr.core.sstv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** WAV 落盘/读取往返：这是"用对端 App 的 wav 测试"那条路的地基。 */
class SstvWavTest {

    @Test
    fun writeThenReadKeepsSamples() {
        val f = File.createTempFile("sstv", ".wav")
        try {
            val n = 48_000
            val src = FloatArray(n) { (0.7 * sin(2.0 * PI * 1500.0 * it / n)).toFloat() }
            SstvWav.write(f, src, 48_000)
            assertTrue("文件太小：${f.length()}", f.length() > 44 + n)

            val back = SstvWav.read(f)
            assertNotNull(back)
            assertEquals(48_000, back!!.rate)
            assertEquals(n, back.samples.size)
            var maxErr = 0f
            for (i in 0 until n) maxErr = maxOf(maxErr, abs(src[i] - back.samples[i]))
            // 16 bit 量化，1/32768 ≈ 3e-5；给两倍余量
            assertTrue("回读误差过大：$maxErr", maxErr < 1e-4f)
        } finally {
            f.delete()
        }
    }

    @Test
    fun encodedTransmissionSurvivesWavRoundTrip() {
        val m = SstvMode.ROBOT_36
        val img = SstvImage(m.width, m.height)
        for (y in 0 until m.height) for (x in 0 until m.width) {
            val v = if (((x / 32) + (y / 32)) % 2 == 0) 220 else 30
            img.argb[y * m.width + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        val f = File.createTempFile("sstv_rt", ".wav")
        try {
            val enc = SstvEncoder(m, img, 48_000)
            val w = SstvWav.Writer(f, 48_000)
            val buf = FloatArray(16_384)
            while (true) {
                val got = enc.read(buf, buf.size)
                if (got <= 0) break
                w.write(buf, got)
            }
            w.close()

            val audio = SstvWav.read(f)!!
            val dec = SstvDecoder(audio.rate)
            var i = 0
            while (i < audio.samples.size) {
                val n = minOf(4096, audio.samples.size - i)
                dec.feed(audio.samples, i, n)
                i += n
            }
            dec.flush()
            assertEquals(m.id, dec.mode?.id)
            assertEquals(m.height, dec.rowsDone)
            val out = dec.image!!
            var sum = 0.0
            var cnt = 0
            for (r in 0 until m.height) for (x in 0 until m.width) {
                sum += abs(SstvImage.luma(img.argb[r * m.width + x]) - SstvImage.luma(out.argb[r * m.width + x]))
                cnt++
            }
            val err = sum / cnt
            println("WAV 往返亮度误差 = ${"%.2f".format(err)}")
            assertTrue("WAV 往返误差过大：$err", err < 8.0)
        } finally {
            f.delete()
        }
    }
}
