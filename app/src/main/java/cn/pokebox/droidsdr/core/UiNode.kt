package cn.pokebox.droidsdr.core

/**
 * 插件参数控件树的节点。
 *
 * 这是 Kotlin 侧对 SDR++ `SmGui::DrawList` 的等价物。原生端不认识"插件"，
 * 只认识这些原语，收到什么就渲染什么。
 *
 * [id] 必须由后端给出且跨帧稳定（建议 FNV-1a(模块名/控件路径/序号)）。
 * 用列表下标当 key 会导致布局一变值就串台——这是 ImGui 版本最容易出的问题。
 */
sealed interface UiNode {
    val id: String

    /** 滑杆。[step] 为 0 表示连续值。 */
    data class Slider(
        override val id: String,
        val label: String,
        val value: Float,
        val min: Float,
        val max: Float,
        val step: Float = 0f,
        val format: ValueFormat = ValueFormat.Auto,
        val enabled: Boolean = true,
        val pending: Boolean = false
    ) : UiNode

    /** 整数滑杆，常用于增益档位。 */
    data class IntSlider(
        override val id: String,
        val label: String,
        val value: Int,
        val min: Int,
        val max: Int,
        val unit: String = "",
        val enabled: Boolean = true,
        val pending: Boolean = false
    ) : UiNode

    /** 下拉框。选中项用索引，与 ImGui 的 Combo 语义一致。 */
    data class Combo(
        override val id: String,
        val label: String,
        val items: List<String>,
        val selectedIndex: Int,
        val enabled: Boolean = true,
        val pending: Boolean = false
    ) : UiNode

    data class Checkbox(
        override val id: String,
        val label: String,
        val checked: Boolean,
        val enabled: Boolean = true,
        val pending: Boolean = false
    ) : UiNode

    data class TextInput(
        override val id: String,
        val label: String,
        val text: String,
        val placeholder: String = "",
        val enabled: Boolean = true
    ) : UiNode

    data class Button(
        override val id: String,
        val label: String,
        val enabled: Boolean = true
    ) : UiNode

    /** 只读文本。[emphasis] 用于区分普通说明与错误/警告。 */
    data class Text(
        override val id: String,
        val text: String,
        val emphasis: Emphasis = Emphasis.Normal
    ) : UiNode

    /** 分组。无分组信息时由前端按参数数量自动切分（见 [UiNodeDefaults.autoGroup]）。 */
    data class Group(
        override val id: String,
        val title: String,
        val children: List<UiNode>,
        val collapsible: Boolean = true,
        val initiallyExpanded: Boolean = true
    ) : UiNode

    /** 表格，用于只读的统计信息（如各项损耗）。 */
    data class Table(
        override val id: String,
        val headers: List<String>,
        val rows: List<List<String>>
    ) : UiNode

    enum class Emphasis { Normal, Secondary, Success, Warning, Danger }

    enum class ValueFormat { Auto, Integer, OneDecimal, TwoDecimals, ThreeDecimals, Percent, Db }
}

/** 表单相关的默认策略。对应 UX 规范里"按参数数量分级"的规则。 */
object UiNodeDefaults {

    /** ≤3 个参数用内联展示，超过则折叠。 */
    const val INLINE_THRESHOLD = 3

    /** 超过该值必须折叠分组，否则用户要滚很久才能找到底部的 Apply。 */
    const val COLLAPSE_THRESHOLD = 8

    /**
     * 后端未提供分组时的自动切分：按语义前缀归堆，剩余项按数量均分。
     * 不追求完美，只求"不要把所有参数摊成一列"。
     */
    fun autoGroup(nodes: List<UiNode>, moduleName: String): List<UiNode> {
        if (nodes.size <= INLINE_THRESHOLD) return nodes

        val hardware = mutableListOf<UiNode>()
        val demod = mutableListOf<UiNode>()
        val rest = mutableListOf<UiNode>()

        for (n in nodes) {
            val label = labelOf(n).lowercase()
            when {
                label.containsAny("gain", "rate", "antenna", "bias", "amp", "lna", "vga", "if ") ->
                    hardware += n
                label.containsAny("bandwidth", "squelch", "agc", "snr", "mode", "deemphasis", "filter") ->
                    demod += n
                else -> rest += n
            }
        }

        val out = mutableListOf<UiNode>()
        if (hardware.isNotEmpty()) out += UiNode.Group("$moduleName/hw", "RF", hardware)
        if (demod.isNotEmpty()) out += UiNode.Group("$moduleName/demod", "Demod", demod)
        if (rest.isNotEmpty()) {
            if (rest.size > COLLAPSE_THRESHOLD) {
                rest.chunked(6).forEachIndexed { i, chunk ->
                    out += UiNode.Group(
                        "$moduleName/rest$i",
                        "More ${i + 1}",
                        chunk,
                        initiallyExpanded = i == 0
                    )
                }
            } else {
                out += rest
            }
        }
        return out
    }

    private fun labelOf(n: UiNode): String = when (n) {
        is UiNode.Slider -> n.label
        is UiNode.IntSlider -> n.label
        is UiNode.Combo -> n.label
        is UiNode.Checkbox -> n.label
        is UiNode.TextInput -> n.label
        is UiNode.Button -> n.label
        is UiNode.Text -> n.text
        is UiNode.Group -> n.title
        is UiNode.Table -> n.headers.joinToString(" ")
    }

    private fun String.containsAny(vararg keys: String): Boolean = keys.any { contains(it) }
}

/** 值的显示格式。与 SmGui 的 FormatString 对应。 */
fun formatValue(value: Float, format: UiNode.ValueFormat): String = when (format) {
    UiNode.ValueFormat.Integer -> "%.0f".format(value)
    UiNode.ValueFormat.OneDecimal -> "%.1f".format(value)
    UiNode.ValueFormat.TwoDecimals -> "%.2f".format(value)
    UiNode.ValueFormat.ThreeDecimals -> "%.3f".format(value)
    UiNode.ValueFormat.Percent -> "%.0f%%".format(value * 100f)
    UiNode.ValueFormat.Db -> "%.1f dB".format(value)
    UiNode.ValueFormat.Auto ->
        if (value == value.toInt().toFloat()) "%.0f".format(value) else "%.2f".format(value)
}
