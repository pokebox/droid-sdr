package cn.pokebox.droidsdr.core.sstv

import org.junit.Test
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * 量本机解调链在**有噪声**时的行间隔抖动。
 *
 * [SstvModeEstimator] 的方差门限要对着这个量来定：robot36 的门限是标准差 0.5 ms
 * （`maximum_variance = (0.0005*rate)²`），那是因为它的同步后沿来自一个专门的
 * 4 ms 控制通道滤波器，稳得多。我们量的是数据通道的频率估计，抖一点是正常的，
 * 照抄那个阈值会永远锁不上——Robot 36 的行长只有 150 ms。
 */
class SstvJitterCalibrationTest {

    private val rate = 48_000

    private fun measure(mode: SstvMode, snrDb: Double, seconds: Int): Triple<Int, Double, Double> {
        val enc = SstvEncoder(mode, SstvImage(mode.width, mode.height), rate)
        val total = seconds * rate
        val audio = FloatArray(total)
        val chunk = FloatArray(8192)
        var off = 0
        while (off < total) {
            val n = enc.read(chunk, minOf(chunk.size, total - off))
            if (n <= 0) break
            System.arraycopy(chunk, 0, audio, off, n)
            off += n
        }
        // 信号幅度 0.85 → 功率 0.36；按 SNR 叠高斯白噪声
        val rnd = Random(7)
        val sigma = 0.85 / Math.pow(10.0, snrDb / 20.0)
        for (i in audio.indices) {
            // Box-Muller
            val u1 = rnd.nextDouble().coerceAtLeast(1e-12)
            val u2 = rnd.nextDouble()
            audio[i] += (sigma * sqrt(-2.0 * Math.log(u1)) * Math.cos(2 * Math.PI * u2)).toFloat()
        }

        val gaps = ArrayList<Double>()
        var lastPos = -1L
        val dec = SstvDecoder(rate).apply {
            configure(freeRun = true, autoDetect = true, fallback = mode)
            syncProbe = { _, pos ->
                if (lastPos >= 0) gaps.add((pos - lastPos) * 1000.0 / rate)
                lastPos = pos
            }
        }
        dec.feed(audio, 0, total)
        if (gaps.size < 5) return Triple(gaps.size, 0.0, 0.0)
        // 只统计落在 ±10% 之内的（把明显是漏/多的间隔剔掉，那些本来就是噪声）
        val good = gaps.filter { kotlin.math.abs(it - mode.lineMs) < mode.lineMs * 0.1 }
        if (good.size < 5) return Triple(good.size, 0.0, 0.0)
        val mean = good.average()
        var sq = 0.0
        for (v in good) sq += (v - mean) * (v - mean)
        val std = sqrt(sq / (good.size - 1))
        return Triple(good.size, mean, std)
    }

    @Test
    fun printSyncIntervalJitter() {
        val modes = listOf(SstvMode.ROBOT_36, SstvMode.MARTIN_M1, SstvMode.SCOTTIE_DX, SstvMode.PD_120)
        println("模式           SNR     样本  均值(ms)    标准差(ms)")
        for (m in modes) {
            val seconds = if (m.lineMs > 800) 120 else 20
            for (snr in doubleArrayOf(40.0, 25.0, 15.0, 10.0)) {
                val (n, mean, std) = measure(m, snr, seconds)
                println("%-14s %5.0f dB  %4d  %8.3f  %10.3f".format(m.label, snr, n, mean, std))
            }
        }
    }
}
