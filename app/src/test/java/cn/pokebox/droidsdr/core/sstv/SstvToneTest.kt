package cn.pokebox.droidsdr.core.sstv

import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/** 鉴频器的定点标定：给定频率进去，估计值必须对得上。 */
class SstvToneTest {

    private fun tone(freq: Double, rate: Int, n: Int, amp: Double = 0.8): FloatArray =
        FloatArray(n) { (amp * sin(2.0 * PI * freq * it / rate)).toFloat() }

    @Test
    fun tonesMapToTheirFrequency() {
        val rate = 48_000
        for (f in listOf(1100.0, 1200.0, 1300.0, 1500.0, 1900.0, 2300.0)) {
            val dec = SstvDecoder(rate)
            val buf = tone(f, rate, rate / 2)
            dec.feed(buf, buf.size)
            val last = dec.debugFreq((buf.size - 100).toLong())
            println("输入 %.0f Hz → 估计 %.1f Hz".format(f, last))
            org.junit.Assert.assertEquals("$f Hz", f, last.toDouble(), 25.0)
        }
    }

    @Test
    fun stepBetweenTwoTonesIsFollowed() {
        val rate = 48_000
        val dec = SstvDecoder(rate)
        val a = tone(1500.0, rate, rate / 4)
        val b = tone(2300.0, rate, rate / 4)
        dec.feed(a, a.size)
        dec.feed(b, b.size)
        // 跳变后 20 ms 应该已经跟到新频率（滤波群延迟 < 2 ms）
        val f = dec.debugFreq((a.size + b.size - 1000).toLong())
        println("1500→2300 跳变后估计 %.1f Hz".format(f))
        org.junit.Assert.assertEquals(2300.0, f.toDouble(), 40.0)
    }
}
