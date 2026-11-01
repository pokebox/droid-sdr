package cn.pokebox.droidsdr.core.sstv

import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * 信噪比扫频：在不同 SNR 下能解出多少行、图像误差多大。
 *
 * 这是"能不能用"的底线指标。用户拿 robot36 同时听同一个音源能出图（有雪花），
 * droidSDR 却完全不动——说明同步检测在低 SNR 下先崩了，而不是像素值不准。
 *
 * 判定同步用的是 1200 Hz 窄带能量占宽带能量的比例，与幅度无关；
 * 换回"瞬时频率 < 1340 Hz"这种判据，10 dB 以下基本一行都出不来。
 */
class SstvSnrTest {

    private companion object {
        const val RATE = 48_000
    }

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

    private class R(val rows: Int, val err: Double)

    /** 加白噪声后解 20 秒，返回解出的行数和亮度误差。 */
    private fun decodeAtSnr(mode: SstvMode, snrDb: Double, seconds: Int = 20): R {
        // 4 段不同的噪声种子，避免"碰巧好/碰巧坏"
        var totalRows = 0
        var totalErr = 0.0
        var runs = 0
        for (seed in intArrayOf(11, 22, 33, 44)) {
            // 编码器必须在循环里重建：它是有状态的流，读完就没了
            val enc = SstvEncoder(mode, pattern(mode.width, mode.height), RATE)
            // 走"正常接收"那条路（靠 VIS 确认模式），不用自动识别硬解，
            // 这样量到的就是同步检测本身的能力
            val dec = SstvDecoder(RATE).apply {
                configure(freeRun = false, autoDetect = false, fallback = mode)
            }
            val rnd = Random(seed)
            // 信号是 0.85 幅度的正弦 → 功率 0.85²/2；按 SNR 推噪声标准差
            val sigma = 0.85 / sqrt(2.0) / Math.pow(10.0, snrDb / 20.0)
            val buf = FloatArray(4096)
            val noisy = FloatArray(4096)
            var fed = 0
            while (fed < seconds * RATE) {
                val n = enc.read(buf, buf.size)
                if (n <= 0) break
                for (i in 0 until n) {
                    val u1 = rnd.nextDouble().coerceAtLeast(1e-12)
                    val u2 = rnd.nextDouble()
                    noisy[i] = buf[i] + (sigma * sqrt(-2.0 * Math.log(u1)) * Math.cos(2 * PI * u2)).toFloat()
                }
                dec.feed(noisy, n)
                fed += n
            }
            dec.flush()
            val img = dec.image
            totalRows += dec.rowsDone
            println("   [$snrDb dB] rows=${dec.rowsDone} starts=${dec.imageStarts} pulses=${dec.syncPulses} early=${dec.syncDroppedEarly}")
            if (img != null && dec.rowsDone > 0) {
                var sum = 0.0
                var cnt = 0
                for (y in 0 until minOf(dec.rowsDone, mode.height)) {
                    for (x in 0 until mode.width) {
                        val a = pattern(mode.width, mode.height).argb[y * mode.width + x]
                        sum += abs(SstvImage.luma(a) - SstvImage.luma(img.argb[y * mode.width + x]))
                        cnt++
                    }
                }
                totalErr += if (cnt > 0) sum / cnt else 0.0
            }
            runs++
        }
        return R(totalRows / runs, if (runs > 0) totalErr / runs else 999.0)
    }

    @Test
    fun decodeStillWorksAtLowSnr() {
        val modes = listOf(SstvMode.ROBOT_36, SstvMode.MARTIN_M1, SstvMode.PD_120)
        println("模式             SNR  平均行数  亮度误差")
        var worstRows = Int.MAX_VALUE
        for (m in modes) {
            // 20 秒能解多少行（受行长限制）
            val full = (20_000 / m.lineMs).toInt().coerceAtMost(m.height)
            for (snr in doubleArrayOf(30.0, 20.0, 15.0, 12.0, 10.0, 8.0)) {
                val r = decodeAtSnr(m, snr)
                println("%-14s %5.0f  %6d  %8.2f".format(m.label, snr, r.rows, r.err))
                if (snr >= 12.0) {
                    // 12 dB 以上必须基本解得出来（允许丢两成行）
                    assert(r.rows >= (full * 0.8).toInt()) {
                        "${m.label} 在 $snr dB 只解出 ${r.rows}/$full 行"
                    }
                }
                if (snr >= 15.0) worstRows = minOf(worstRows, r.rows)
            }
        }
        assert(worstRows > 0)
    }
}
