package cn.pokebox.droidsdr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ADS-B 报文解析测试。
 *
 * 报文全部取自 mode-s.org 的公开教程（真实 ADS-B 广播），因此这些断言是
 * "对着标准答案核对"，不是"对着自己的实现核对"。
 */
class AdsbDecoderTest {

    /** KLM1023 的识别报文。 */
    private val IDENT = "8D4840D6202CC371C32CE0576098"

    /**
     * 直升机识别报文：TC=4、类别 A7（旋翼机）、呼号 CHC99（中信海直）。
     *
     * 这一帧的 DF 头 CA 是 5（应答机能力 Level 2+），与类别无关；类别只在
     * ME 的第 6-8 位，两者不能混用。
     */
    private val HELI_IDENT = "8D7820DF270C80F9E40000C024D3"

    /** 同一架飞机的奇偶位置报文（even / odd）。 */
    private val POS_EVEN = "8D40621D58C382D690C8AC2863A7"
    private val POS_ODD = "8D40621D58C386435CC412692AD6"

    /** 速度报文。 */
    private val VELOCITY = "8D485020994409940838175B284F"

    private fun frame(hex: String) =
        requireNotNull(AdsbDecoder.parseFrame(hex, -50f, false)) { "解析失败: $hex" }

    private fun update(hex: String, t: Long = 1_000L) =
        requireNotNull(AdsbDecoder.decode(frame(hex), t)) { "字段解析失败: $hex" }

    // ---------------------------------------------------------------- 帧头

    @Test
    fun `frame header carries df and icao`() {
        val f = frame(IDENT)
        assertEquals(17, f.df)
        assertEquals("4840D6", f.icao)
        assertEquals(IDENT, f.hex)
    }

    @Test
    fun `non adsb downlink formats are rejected`() {
        // DF4（监视应答）：native 侧不会上报，这里也必须拒绝
        assertNull(AdsbDecoder.parseFrame("2000171806A983", -50f, false))
    }

    // ---------------------------------------------------------------- 识别

    @Test
    fun `identification decodes callsign`() {
        val u = update(IDENT)
        assertEquals("KLM1023", u.callsign)
        assertEquals("4840D6", u.icao)
    }

    @Test
    fun `identification without category leaves it unknown`() {
        // 这帧的类别位是 000（未申报），不能拿 DF 头的 CA=5 顶上
        val u = update(IDENT)
        assertNull(u.category)
        assertEquals(0, u.emitterCat)
    }

    @Test
    fun `rotorcraft category is read from the ME field`() {
        val u = update(HELI_IDENT)
        assertEquals("CHC99", u.callsign)
        assertEquals("7820DF", u.icao)
        assertEquals(31, u.emitterCat)               // A7 = ((4-1)<<3)|7
        assertEquals("A7 旋翼机（直升机）", u.category)
    }

    // ---------------------------------------------------------------- 位置

    @Test
    fun `position decodes barometric altitude`() {
        val u = update(POS_EVEN)
        assertEquals(38000, u.altitudeFt)
        assertNotNull(u.cpr)
        assertTrue("even 帧的 CPR 标志应为 false", u.cpr!!.odd.not())
    }

    @Test
    fun `global cpr produces the documented coordinates`() {
        val e = update(POS_EVEN, 1_000L).cpr!!
        val o = update(POS_ODD, 2_000L).cpr!!

        // 以偶帧为最新：52.25720 / 3.91937
        val even = requireNotNull(AdsbDecoder.decodeGlobalCpr(e, o, preferOdd = false))
        assertEquals(52.25720, even.lat, 1e-4)
        assertEquals(3.91937, even.lon, 1e-4)

        // 奇帧走的是另一套网格（Dlat=360/59、经度分区少一个），纬度可以对着文档核，
        // 经度不硬编码 —— 两条报文若不是同一时刻采的，差个零点零几度是正常的。
        val odd = requireNotNull(AdsbDecoder.decodeGlobalCpr(e, o, preferOdd = true))
        assertEquals(52.26578, odd.lat, 1e-4)
    }

    @Test
    fun `cpr pair older than ten seconds is rejected`() {
        val e = update(POS_EVEN, 1_000L).cpr!!
        val o = update(POS_ODD, 1_000L + AdsbDecoder.CPR_PAIR_MAX_AGE_MS + 1).cpr!!
        assertNull(AdsbDecoder.decodeGlobalCpr(e, o, preferOdd = true))
    }

    @Test
    fun `local cpr agrees with global decode near the reference`() {
        val e = update(POS_EVEN, 1_000L).cpr!!
        val o = update(POS_ODD, 2_000L).cpr!!
        val global = requireNotNull(AdsbDecoder.decodeGlobalCpr(e, o, preferOdd = false))

        // 用相差 30 km 左右的参考点做本地解码，必须落在同一点上
        val local = requireNotNull(AdsbDecoder.decodeLocalCpr(e, global.lat - 0.2, global.lon + 0.3))
        assertEquals(global.lat, local.lat, 1e-3)
        assertEquals(global.lon, local.lon, 1e-3)
    }

    @Test
    fun `cprNL matches the published table`() {
        // 分区边界取自 ICAO 的 NL 表：10.47047 / 14.82817 / 18.18626 各是一次跳变
        assertEquals(59, AdsbDecoder.cprNL(0.0))
        assertEquals(59, AdsbDecoder.cprNL(10.0))
        assertEquals(58, AdsbDecoder.cprNL(10.5))
        assertEquals(57, AdsbDecoder.cprNL(15.0))
        assertEquals(56, AdsbDecoder.cprNL(19.0))
        assertEquals(2, AdsbDecoder.cprNL(87.0))
        assertEquals(1, AdsbDecoder.cprNL(88.0))
        // 南北对称
        assertEquals(AdsbDecoder.cprNL(45.0), AdsbDecoder.cprNL(-45.0))
    }

    // ---------------------------------------------------------------- 高度

    @Test
    fun `altitude uses 25 ft steps when q bit is set`() {
        // POS_EVEN 的高度字段就是 0x0C38：N = 0x618 = 1560 → 1560*25-1000 = 38000
        assertEquals(38000, AdsbDecoder.decodeAltitude(0x0C38))
        // 全零表示"无高度信息"
        assertNull(AdsbDecoder.decodeAltitude(0))
    }

    @Test
    fun `altitude without q bit is reported as unknown`() {
        // Q=0 是 Gillham 码，当前实现不猜值
        assertNull(AdsbDecoder.decodeAltitude(0x0C28))
    }

    // ---------------------------------------------------------------- 速度

    @Test
    fun `velocity decodes ground speed and track`() {
        val u = update(VELOCITY)
        // mode-s.org 示例：159 kt，航迹 182.88°
        assertEquals(159, u.groundSpeedKt)
        assertEquals(182.88f, u.trackDeg!!, 0.5f)
        // 垂直速率 -832 ft/min
        assertEquals(-832, u.verticalRateFpm)
    }

    // ---------------------------------------------------------------- 几何

    @Test
    fun `distance and bearing are sane`() {
        // 北京 → 上海：约 1067 km，方位约 150°
        val d = AdsbDecoder.distanceKm(39.9042, 116.4074, 31.2304, 121.4737)
        assertEquals(1067.0, d, 15.0)
        val b = AdsbDecoder.bearingDeg(39.9042, 116.4074, 31.2304, 121.4737)
        assertEquals(150f, b, 6f)
    }

    @Test
    fun `squawk is decoded to octal digits`() {
        // 7700 是标准的紧急编码：A=7 B=7 C=0 D=0
        // 13 位布局 C1 A1 C2 A2 C4 A4 X B1 D1 B2 D2 B4 D4 → 0101010101010
        assertEquals("7700", AdsbDecoder.decodeSquawk13(0b0_1010_1010_1010))
    }
}
