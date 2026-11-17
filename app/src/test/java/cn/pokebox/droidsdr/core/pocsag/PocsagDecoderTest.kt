package cn.pokebox.droidsdr.core.pocsag

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset

/**
 * 用合成信号验证解码链路：自己按 POCSAG 规则拼码字、做 FSK 调制，再喂给解码器。
 *
 * 全部报文均为虚拟示例，不依赖真实空中信号——这是覆盖 BCH 纠错与位同步的可靠办法。
 *
 * 编码侧必须按**字符低位先行**打包：通用 POCSAG 发送约定（示例频率 98.800 MHz），
 * 按高位先行打包虽然自己解得开，却和约定格式不一致。
 */
class PocsagDecoderTest {

    private val sampleRate = 48000

    // ---------------------------------------------------------------- 编码侧

    /** BCH(31,21) + 偶校验，把 21 位信息补成一个完整码字。 */
    private fun codeword(info21: Int): Int {
        var rem = (info21 and 0x1FFFFF) shl 10
        for (i in 30 downTo 10) {
            if ((rem ushr i) and 1 == 1) { rem = rem xor (0x769 shl (i - 10)) }
        }
        var w = (info21 shl 11) or ((rem and 0x3FF) shl 1)
        var ones = 0
        for (i in 1..31) { if ((w ushr i) and 1 == 1) { ones++ } }
        if (ones and 1 == 1) { w = w or 1 }
        return w
    }

    private fun addressWord(addr: Int, func: Int): Int = codeword(((addr and 0x3FFFF) shl 2) or (func and 0x3))

    private fun messageWord(data20: Int): Int = codeword((1 shl 20) or (data20 and 0xFFFFF))

    /** 把一串码字拼成位流：前导 + 同步 + 一个 batch（不足补 IDLE）。 */
    private fun toBits(words: List<Int>): IntArray {
        val bits = ArrayList<Int>(1024)
        repeat(576) { bits.add(it and 1) }              // 前导 1010…
        fun emit(w: Int) { for (i in 31 downTo 0) { bits.add((w ushr i) and 1) } }
        emit(PocsagDecoder.SYNC)
        for (i in 0 until 16) { emit(words.getOrElse(i) { PocsagDecoder.IDLE }) }
        return bits.toIntArray()
    }

    /** NRZ → FSK 鉴频器输出：bit0 为 +，bit1 为 −（POCSAG 规定的极性）。 */
    private fun modulate(bits: IntArray, baud: Int, amp: Int = 9000): ShortArray {
        val sps = sampleRate.toDouble() / baud
        val total = (bits.size * sps).toInt()
        val out = ShortArray(total * 2)
        for (i in out.indices) { out[i] = 0 }
        for (k in bits.indices) {
            val v = if (bits[k] == 0) amp else -amp
            val start = (k * sps).toInt()
            val end = minOf(total, ((k + 1) * sps).toInt())
            for (s in start until end) {
                out[2 * s] = v.toShort()
                out[2 * s + 1] = v.toShort()
            }
        }
        return out
    }

    /** 按字符低位先行，把 20 bit 数据段打成码字载荷。 */
    private fun packChars(chars: String): Int {
        var data = 0
        chars.take(5).forEachIndexed { g, ch ->
            val v = Character.digit(ch, 16)
            val top = 19 - g * 4
            for (b in 0 until 4) {
                data = data or (((v ushr b) and 1) shl (top - b))
            }
        }
        return data
    }

    /** 数字寻呼载荷：每 5 个字符一个码字，尾部补空格(0xC)。 */
    private fun numericWords(text: String): List<Int> =
        text.chunked(5).map { messageWord(packChars(it.padEnd(5, 'C'))) }

    /** 7 bit ASCII，字符之间同样低位先行。 */
    private fun asciiWords(text: String): List<Int> {
        val bits = ArrayList<Int>()
        for (ch in text) {
            for (b in 0 until 7) { bits.add((ch.code ushr b) and 1) }
        }
        while (bits.size % 20 != 0) { bits.add(0) }
        return bits.chunked(20).map { chunk -> chunk.fold(0) { acc, b -> (acc shl 1) or b } }
            .map { messageWord(it) }
    }

    private fun decode(samples: ShortArray): List<PocsagMessage> {
        val d = PocsagDecoder(sampleRate)
        val out = mutableListOf<PocsagMessage>()
        var i = 0
        val chunk = 1024
        while (i < samples.size / 2) {
            val n = minOf(chunk, samples.size / 2 - i)
            val slice = ShortArray(n * 2)
            System.arraycopy(samples, i * 2, slice, 0, n * 2)
            d.feed(slice, n, out)
            i += n
        }
        // 解码在"静音满 120 ms"时才触发，这里按块喂够（2048 帧 ≈ 43 ms）
        val silence = ShortArray(4096)
        repeat(5) { d.feed(silence, 2048, out) }
        return out
    }

    // ---------------------------------------------------------------- 用例

    @Test
    fun decodesNumericPager() {
        val addr = 1234560
        val words = mutableListOf(addressWord(addr shr 3, 0))
        words += numericWords("8881234")

        val msgs = decode(modulate(toBits(words), 1200))
        assertEquals(1, msgs.size)
        assertEquals(addr, msgs[0].address)
        assertTrue(msgs[0].numeric)
        assertTrue("解出的内容：${msgs[0].text}", msgs[0].text.contains("8881234"))
    }

    @Test
    fun decodesAlphanumericPager() {
        // 21 位寻呼号 = 18 位地址 + 3 位帧号；这里选一个帧号为 0 的
        val addr = 1234560
        val words = mutableListOf(addressWord(addr shr 3, 1))
        words += asciiWords("HELLO POCSAG")

        val msgs = decode(modulate(toBits(words), 1200))
        assertEquals(1, msgs.size)
        assertEquals(addr, msgs[0].address)
        assertEquals(false, msgs[0].numeric)
        assertEquals("HELLO POCSAG", msgs[0].text.trim())
    }

    @Test
    fun decodesAt512And2400() {
        val addr = 1000000
        for (baud in intArrayOf(512, 2400)) {
            val words = mutableListOf(addressWord(addr shr 3, 0))
            words += asciiWords("TEST$baud")
            val msgs = decode(modulate(toBits(words), baud))
            assertTrue("$baud bps 没解出来", msgs.isNotEmpty())
            assertEquals(addr, msgs[0].address)
            assertEquals("TEST$baud", msgs[0].text.trim())
        }
    }

    @Test
    fun correctsUpToTwoBitErrors() {
        val addr = 1200000
        val words = mutableListOf(addressWord(addr shr 3, 0))
        words += asciiWords("RAILWAY")
        // 给第三个码字故意翻两位
        if (words.size > 2) { words[2] = words[2] xor (1 shl 17) xor (1 shl 6) }

        val msgs = decode(modulate(toBits(words), 1200))
        assertTrue(msgs.isNotEmpty())
        assertTrue("纠错后内容应完整：${msgs[0].text}", msgs[0].text.contains("RAILWAY"))
    }

    // ------------------------------------------------------- 虚拟示例报文

    /**
     * 按 MSB 看是这些值，按字符低位先行还原后应是 `DDDDD CDDDC DDDDD`，
     * 即「车次/速度/公里标均未上报」。
     */
    @Test
    fun normalizesCharacterBitOrder() {
        val d = PocsagDecoder(sampleRate)
        assertEquals("DDDDD", d.logicalChars(0xBBBBB))
        assertEquals("CDDDC", d.logicalChars(0x3BBB3))
    }

    /** 虚拟示例：列车运行信息（1234000），三段均为未上报。 */
    @Test
    fun parsesUnknownNoticeFromVirtualSample() {
        val info = RailwayLbj.parse(1234000, "DDDDDCDDDCDDDDD", "----- --- -----")
        assertTrue(info != null)
        val f = info!!.fields.toMap()
        assertEquals("未知（未上报）", f["车次"])
        assertEquals("未知（未上报）", f["速度"])
        assertEquals("未知（未上报）", f["公里标"])
    }

    /** 虚拟示例：列车运行信息，车次 11101、速度 123 km/h、公里标 K1188+200。 */
    @Test
    fun parsesNotice() {
        val info = RailwayLbj.parse(1234000, "", "11101 123 11882")
        assertTrue(info != null)
        val f = info!!.fields.toMap()
        assertEquals("11101", f["车次"])
        assertEquals("123 km/h", f["速度"])
        assertEquals("K1188+200 (1188.2 km)", f["公里标"])
    }

    /** 虚拟示例：完整 50 字符扩展报文（1234002），线路与经纬度均为虚构值。 */
    @Test
    fun parsesVirtualExtendedMessage() {
        // 等级 D + 未知类型机车 400-0309 + 无端别 + 虚拟线路 + 虚拟经纬度
        val hex = "2044" +
            "40000309" +
            "30" +
            "D0E9C4E2CFDFC2B7" +
            "100101000" +
            "20202000" +
            "000"
        val info = RailwayLbj.parse(1234002, hex)
        assertTrue(info != null)
        val f = info!!.fields.toMap()
        assertEquals("D", f["列车等级"])
        assertEquals("未知(400)-0309", f["机车"])
        assertEquals("无端别", f["端别"])
        assertEquals("虚拟线路", f["线路"])
        assertEquals("100°10.1000′ E", f["经度"])
        assertEquals("20°20.2000′ N", f["纬度"])
        assertNull(f["状态"])
    }

    /** 虚拟示例：截断的扩展报文只够机车与端别，其余标注报文不完整。 */
    @Test
    fun parsesTruncatedVirtualExtendedMessage() {
        val info = RailwayLbj.parse(1234002, "20204000012830")
        assertTrue(info != null)
        val f = info!!.fields.toMap()
        assertEquals("未知(400)-0128", f["机车"])
        assertEquals("无端别", f["端别"])
        assertEquals("报文不完整", f["状态"])
    }

    /** 五位车次按内置示例编号段给类别（55198 落在试运转段）。 */
    @Test
    fun classifiesFiveDigitTrainNo() {
        val info = RailwayLbj.parse(1234000, "", "55198 103   390")
        assertTrue(info != null)
        val f = info!!.fields.toMap()
        assertEquals("55198", f["车次"])
        assertEquals("试运转普通客、货列车", f["车次类别"])
        assertEquals("103 km/h", f["速度"])
        assertEquals("K39+000 (39.0 km)", f["公里标"])
    }

    @Test
    fun parsesConstructedExtendedMessage() {
        // 1234002：等级 + 机车 + 端别 + 线路(GB2312) + 经纬度 + 000（全部为虚拟示例）
        val route = "虚拟线路"
        val routeBytes = route.toByteArray(Charset.forName("GB2312")).joinToString("") {
            String.format("%02X", it.toInt() and 0xFF)
        }
        var hex = ""
        hex += "204B"                         // 列车等级：0x4B = 'K'
        hex += "400" + "0" + "0094"           // 未知类型机车 400-0094
        hex += "31"                           // A 端
        hex += routeBytes.padEnd(16, '0')     // 4 个汉字
        hex += "100101000"                    // 经度 100°10.1000
        hex += "20202000"                     // 纬度 20°20.2000
        hex += "000"

        val info = RailwayLbj.parse(1234002, hex)
        assertTrue(info != null)
        val f = info!!.fields.toMap()
        assertEquals("K", f["列车等级"])
        assertEquals("未知(400)-0094", f["机车"])
        assertEquals("A 端", f["端别"])
        assertEquals(route, f["线路"])
        assertEquals("100°10.1000′ E", f["经度"])
        assertEquals("20°20.2000′ N", f["纬度"])
    }
}
