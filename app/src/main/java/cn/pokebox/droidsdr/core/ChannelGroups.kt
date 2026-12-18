package cn.pokebox.droidsdr.core

import cn.pokebox.droidsdr.core.i18n.tr

import kotlin.math.abs

/**
 * 通道分组：一组通道的完整快照 + 名字。
 *
 * 用途是把"FM 收音机组"和"对讲机组"这类不同频段的通道配置各存一份，切换分组等于
 * 一次性换掉整套通道（频点、解调、带宽、静噪、音量……），不用逐条改频率。
 *
 * 快照复用 [SavedVfo]——与启动恢复是同一套字段，避免出现"分组存的东西比启动恢复少"
 * 这种只有切组才暴露的问题。
 */
data class ChannelGroup(
    val id: String,
    val name: String,
    val vfos: List<SavedVfo>,
    /** 保存时选中的那条在 [vfos] 里的下标；应用分组时用它决定先落在哪条通道。 */
    val selectedIndex: Int = 0,
    /**
     * 保存时的可视范围中心（Hz）。null = 这组是很早以前存的，没这项。
     *
     * 为什么要存：同一个信号在不同中心频率下，LO 泄漏、镜像、模拟滤波器的滚降
     * 落点都不一样，邻道干扰也就不一样。只把通道频点搬回去、中心不还原，
     * 听起来可能和当初差很多。
     */
    val viewCenterHz: Long? = null,
    /**
     * 保存时的可视跨度（Hz）。仅作参考：换设备后采样率更窄就夹小，夹不了就不管。
     */
    val viewSpanHz: Long? = null,
    /**
     * 保存时的硬件中心（Hz）。
     *
     * 与 [viewCenterHz] 分开存：视图可以在采样带内平移（那时两者不等），
     * 而真正决定滤波器与镜像的是硬件 LO。旧分组没有这项，为 null。
     */
    val hwCenterHz: Long? = null
) {
    /** 分组内最低/最高频率（Hz）。空组返回 null。 */
    val range: LongRange?
        get() = if (vfos.isEmpty()) null else vfos.minOf { it.freqHz }..vfos.maxOf { it.freqHz }

    /**
     * 一行摘要，给分组列表用：`5 通道 · 88.1–107.9 MHz`。
     *
     * 单通道时只显示频率，避免"1 通道 · 105.8–105.8"这种重复。
     */
    fun summary(): String = channelSetSummary(vfos.map { it.freqHz })

    /**
     * 当前这组通道是否还和本分组保存时一致。
     *
     * 只比"会影响听感"的那几项（频点、解调、带宽、静噪、音量、静音）：
     * 逐字段比 [SavedVfo] 会把电平、RDS 文本这类瞬时量也算进去，永远对不上。
     * 用途是让界面上的"当前分组"标记不撒谎——用户删了一条通道之后，
     * 那个分组就已经不是当前状态了。
     */
    fun matches(current: List<VfoState>): Boolean {
        if (current.size != vfos.size) return false
        return vfos.indices.all { i ->
            val a = vfos[i]
            val b = current[i]
            a.freqHz == b.freqHz &&
                a.modeId == b.mode.id &&
                a.bandwidthHz == b.bandwidthHz &&
                a.muted == b.muted &&
                a.volume == b.volume &&
                a.rfSquelchDb == b.rfSquelchDb &&
                a.squelchMode == b.squelchMode &&
                a.ctcssTone == b.ctcssTone
        }
    }
}

/**
 * 当前**可视范围**（[ViewState.startHz]–[ViewState.endHz]）内的通道。
 *
 * 端点算"在画面内"：正好压在频谱左右边缘的通道是画得出来的，用户看得见，
 * 就不该在建临时组时被悄悄移走。
 *
 * 抽成纯函数是为了能单测边界；控制器与界面用的是同一个判定，
 * 免得按钮上写着"3 通道"、点下去却只留下 2 条。
 */
fun vfosInView(vfos: List<VfoState>, view: ViewState): List<VfoState> =
    vfos.filter { it.freqHz in view.startHz..view.endHz }

/**
 * 还原保存时的硬件中心（LO）。
 *
 * 只有在**这一组通道都还落在采样带内**时才采用保存值：否则"一模一样"的结果是
 * 整组静音——换了带宽更窄的设备、或者当初是在别的中心频率上听的，都会这样。
 * 还原不了（或旧分组没有这项）就用 [fallbackHz]。
 */
fun restoredHwCenter(
    savedHwCenterHz: Long?,
    freqsHz: List<Long>,
    sampleRate: Int,
    fallbackHz: Long
): Long {
    if (savedHwCenterHz == null) return fallbackHz
    val half = sampleRate / 2L
    return if (freqsHz.all { abs(it - savedHwCenterHz) <= half }) savedHwCenterHz else fallbackHz
}

/**
 * 还原保存时的视图窗口。
 *
 * - 跨度：夹到本机有效采样率——换设备后带宽更窄就夹小，没有这一项就铺满整段带宽；
 * - 中心：夹进「硬件中心 ± (带宽/2 − 跨度/2)」，否则会显示一段没有数据的区域。
 */
fun restoredView(
    savedCenterHz: Long?,
    savedSpanHz: Long?,
    hwCenterHz: Long,
    sampleRate: Int
): ViewState {
    val span = savedSpanHz?.let { clampSpan(it, sampleRate) } ?: sampleRate.toLong()
    val room = (sampleRate / 2L - span / 2).coerceAtLeast(0L)
    val center = savedCenterHz?.let { clampHz(it, hwCenterHz - room, hwCenterHz + room) } ?: hwCenterHz
    return ViewState(centerHz = center, spanHz = span)
}

/**
 * 一组通道的摘要。分组列表与"当前通道"提示共用同一口径，
 * 否则同一个数字在弹层里会出现两种写法。
 */
fun channelSetSummary(freqs: List<Long>): String {
    if (freqs.isEmpty()) return tr("空分组")
    val lo = freqs.min()
    val hi = freqs.max()
    val a = FreqFormat.compact(lo, 3).removeSuffix(" MHz")
    return if (freqs.size <= 1) "$a MHz" else {
        val b = FreqFormat.compact(hi, 3).removeSuffix(" MHz")
        tr("{n} 通道 · {a}–{b} MHz", "n" to freqs.size, "a" to a, "b" to b)
    }
}

/**
 * 分组的持久化编码。
 *
 * 一个分组一行，行内用 `\u0002` 分成七段：id、名字、选中下标、通道快照、
 * 可视中心、可视跨度、硬件中心；通道快照本身是 `encodeVfos` 的多行文本，
 * 行内的换行替换成 `\u0003` 再存。后三段是后加的，旧行只有四段，
 * 解析时缺失就记 null（当作"不还原视图"）。
 *
 * 用控制字符而不是 JSON：与通道快照、书签保持同一套朴素格式，解析失败时
 * 最多丢一个分组，不会整份配置读不出来。
 */
object ChannelGroupsCodec {

    private const val FIELD = '\u0002'
    private const val NL = '\u0003'

    fun encode(groups: List<ChannelGroup>): String = groups.joinToString("\n") { g ->
        listOf(
            g.id,
            // 名字里绝不能留分隔符，否则解析时会被切成两段
            g.name.replace(FIELD.toString(), "").replace(NL.toString(), "").replace("\n", " "),
            g.selectedIndex.toString(),
            encodeVfos(g.vfos).replace("\n", NL.toString()),
            g.viewCenterHz?.toString().orEmpty(),
            g.viewSpanHz?.toString().orEmpty(),
            g.hwCenterHz?.toString().orEmpty()
        ).joinToString(FIELD.toString())
    }

    fun decode(text: String): List<ChannelGroup> {
        if (text.isBlank()) return emptyList()
        return text.lineSequence().mapNotNull { line ->
            if (line.isBlank()) return@mapNotNull null
            val p = line.split(FIELD)
            if (p.size < 4) return@mapNotNull null
            val id = p[0].ifBlank { return@mapNotNull null }
            val name = p[1].ifBlank { tr("未命名") }
            val idx = p[2].toIntOrNull() ?: 0
            val vfos = decodeVfos(p[3].replace(NL, '\n'))
            ChannelGroup(
                id = id,
                name = name,
                vfos = vfos,
                selectedIndex = idx,
                viewCenterHz = p.getOrNull(4)?.toLongOrNull(),
                viewSpanHz = p.getOrNull(5)?.toLongOrNull(),
                hwCenterHz = p.getOrNull(6)?.toLongOrNull()
            )
        }.toList()
    }
}
