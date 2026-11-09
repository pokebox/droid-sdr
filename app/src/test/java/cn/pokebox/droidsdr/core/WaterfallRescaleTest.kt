package cn.pokebox.droidsdr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 历史瀑布必须能跟随 Min/Max 重新映射，而不是只影响新行。
 *
 * SDR++ 用原始 float FFT 重建整张图；droidSDR 存的是 8 bit 灰度，
 * 因此每行额外保存写入时的 floor/ceil，再还原成 dB 后按新量程量化。
 */
class WaterfallRescaleTest {

    private fun byteAt(v: Int): Byte = v.toByte()

    @Test
    fun historicalRow_followsNewRange() {
        val wf = WaterfallBuffer(bins = 3, maxRows = 4)
        // 原量程 -100..-20：0 -> -100 dB，128 -> -60 dB，255 -> -20 dB
        wf.push(byteArrayOf(byteAt(0), byteAt(128), byteAt(255)), -100f, -20f)

        val out = ByteArray(3)
        wf.renderLine(0, group = 1, targetFloorDb = -80f, targetCeilDb = -20f, out = out)

        // -80..-20 下：-100 被压到 0，-59.8 落在 1/3 处（量化后 86），-20 仍是满值
        assertEquals(0, out[0].toInt() and 0xFF)
        assertEquals(86, out[1].toInt() and 0xFF)
        assertEquals(255, out[2].toInt() and 0xFF)
    }

    @Test
    fun historicalRow_unchangedWhenRangeSame() {
        val wf = WaterfallBuffer(bins = 4, maxRows = 2)
        val src = byteArrayOf(byteAt(0), byteAt(64), byteAt(192), byteAt(255))
        wf.push(src, -120f, 0f)
        val out = ByteArray(4)
        wf.renderLine(0, group = 1, targetFloorDb = -120f, targetCeilDb = 0f, out = out)
        assertTrue(src.contentEquals(out))
    }

    @Test
    fun downsamplingKeepsNarrowPeak() {
        val wf = WaterfallBuffer(bins = 8, maxRows = 2)
        // 中间只有一个满幅窄峰，其余都是底噪
        val src = ByteArray(8) { byteAt(0) }
        src[4] = byteAt(255)
        wf.push(src, -100f, -20f)

        val out = ByteArray(2)
        wf.renderLine(0, group = 4, targetFloorDb = -100f, targetCeilDb = -20f, out = out)
        assertEquals(0, out[0].toInt() and 0xFF)
        assertEquals(255, out[1].toInt() and 0xFF)
    }
}
