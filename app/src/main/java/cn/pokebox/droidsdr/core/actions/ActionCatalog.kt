package cn.pokebox.droidsdr.core.actions

/**
 * 可映射动作的目录。
 *
 * 这里只描述"有什么动作"，不含执行逻辑（在 [ActionRunner]）与绑定关系
 * （在 [InputBindings]）。三层拆开的原因：输入源会持续增加（蓝牙、键盘、手柄、
 * 以后可能还有 MIDI），动作目录必须独立于任何输入设备存在。
 *
 * [analog] 表示该动作支持摇杆这类连续输入；值为 false 的动作只在按下/越界瞬间触发。
 */
enum class ActionGroup(val label: String) {
    TUNE("调谐"),
    VIEW("视图"),
    CHANNEL("通道"),
    AUDIO("音频"),
    RECORD("录制"),
    MODE("模式"),
}

/**
 * 动作参数的语义。
 *
 * 参数存在**绑定**里而不是动作里：同一个 `tune.pan`，蓝牙键给 0.15/0.6，
 * 摇杆给连续速率，互不影响。
 */
enum class ValueKind {
    /** 无参数，纯触发。 */
    NONE,

    /** 屏宽比例（0–1），用于平移。 */
    RATIO,

    /** 步数（整数），用于步进调谐。 */
    STEP,

    /** 速率（屏宽/秒），用于摇杆连续平移。 */
    RATE,
}

data class ActionSpec(
    val id: String,
    val label: String,
    val group: ActionGroup,
    val valueKind: ValueKind = ValueKind.NONE,
    val analog: Boolean = false,
    /** false = 目录里有、但当前版本还没接线（界面灰显并标注）。 */
    val implemented: Boolean = true,
)

object ActionCatalog {

    val all: List<ActionSpec> = listOf(
        // 调谐：改变的是"听哪里"
        ActionSpec("tune.step", "下一 / 上一频点", ActionGroup.TUNE, ValueKind.STEP, analog = true),
        ActionSpec("tune.pan", "按屏宽平移频率", ActionGroup.TUNE, ValueKind.RATIO, analog = true),
        ActionSpec("tune.band.next", "跳到下一频段", ActionGroup.TUNE),
        ActionSpec("tune.band.prev", "跳到上一频段", ActionGroup.TUNE),

        // 视图：改变的是"看哪里"，通道频率不动
        ActionSpec("view.pan", "移动视图（通道不动）", ActionGroup.VIEW, ValueKind.RATIO, analog = true),
        ActionSpec("view.zoom", "缩放视图（锚定选中通道）", ActionGroup.VIEW, ValueKind.RATE, analog = true),
        ActionSpec("view.reset", "视图复位到全带宽", ActionGroup.VIEW),

        // 通道：改变的是"这一路的参数"
        ActionSpec("channel.freq", "改变通道频率", ActionGroup.CHANNEL, ValueKind.RATIO, analog = true),
        ActionSpec("channel.bw", "改变通道带宽", ActionGroup.CHANNEL, ValueKind.RATE, analog = true),
        ActionSpec("channel.mode.cycle", "循环解调模式", ActionGroup.CHANNEL),
        ActionSpec("channel.step.cycle", "循环步进档位", ActionGroup.CHANNEL),
        ActionSpec("channel.next", "切换到下一通道", ActionGroup.CHANNEL),
        ActionSpec("channel.prev", "切换到上一通道", ActionGroup.CHANNEL),
        ActionSpec("channel.mute.toggle", "静音切换", ActionGroup.CHANNEL),

        // 音频
        ActionSpec("audio.volume.up", "音量 +", ActionGroup.AUDIO, analog = true),
        ActionSpec("audio.volume.down", "音量 −", ActionGroup.AUDIO, analog = true),

        // 录制
        ActionSpec("rec.audio.toggle", "音频录制 开 / 停", ActionGroup.RECORD),

        // 模式
        ActionSpec("mode.scanner.toggle", "扫描 开 / 停", ActionGroup.MODE),
        ActionSpec("mode.adsb.toggle", "ADS-B 开 / 停", ActionGroup.MODE),

        ActionSpec("none", "无动作", ActionGroup.TUNE),
    )

    fun byId(id: String): ActionSpec? = all.firstOrNull { it.id == id }

    fun labelOf(id: String): String = byId(id)?.label ?: id
}
