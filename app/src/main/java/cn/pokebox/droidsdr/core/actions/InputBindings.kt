package cn.pokebox.droidsdr.core.actions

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
) {
    /** 摇杆整形：死区外按曲线映射到 0..1。 */
    fun shape(v: Float): Float {
        val a = kotlin.math.abs(v).coerceIn(0f, 1f)
        if (a <= deadzone) return 0f
        val x = (a - deadzone) / (1f - deadzone)
        val y = when (curve) {
            "linear" -> x
            "cubic" -> x * x * x
            else -> x * x
        }
        return if (v < 0f) -y else y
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
                    }
                )
            }
            o.put("bindings", bs)
            arr.put(o)
        }
        root.put("profiles", arr)
        return root.toString(2)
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
                    if (input.isEmpty()) null else InputBinding(
                        input = input,
                        action = action,
                        tap = b.optDouble("tap", 0.0).toFloat(),
                        hold = b.optDouble("hold", 0.0).toFloat(),
                        step = b.optInt("step", 1),
                        deadzone = b.optDouble("deadzone", 0.12).toFloat(),
                        curve = b.optString("curve", "quadratic"),
                        maxRate = b.optDouble("maxRate", 2.5).toFloat(),
                        invert = b.optBoolean("invert", false),
                    )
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
                InputBinding("bt:NEXT", "tune.pan", tap = 0.15f, hold = 0.60f),
                InputBinding("bt:PREV", "tune.pan", tap = -0.15f, hold = -0.60f),
                InputBinding("bt:PLAY_PAUSE", "channel.mute.toggle"),
                InputBinding("bt:STOP", "rec.audio.toggle"),
                InputBinding("keyboard:KEYCODE_DPAD_LEFT", "view.pan", tap = -0.2f, hold = -0.8f),
                InputBinding("keyboard:KEYCODE_DPAD_RIGHT", "view.pan", tap = 0.2f, hold = 0.8f),
                InputBinding("keyboard:KEYCODE_DPAD_UP", "view.zoom", tap = 1.5f, hold = 1.5f),
                InputBinding("keyboard:KEYCODE_DPAD_DOWN", "view.zoom", tap = 0.67f, hold = 0.67f),
            )
        )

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
            "gamepad:AXIS_LX" to "左摇杆 横轴",
            "gamepad:AXIS_LY" to "左摇杆 纵轴",
            "gamepad:AXIS_RX" to "右摇杆 横轴",
            "gamepad:AXIS_RY" to "右摇杆 纵轴",
        )
    }
}
