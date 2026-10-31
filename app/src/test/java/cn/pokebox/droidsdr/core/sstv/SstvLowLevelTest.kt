package cn.pokebox.droidsdr.core.sstv

import org.junit.Test
import kotlin.math.abs

/** 解码器对"很小的输入"有多鲁棒：麦克风收到的信号常常只有 -30 dBFS。 */
class SstvLowLevelTest {

    private fun pattern(w: Int, h: Int): SstvImage {
        val img = SstvImage(w, h)
        for (y in 0 until h) for (x in 0 until w) {
            val v = if (((x / 16) + (y / 16)) % 2 == 0) 220 else 30
            img.argb[y * w + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        return img
    }

    @Test
    fun decodesAtVeryLowLevel() {
        val m = SstvMode.ROBOT_36
        val rate = 48_000
        val src = pattern(m.width, m.height)
        for (db in listOf(0.0, -20.0, -40.0, -50.0, -60.0)) {
            val g = Math.pow(10.0, db / 20.0).toFloat()
            val enc = SstvEncoder(m, src, rate)
            val dec = SstvDecoder(rate)
            val buf = FloatArray(4096)
            while (true) {
                val n = enc.read(buf, buf.size)
                if (n <= 0) break
                for (i in 0 until n) buf[i] *= g
                dec.feed(buf, n)
            }
            dec.flush()
            val img = dec.image
            var err = -1.0
            if (img != null) {
                var s = 0.0
                var c = 0
                for (r in 0 until m.height) for (x in 0 until m.width) {
                    s += abs(SstvImage.luma(src.argb[r * m.width + x]) - SstvImage.luma(img.argb[r * m.width + x]))
                    c++
                }
                err = s / c
            }
            println("%6.0f dBFS: 模式=%s 行=%d 误差=%.2f".format(db, dec.mode?.label, dec.rowsDone, err))
        }
    }
}
