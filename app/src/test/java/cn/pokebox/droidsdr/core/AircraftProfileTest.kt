package cn.pokebox.droidsdr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 航司 / 机型大类 / 淡出曲线的纯逻辑。
 *
 * 这三块都直接影响"看起来对不对"：航司认错比不显示更糟，机型分错会因为图标形状
 * 误导判断，淡出曲线错了会让目标提前消失或迟迟不退。
 */
class AircraftProfileTest {

    // ---------------------------------------------------------------- 航司

    @Test
    fun `呼号前三位映射到航司`() {
        assertEquals("中国国际航空", AircraftTypes.airlineOf("CCA1234"))
        assertEquals("中国南方航空", AircraftTypes.airlineOf("CSN3556"))
        assertEquals("国泰航空", AircraftTypes.airlineOf("CPA390"))
        assertEquals("联邦快递", AircraftTypes.airlineOf("FDX9021"))
    }

    @Test
    fun `呼号小写与前后空格也能解析`() {
        assertEquals("中国东方航空", AircraftTypes.airlineOf(" ces512 ").let { it })
        assertEquals("中国东方航空", AircraftTypes.airlineOf("ces512"))
    }

    /**
     * 表里没有的前缀不猜：返回 null，界面显示原始的三字码。
     *
     * QQQ 在 ICAO Doc 8585 里确实没有分配，所以这条断言与离线库是否加载无关。
     */
    @Test
    fun `未收录的航司返回 null`() {
        assertNull(AircraftTypes.airlineOf("QQQ123"))
        assertNull(AircraftTypes.airlineOf("CCA"))      // 太短，不像完整呼号
        assertNull(AircraftTypes.airlineOf("12 345"))
        assertNull(AircraftTypes.airlineOf(null))
    }

    // ---------------------------------------------------------------- 机型

    @Test
    fun `机型代码归到正确的图标大类`() {
        assertEquals(AircraftClass.NARROW, AircraftTypes.classOf("B738"))
        assertEquals(AircraftClass.NARROW, AircraftTypes.classOf("A320"))
        // A318/A319 与 A310 都以 A31 开头，不能把窄体误判成宽体
        assertEquals(AircraftClass.NARROW, AircraftTypes.classOf("A319"))
        assertEquals(AircraftClass.WIDE, AircraftTypes.classOf("A310"))
        assertEquals(AircraftClass.WIDE, AircraftTypes.classOf("B77W"))
        assertEquals(AircraftClass.FOUR_ENGINE, AircraftTypes.classOf("B744"))
        assertEquals(AircraftClass.FOUR_ENGINE, AircraftTypes.classOf("A388"))
        assertEquals(AircraftClass.TURBOPROP, AircraftTypes.classOf("AT76"))
        assertEquals(AircraftClass.HELICOPTER, AircraftTypes.classOf("R44"))
        assertEquals(AircraftClass.LIGHT, AircraftTypes.classOf("C172"))
    }

    @Test
    fun `机型未知或占位值不归类`() {
        assertNull(AircraftTypes.classOf(null))
        assertNull(AircraftTypes.classOf(""))
        assertNull(AircraftTypes.classOf("00"))
        assertNull(AircraftTypes.classOf("ZZZZ"))
    }

    @Test
    fun `机型家族中文名`() {
        assertEquals("波音 737", AircraftTypes.familyOf("B738"))
        assertEquals("空客 A320 系列", AircraftTypes.familyOf("A320NEO".take(4)))
        assertEquals("空客 A350", AircraftTypes.familyOf("A359"))
        // 直升机的中文厂商名，否则详情卡只有一串英文
        assertEquals("空客 H145 / EC145", AircraftTypes.familyOf("EC45"))
        assertEquals("莱昂纳多 AW139", AircraftTypes.familyOf("A139"))
        assertNull(AircraftTypes.familyOf("ZZZZ"))
    }

    // ---------------------------------------------------------------- 类别

    @Test
    fun `ADS-B 类别编号按四组类别集解码`() {
        assertEquals(31, EmitterCategory.code(4, 7))     // A7 旋翼机
        assertEquals(29, EmitterCategory.code(4, 5))     // A5 重型
        assertEquals(17, EmitterCategory.code(3, 1))     // B1 滑翔机
        assertEquals(9, EmitterCategory.code(2, 1))      // C1 地面应急车辆
        assertEquals(0, EmitterCategory.code(4, 0))      // 未申报

        assertEquals("A7", EmitterCategory.codeLabel(31))
        assertEquals("A7 旋翼机（直升机）", listOfNotNull(
            EmitterCategory.codeLabel(31), EmitterCategory.label(31)
        ).joinToString(" "))
    }

    @Test
    fun `类别决定图标形状与类型说明`() {
        // 直升机：库里查得到机型，图标按旋翼机
        val heli = Aircraft(icao = "7820DF", callsign = "CHC99", typeCode = "EC45", emitterCat = 31)
        assertEquals(AircraftClass.HELICOPTER, heli.iconClass)
        assertEquals("直升机", heli.kindLabel)

        // 飞机自己申报了旋翼机，就按旋翼机画 —— 类别比机型库的前缀推断更可靠
        val odd = Aircraft(icao = "780001", typeCode = "B738", emitterCat = 31)
        assertEquals(AircraftClass.HELICOPTER, odd.iconClass)

        // 没有类别、机型库也没有：图标退化成通用固定翼，不再画成红点
        val unknown = Aircraft(icao = "151F4F")
        assertNull(unknown.iconClass)
        assertEquals("未识别", unknown.kindLabel)
    }

    /**
     * 呼号是注册号时不能按前三位查三字码。
     *
     * M-SUNY（马恩岛注册）的前三位 MSU 在 Doc 8585 里是莱索托的 Maluti Sky，
     * 照查会把一架公务机标成非洲航司。
     */
    @Test
    fun `呼号即注册号时不查航司`() {
        assertEquals("M-SUNY", AircraftTypes.registrationOf("M-SUNY"))
        assertNull(AircraftTypes.airlineInfoOf("MSUNY"))
        assertEquals("—", AircraftTypes.airlineLabel(Aircraft(icao = "424B26", callsign = "MSUNY")))

        // 中国 B-xxxx、美国 N 号同样按注册号处理
        assertEquals("B72FP", AircraftTypes.registrationOf("B72FP"))
        assertNull(AircraftTypes.airlineInfoOf("B72FP"))
        assertEquals("N500XX", AircraftTypes.registrationOf("N500XX"))

        // 真正的航司呼号不受影响（都带航班号）
        assertNull(AircraftTypes.registrationOf("CCA1234"))
        assertEquals("中国国际航空", AircraftTypes.airlineOf("CCA1234"))
        assertNull(AircraftTypes.registrationOf("CHC99"))
    }

    /** 公务机的型号代码要能翻成中文名，否则详情卡只有一串英文。 */
    @Test
    fun `公务机家族中文名`() {
        assertEquals("达索猎鹰 7X", AircraftTypes.familyOf("FA7X"))
        assertEquals("湾流", AircraftTypes.familyOf("GLF6"))
        assertEquals("庞巴迪挑战者", AircraftTypes.familyOf("CL35"))
    }

    // ---------------------------------------------------------------- 淡出

    private fun aircraft(lastSeen: Long) = Aircraft(icao = "780ABC", lastSeenMs = lastSeen)

    @Test
    fun `失联十秒内保持完全显示`() {
        val a = aircraft(1_000L)
        assertEquals(1f, a.fadeAlpha(1_000L), 1e-4f)
        assertEquals(1f, a.fadeAlpha(1_000L + 5_000L), 1e-4f)
        assertEquals(1f, a.fadeAlpha(1_000L + FADE_START_MS), 1e-4f)
    }

    @Test
    fun `十秒之后线性淡出`() {
        val a = aircraft(0L)
        val mid = (FADE_START_MS + FADE_END_MS) / 2           // 35 s
        assertEquals(0.5f, a.fadeAlpha(mid), 1e-3f)
        assertEquals(1f - 0.2f, a.fadeAlpha(FADE_START_MS + (FADE_END_MS - FADE_START_MS) / 5), 1e-3f)
    }

    @Test
    fun `满一分钟后完全透明且不会为负`() {
        val a = aircraft(0L)
        assertEquals(0f, a.fadeAlpha(FADE_END_MS), 1e-4f)
        assertEquals(0f, a.fadeAlpha(FADE_END_MS + 30_000L), 1e-4f)
    }

    /**
     * 时钟回拨（重启、NTP 校时）时不能把目标判成过期。
     *
     * 这条同时兜住"误用墙钟算 age"：墙钟与 elapsedRealtime 混用时 age 会是个巨大的
     * 正数而不是负数，界面上表现为整层目标消失 —— 那种情况只能靠调用方统一时钟避免，
     * 这里至少保证反向跳变不会误杀。
     */
    @Test
    fun `时钟回拨时不判过期`() {
        val a = aircraft(100_000L)
        assertEquals(1f, a.fadeAlpha(90_000L), 1e-4f)
    }

    /** 重新收到报文（lastSeenMs 刷新）就应该立刻恢复不透明。 */
    @Test
    fun `重新捕获后立即恢复`() {
        val stale = aircraft(0L)
        assertEquals(0f, stale.fadeAlpha(FADE_END_MS), 1e-4f)
        val back = stale.copy(lastSeenMs = FADE_END_MS)
        assertEquals(1f, back.fadeAlpha(FADE_END_MS), 1e-4f)
    }
}
