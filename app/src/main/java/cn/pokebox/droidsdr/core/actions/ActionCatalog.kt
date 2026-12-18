package cn.pokebox.droidsdr.core.actions

import cn.pokebox.droidsdr.core.i18n.tr

/**
 * 可映射动作的目录。
 *
 * 这里只描述"有什么动作"，不含执行逻辑（在 [ActionRunner]）与绑定关系
 * （在 [InputBindings]）。三层拆开的原因：输入源会持续增加（蓝牙、键盘、手柄、
 * 以后可能还有 MIDI），动作目录必须独立于任何输入设备存在。
 *
 * [analog] 表示该动作支持摇杆这类连续输入；值为 false 的动作只在按下/越界瞬间触发。
 */
enum class ActionGroup(val labelKey: String) {
    TUNE("调谐"),
    VIEW("视图"),
    CHANNEL("通道"),
    AUDIO("音频"),
    RECORD("录制"),
    MODE("模式");

    val label: String get() = tr(labelKey)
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
    val labelKey: String,
    val group: ActionGroup,
    val valueKind: ValueKind = ValueKind.NONE,
    val analog: Boolean = false,
    /** false = 目录里有、但当前版本还没接线（界面灰显并标注）。 */
    val implemented: Boolean = true,
) {
    val label: String get() = tr(labelKey)
}

object ActionCatalog {

    /**
     * 方向写在动作 id 里（`.left` / `.right` / `.in` / `.out` / `.up` / `.down`），
     * 不靠参数正负表达。
     *
     * 原因：摇杆一个轴同时有 + 与 − 两个方向，它们是**两套独立操作**
     * （左推右移频率、右推左移频率）。若方向藏在数值符号里，一个轴就只能绑一个动作，
     * 另一半行程永远触不到。按键同理：一个键本来就只该对应一个方向。
     */
    val all: List<ActionSpec> = listOf(
        // 调谐：改变"听哪里"
        ActionSpec("tune.step.next", "下一频点", ActionGroup.TUNE, ValueKind.STEP, analog = true),
        ActionSpec("tune.step.prev", "上一频点", ActionGroup.TUNE, ValueKind.STEP, analog = true),
        ActionSpec("tune.band.next", "跳到下一频段", ActionGroup.TUNE),
        ActionSpec("tune.band.prev", "跳到上一频段", ActionGroup.TUNE),

        // 视图：只改"看哪里"，通道频率不动
        ActionSpec("view.pan.left", "频谱左移", ActionGroup.VIEW, ValueKind.RATIO, analog = true),
        ActionSpec("view.pan.right", "频谱右移", ActionGroup.VIEW, ValueKind.RATIO, analog = true),
        ActionSpec("view.zoom.in", "放大视图", ActionGroup.VIEW, ValueKind.RATE, analog = true),
        ActionSpec("view.zoom.out", "缩小视图", ActionGroup.VIEW, ValueKind.RATE, analog = true),
        ActionSpec("view.reset", "视图复位到全带宽", ActionGroup.VIEW),

        // 通道：改变"这一路的参数"
        ActionSpec("channel.freq.left", "通道频率左移", ActionGroup.CHANNEL, ValueKind.RATIO, analog = true),
        ActionSpec("channel.freq.right", "通道频率右移", ActionGroup.CHANNEL, ValueKind.RATIO, analog = true),
        ActionSpec("channel.bw.up", "带宽增大", ActionGroup.CHANNEL, ValueKind.RATE, analog = true),
        ActionSpec("channel.bw.down", "带宽减小", ActionGroup.CHANNEL, ValueKind.RATE, analog = true),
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
    )

    fun byId(id: String): ActionSpec? = all.firstOrNull { it.id == id }

    fun labelOf(id: String): String = byId(id)?.label ?: id
}
