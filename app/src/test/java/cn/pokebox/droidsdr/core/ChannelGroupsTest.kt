package cn.pokebox.droidsdr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 通道分组的编解码与摘要。
 *
 * 分组是"整套通道"的存档，一旦编码坏掉，用户辛苦调好的频点组合就全丢了，
 * 所以这里覆盖：中文名、组内多条通道、坏的半行数据、以及摘要口径。
 */
class ChannelGroupsTest {

    private fun vfo(hz: Long, mode: String = "WFM", bw: Int = 200_000) = SavedVfo(
        freqHz = hz,
        modeId = mode,
        bandwidthHz = bw,
        volume = 0.7f,
        squelchDb = -120f,
        rfSquelchDb = -100f,
        muted = false,
        deemp = true,
        stepHz = 100_000
    )

    private val fm = ChannelGroup(
        id = "g1",
        name = "FM组",
        vfos = listOf(vfo(88_100_000), vfo(97_500_000), vfo(105_800_000)),
        selectedIndex = 1
    )

    private val walkie = ChannelGroup(
        id = "g2",
        name = "对讲机组",
        vfos = listOf(vfo(435_000_000, "NFM", 12_500), vfo(439_600_000, "NFM", 12_500)),
        selectedIndex = 0
    )

    @Test
    fun `分组可以完整往返`() {
        val text = ChannelGroupsCodec.encode(listOf(fm, walkie))
        val back = ChannelGroupsCodec.decode(text)

        assertEquals(2, back.size)
        assertEquals("FM组", back[0].name)
        assertEquals("对讲机组", back[1].name)
        assertEquals(3, back[0].vfos.size)
        assertEquals(listOf(88_100_000L, 97_500_000L, 105_800_000L), back[0].vfos.map { it.freqHz })
        assertEquals(1, back[0].selectedIndex)
        // 解调模式与带宽必须一起活下来，否则切过去声音就变了
        assertEquals("NFM", back[1].vfos[0].modeId)
        assertEquals(12_500, back[1].vfos[0].bandwidthHz)
    }

    @Test
    fun `名字里的分隔符会被剔除`() {
        val dirty = fm.copy(id = "g3", name = "A\u0002B\u0003C")
        val back = ChannelGroupsCodec.decode(ChannelGroupsCodec.encode(listOf(dirty)))
        assertEquals(1, back.size)
        assertEquals("ABC", back[0].name)
    }

    @Test
    fun `坏行不会拖垮整份配置`() {
        val text = ChannelGroupsCodec.encode(listOf(fm)) + "\n坏掉的一行\n"
        val back = ChannelGroupsCodec.decode(text)
        assertEquals(1, back.size)
        assertEquals("FM组", back[0].name)
    }

    @Test
    fun `空文本解出空列表`() {
        assertTrue(ChannelGroupsCodec.decode("").isEmpty())
        assertTrue(ChannelGroupsCodec.decode("   ").isEmpty())
    }

    @Test
    fun `改过通道后分组就不再是当前`() {
        val g = ChannelGroup("g", "FM组", listOf(vfo(88_100_000), vfo(97_500_000)))
        fun st(hz: Long) = VfoState(
            id = 1, slot = 0, freqHz = hz, mode = DemodMode.WFM, bandwidthHz = 200_000
        )
        // 完全一致 → 还是这一组
        assertTrue(g.matches(listOf(st(88_100_000), st(97_500_000))))
        // 频率动过
        assertTrue(!g.matches(listOf(st(88_100_000), st(97_700_000))))
        // 少了一条通道
        assertTrue(!g.matches(listOf(st(88_100_000))))
    }

    @Test
    fun `摘要按组内最低最高频给出`() {
        assertEquals("3 通道 · 88.100–105.800 MHz", fm.summary())
        assertEquals("435.000 MHz", ChannelGroup("x", "单台", listOf(vfo(435_000_000))).summary())
        assertEquals("空分组", ChannelGroup("x", "空", emptyList()).summary())
        // 当前通道提示与分组摘要同一口径
        assertEquals(fm.summary(), channelSetSummary(fm.vfos.map { it.freqHz }))
    }

    /**
     * 临时分组只保留"画面内"的通道，边界判定必须是**含端点**：
     * 压着频谱左右边缘的通道画得出来，就属于画面内。
     */
    @Test
    fun `可视范围按端点包含`() {
        val view = ViewState(centerHz = 100_000_000, spanHz = 2_000_000)   // 99.000–101.000
        fun st(hz: Long) = VfoState(id = hz.toInt(), slot = 0, freqHz = hz)

        val all = listOf(
            st(98_000_000),      // 画面左外
            st(99_000_000),      // 正好左边界 → 算在画面内
            st(100_500_000),
            st(101_000_000),     // 正好右边界 → 算在画面内
            st(101_000_001),     // 右外
        )
        assertEquals(
            listOf(99_000_000L, 100_500_000L, 101_000_000L),
            vfosInView(all, view).map { it.freqHz }
        )
    }
}
