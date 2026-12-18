package cn.pokebox.droidsdr.core.actions

import cn.pokebox.droidsdr.core.i18n.tr

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 一条"输入 → 动作"的绑定。
 *
 * [input] 用 `源:标识` 形式：
 *   `bt:NEXT` / `bt:PLAY_PAUSE`     蓝牙媒体键（AVRCP）
 *   `keyboard:KEYCODE_SPACE`        键盘（含修饰键前缀 CTRL+ / SHIFT+ / ALT+）
 *   `gamepad:BUTTON_R1`             手柄按键
 *   `gamepad:AXIS_RX`               手柄摇杆（连续）
 *
 * 参数按动作类型取用，未用到的字段不影响行为：
 * - [tap] / [hold]：短按与长按的量（比例或步数）
 * - [step]：步进类动作的格数
 * - [deadzone] / [curve] / [maxRate]：摇杆的数字整形
 */
data class InputBinding(
    val input: String,
    val action: String,
    val tap: Float = 0f,
    val hold: Float = 0f,
    val step: Int = 1,
    val deadzone: Float = 0.12f,
    val curve: String = "quadratic",
    val maxRate: Float = 2.5f,
    val invert: Boolean = false,
    /**
     * 同一物理键的通道选择。
     *
     * 扳机这类键会**同时**产生数字事件（`BTN_TL2`）与模拟轴（`ABS_Z`），两条通道都能绑。
     * 若不裁决，按下一次会触发两个动作。
     * - `auto`：数字优先——绑了按键就只听按键，轴只在按键未绑时生效
     * - `key`：只认数字通道，轴一律忽略
     * - `axis`：只认模拟通道，按键一律忽略
     */
    val channel: String = "auto",
) {
    /** 摇杆整形：死区外按曲线映射到 0..1 的**幅度**（方向由输入端 id 的后缀决定）。 */
    fun shape(v: Float): Float {
        val a = kotlin.math.abs(v).coerceIn(0f, 1f)
        if (a <= deadzone) return 0f
        val x = (a - deadzone) / (1f - deadzone)
        val y = when (curve) {
            "linear" -> x
            "cubic" -> x * x * x
            else -> x * x
        }
        return y
    }
}

/**
 * 一台设备一份配置。
 *
 * [deviceType] 取 `bluetooth` / `keyboard` / `gamepad` / `any`。
 * [deviceId] 蓝牙用 MAC，键盘/手柄用 `VID:PID`，`any` 留空。
 * [typeDefault] 勾选后，同类设备没有专属配置时复用它——这是"新键盘沿用旧键盘映射"的实现。
 */
data class BindingProfile(
    val name: String,
    val deviceType: String,
    val deviceId: String = "",
    val typeDefault: Boolean = false,
    val bindings: List<InputBinding> = emptyList(),
) {
    fun bindingOf(input: String): InputBinding? = bindings.firstOrNull { it.input == input }

    fun with(b: InputBinding): BindingProfile =
        copy(bindings = bindings.filterNot { it.input == b.input } + b)

    fun without(input: String): BindingProfile =
        copy(bindings = bindings.filterNot { it.input == input })
}

/**
 * 绑定配置的读取、保存与解析。
 *
 * 解析顺序（逐级回退）：
 *   1. 精确设备（同类型 + 同 id）
 *   2. 同类型的默认配置（[BindingProfile.typeDefault]）
 *   3. `any` 类型的默认配置
 * 多设备可同时在线：每条事件带着自己的设备来源查表，互不干扰。
 */
class BindingStore(ctx: Context) {

    private val file = File(ctx.filesDir, FILE)

    private var cache: List<BindingProfile>? = null

    fun profiles(): List<BindingProfile> {
        cache?.let { return it }
        val loaded = runCatching { parse(file.readText()) }.getOrElse { emptyList() }
        val result = loaded.ifEmpty { listOf(DEFAULT_PROFILE) }
        cache = result
        return result
    }

    fun save(list: List<BindingProfile>) {
        cache = list
        runCatching { file.writeText(encode(list)) }
            .onFailure { Log.w(TAG, "save failed: ${it.message}") }
    }

    /** 增改一份配置：同名覆盖。 */
    fun upsert(p: BindingProfile) {
        val list = profiles().toMutableList()
        val i = list.indexOfFirst { it.name == p.name }
        if (i >= 0) list[i] = p else list.add(p)
        // 同类只能有一个"类型默认"，勾新的就把旧的取消
        val cleaned = if (p.typeDefault) {
            list.map { if (it !== p && it.deviceType == p.deviceType) it.copy(typeDefault = false) else it }
        } else list
        save(cleaned)
    }

    fun remove(name: String) {
        val list = profiles().filterNot { it.name == name }
        save(list.ifEmpty { listOf(DEFAULT_PROFILE) })
    }

    /**
     * 为某个设备选出应生效的配置。
     *
     * @param type `bluetooth` / `keyboard` / `gamepad`
     * @param id   蓝牙 MAC 或 `VID:PID`，可为空
     */
    fun resolve(type: String, id: String): BindingProfile {
        val list = profiles()
        if (id.isNotEmpty()) {
            list.firstOrNull { it.deviceType == type && it.deviceId.equals(id, ignoreCase = true) }
                ?.let { return it }
        }
        list.firstOrNull { it.deviceType == type && it.typeDefault }?.let { return it }
        list.firstOrNull { it.deviceType == "any" && it.typeDefault }?.let { return it }
        list.firstOrNull { it.deviceType == "any" }?.let { return it }
        return DEFAULT_PROFILE
    }

    /**
     * 把某一设备类型的绑定恢复成内置默认。
     *
     * 只重置绑定，保留配置名与"类型默认"标记——用户是在修正映射，不是新建配置。
     * @return 恢复后的绑定条数
     */
    fun resetToDefaults(type: String): Int {
        val defaults = DEFAULT_PROFILE.bindings.filter { inputTypeOf(it.input) == type }
        val list = profiles().toMutableList()
        val i = list.indexOfFirst { it.deviceType == type }
        if (i >= 0) {
            list[i] = list[i].copy(bindings = defaults)
        } else {
            list.add(
                BindingProfile(
                    name = TYPE_LABELS[type] ?: type,
                    deviceType = type,
                    typeDefault = true,
                    bindings = defaults,
                )
            )
        }
        save(list)
        return defaults.size
    }

    /**
     * 保证三种设备类型各有一份配置。
     *
     * 没有它就只有一个 `any` 默认配置：蓝牙、键盘、手柄会共用同一批绑定，
     * 界面上切标签看到的是同一份数据，"同一动作绑到不同类型的设备"也就无从谈起。
     * 首启从 `any` 默认复制一份，让用户改之前就有可用的映射。
     */
    fun ensureTypeProfiles() {
        val list = profiles().toMutableList()
        if (list.none { it.deviceType == "any" }) list.add(0, DEFAULT_PROFILE)
        for (type in listOf("bluetooth", "keyboard", "gamepad")) {
            if (list.none { it.deviceType == type }) {
                list.add(
                    BindingProfile(
                        name = TYPE_LABELS[type] ?: type,
                        deviceType = type,
                        typeDefault = true,
                        bindings = DEFAULT_PROFILE.bindings.filter { inputTypeOf(it.input) == type }
                    )
                )
            }
        }
        save(list)
    }

    // ---------------------------------------------------------------- 序列化

    private fun encode(list: List<BindingProfile>): String {
        val root = JSONObject()
        root.put("version", 1)
        val arr = JSONArray()
        list.forEach { p ->
            val o = JSONObject()
            o.put("name", p.name)
            o.put("type", p.deviceType)
            o.put("id", p.deviceId)
            o.put("typeDefault", p.typeDefault)
            val bs = JSONArray()
            p.bindings.forEach { b ->
                bs.put(
                    JSONObject().apply {
                        put("input", b.input)
                        put("action", b.action)
                        put("tap", b.tap.toDouble())
                        put("hold", b.hold.toDouble())
                        put("step", b.step)
                        put("deadzone", b.deadzone.toDouble())
                        put("curve", b.curve)
                        put("maxRate", b.maxRate.toDouble())
                        put("invert", b.invert)
                        put("channel", b.channel)
                    }
                )
            }
            o.put("bindings", bs)
            arr.put(o)
        }
        root.put("profiles", arr)
        return root.toString(2)
    }

    /**
     * 旧配置迁移。
     *
     * 早期版本把方向藏在数值正负里（`tune.pan` + -0.15），摇杆也只有一个不带方向的 id。
     * 现在方向属于动作与输入端，读旧数据时必须换算，否则老配置的绑定会全部失效。
     */
    private fun migrate(b: InputBinding): InputBinding {
        val action = when (b.action) {
            "tune.pan", "channel.freq" -> if (b.tap < 0f || b.hold < 0f) {
                "channel.freq.left"
            } else {
                "channel.freq.right"
            }
            "view.pan" -> if (b.tap < 0f || b.hold < 0f) "view.pan.left" else "view.pan.right"
            "channel.bw" -> if (b.tap < 0f) "channel.bw.down" else "channel.bw.up"
            "view.zoom" -> if (b.tap >= 1f) "view.zoom.in" else "view.zoom.out"
            "tune.step" -> if (b.tap < 0f) "tune.step.prev" else "tune.step.next"
            else -> b.action
        }
        val input = if (b.input.startsWith("gamepad:AXIS_") &&
            !b.input.endsWith("+") && !b.input.endsWith("-")
        ) {
            "${b.input}+"   // 旧数据只有一个方向，默认归到正方向
        } else b.input
        return b.copy(
            action = action,
            input = input,
            tap = kotlin.math.abs(b.tap),
            hold = kotlin.math.abs(b.hold),
        )
    }

    private fun parse(text: String): List<BindingProfile> {
        if (text.isBlank()) return emptyList()
        val root = JSONObject(text)
        val arr = root.optJSONArray("profiles") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val bs = o.optJSONArray("bindings") ?: JSONArray()
            BindingProfile(
                name = o.optString("name", "未命名"),
                deviceType = o.optString("type", "any"),
                deviceId = o.optString("id", ""),
                typeDefault = o.optBoolean("typeDefault", false),
                bindings = (0 until bs.length()).mapNotNull { j ->
                    val b = bs.optJSONObject(j) ?: return@mapNotNull null
                    val input = b.optString("input", "")
                    val action = b.optString("action", "none")
                    // 早期用 action="none" 表示"清空绑定"。这种条目会把按键吃掉却不做事，
                    // 读盘时直接丢弃，避免界面里出现"无动作"这种看不懂的行。
                    if (input.isEmpty() || action == "none" || action.isEmpty()) null else migrate(InputBinding(
                        input = input,
                        action = action,
                        tap = b.optDouble("tap", 0.0).toFloat(),
                        hold = b.optDouble("hold", 0.0).toFloat(),
                        step = b.optInt("step", 1),
                        deadzone = b.optDouble("deadzone", 0.12).toFloat(),
                        curve = b.optString("curve", "quadratic"),
                        maxRate = b.optDouble("maxRate", 2.5).toFloat(),
                        invert = b.optBoolean("invert", false),
                        channel = b.optString("channel", "auto"),
                    ))
                }
            )
        }
    }

    companion object {
        private const val TAG = "BindingStore"
        private const val FILE = "input_bindings.json"

        /** 首启时的默认映射：三个最通用的蓝牙键 + 一组方向键，够直接上手。 */
        val DEFAULT_PROFILE = BindingProfile(
            name = "默认",
            deviceType = "any",
            typeDefault = true,
            bindings = listOf(
                InputBinding("bt:NEXT", "channel.freq.right", tap = 0.15f, hold = 0.60f),
                InputBinding("bt:PREV", "channel.freq.left", tap = 0.15f, hold = 0.60f),
                InputBinding("bt:PLAY_PAUSE", "channel.mute.toggle"),
                InputBinding("bt:STOP", "rec.audio.toggle"),
                InputBinding("keyboard:KEYCODE_DPAD_LEFT", "view.pan.left", tap = 0.2f, hold = 0.8f),
                InputBinding("keyboard:KEYCODE_DPAD_RIGHT", "view.pan.right", tap = 0.2f, hold = 0.8f),
                InputBinding("keyboard:KEYCODE_DPAD_UP", "view.zoom.in", tap = 0.5f, hold = 0.5f),
                InputBinding("keyboard:KEYCODE_DPAD_DOWN", "view.zoom.out", tap = 0.5f, hold = 0.5f),

                // —— 手柄 ——
                // X/Y 轴：左摇杆推左右搬频谱，推上下缩放
                InputBinding("gamepad:AXIS_0+", "view.pan.right", tap = 0.15f, hold = 0.60f),
                InputBinding("gamepad:AXIS_0-", "view.pan.left", tap = 0.15f, hold = 0.60f),
                InputBinding("gamepad:AXIS_1+", "view.zoom.out"),
                InputBinding("gamepad:AXIS_1-", "view.zoom.in"),
                // RX/RY：右摇杆改通道频率
                InputBinding("gamepad:AXIS_11+", "channel.freq.right", tap = 0.15f, hold = 0.60f),
                InputBinding("gamepad:AXIS_11-", "channel.freq.left", tap = 0.15f, hold = 0.60f),
                // 扳机轴：带宽增减
                InputBinding("gamepad:AXIS_14+", "channel.bw.down"),
                InputBinding("gamepad:AXIS_14-", "channel.bw.up"),
                // 十字键（数字轴）：频段切换、频点步进
                InputBinding("gamepad:AXIS_16+", "tune.band.next"),
                InputBinding("gamepad:AXIS_16-", "tune.band.prev"),
                InputBinding("gamepad:AXIS_15+", "tune.step.next", tap = 1f),
                InputBinding("gamepad:AXIS_15-", "tune.step.prev", tap = 1f),
                // 面板键：常用操作
                InputBinding("gamepad:BUTTON_A", "channel.step.cycle"),
                InputBinding("gamepad:BUTTON_B", "mode.scanner.toggle"),
                InputBinding("gamepad:BUTTON_X", "channel.mute.toggle"),
                InputBinding("gamepad:BUTTON_Y", "channel.mode.cycle"),
                InputBinding("gamepad:BUTTON_L1", "channel.prev"),
                InputBinding("gamepad:BUTTON_R1", "channel.next"),
                InputBinding("gamepad:BUTTON_SELECT", "audio.volume.down"),
                InputBinding("gamepad:BUTTON_START", "audio.volume.up"),
                InputBinding("gamepad:BUTTON_THUMBL", "view.reset"),
                InputBinding("gamepad:BUTTON_THUMBR", "rec.audio.toggle"),
            )
        )

        val TYPE_LABELS = mapOf(
            "bluetooth" to "蓝牙媒体",
            "keyboard" to "键盘",
            "gamepad" to "手柄",
            "any" to "全部设备",
        )

        /** 输入端 id 的设备类型：`bt:` / `keyboard:` / `gamepad:`。 */
        fun inputTypeOf(id: String): String = when {
            id.startsWith("bt:") -> "bluetooth"
            id.startsWith("keyboard:") -> "keyboard"
            id.startsWith("gamepad:") -> "gamepad"
            else -> "any"
        }

        /**
         * 输入端的人读名称。
         *
         * 手柄的轴与按键**保留内部编号**：不同手柄的轴数量与编号差异很大
         * （摇杆、扳机、油门、刹车、苦力帽…），起"好听的名字"反而对不上设备。
         * 常用键（A/B/X/Y、L1/R1、十字键）仍给名称，其余显示 `轴 12` / `按键 188`。
         */
        fun inputLabel(id: String): String {
            (BLUETOOTH_INPUTS + GAMEPAD_INPUTS).firstOrNull { it.first == id }?.let { return tr(it.second) }

            // 摇杆轴：gamepad:AXIS_<MotionEvent 轴常量>
            if (id.startsWith("gamepad:AXIS_")) {
                val n = id.removePrefix("gamepad:AXIS_")
                return if (n.toIntOrNull() != null) tr("轴 {n}", "n" to n) else tr("轴 {n}", "n" to n)
            }
            // 手柄按键：gamepad:BUTTON_<KeyCode 后缀>
            if (id.startsWith("gamepad:BUTTON_")) {
                return tr("按键 {key}", "key" to id.removePrefix("gamepad:BUTTON_"))
            }
            // 手柄触摸板/自定义键（Android 侧以鼠标按键到达）
            if (id.startsWith("gamepad:POINTER_")) {
                return when (id.removePrefix("gamepad:POINTER_")) {
                    "PRIMARY" -> tr("触摸板左键")
                    "SECONDARY" -> tr("触摸板右键")
                    "TERTIARY" -> tr("触摸板中键")
                    "BACK" -> tr("触摸板后退键")
                    "FORWARD" -> tr("触摸板前进键")
                    else -> tr("触摸板 {n}", "n" to id.removePrefix("gamepad:POINTER_"))
                }
            }
            if (id.startsWith("keyboard:KEYCODE_")) return id.removePrefix("keyboard:KEYCODE_")
            return id.substringAfter(':')
        }

        /** 界面上可选的输入项。新增输入源时只改这里。 */
        val BLUETOOTH_INPUTS = listOf(
            "bt:PLAY_PAUSE" to "播放 / 暂停",
            "bt:PLAY" to "播放",
            "bt:PAUSE" to "暂停",
            "bt:NEXT" to "下一曲",
            "bt:PREV" to "上一曲",
            "bt:STOP" to "停止",
            "bt:FF" to "快进",
            "bt:REW" to "快退",
            "bt:HOOK" to "线控单键",
        )

        val GAMEPAD_INPUTS = listOf(
            "gamepad:BUTTON_A" to "A",
            "gamepad:BUTTON_B" to "B",
            "gamepad:BUTTON_X" to "X",
            "gamepad:BUTTON_Y" to "Y",
            "gamepad:BUTTON_L1" to "L1",
            "gamepad:BUTTON_R1" to "R1",
            "gamepad:BUTTON_L2" to "L2",
            "gamepad:BUTTON_R2" to "R2",
            "gamepad:BUTTON_DPAD_UP" to "十字键 上",
            "gamepad:BUTTON_DPAD_DOWN" to "十字键 下",
            "gamepad:BUTTON_DPAD_LEFT" to "十字键 左",
            "gamepad:BUTTON_DPAD_RIGHT" to "十字键 右",
            // 轴不在此列：编号由设备决定，界面上统一显示为「轴 <编号>」
        )
    }
}
