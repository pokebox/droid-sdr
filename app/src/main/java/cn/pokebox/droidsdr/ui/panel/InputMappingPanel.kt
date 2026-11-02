package cn.pokebox.droidsdr.ui.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.delay
import cn.pokebox.droidsdr.core.Settings
import cn.pokebox.droidsdr.core.actions.ActionCatalog
import cn.pokebox.droidsdr.core.actions.ActionSpec
import cn.pokebox.droidsdr.core.actions.BindingProfile
import cn.pokebox.droidsdr.core.actions.BindingStore
import cn.pokebox.droidsdr.core.actions.InputHub
import cn.pokebox.droidsdr.core.actions.InputBinding
import cn.pokebox.droidsdr.core.actions.ValueKind
import cn.pokebox.droidsdr.ui.theme.SdrTheme

/**
 * 输入映射设置。
 *
 * 结构：配置（一台设备一份）→ 输入（蓝牙键 / 键盘 / 手柄 / 摇杆）→ 动作 + 参数。
 * 一层都不省：同一动作在蓝牙键上要"短按小步、长按大步"，在摇杆上要"连续速率"，
 * 参数必须跟着**绑定**走，不能挂在动作上。
 */
@Composable
fun InputMappingDialog(onDismiss: () -> Unit) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val ctx = LocalContext.current
    val store = remember { BindingStore(ctx) }
    var profiles by remember { mutableStateOf(store.profiles()) }
    var currentName by remember { mutableStateOf(profiles.first().name) }
    var editing by remember { mutableStateOf<Pair<String, InputBinding>?>(null) }

    // 面板打开期间：按键只用于高亮，不执行动作
    val dispatcher = remember { InputHub.dispatcher }
    DisposableEffect(Unit) {
        dispatcher?.captureMode = true
        onDispose { dispatcher?.captureMode = false }
    }
    val press by (dispatcher?.presses ?: remember { kotlinx.coroutines.flow.MutableStateFlow(null) })
        .collectAsState()
    var flashed by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(press?.seq) {
        val id = press?.input ?: return@LaunchedEffect
        flashed = id
        delay(700)
        flashed = null
    }

    val current = profiles.firstOrNull { it.name == currentName } ?: profiles.first()

    fun reload() {
        profiles = store.profiles()
    }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.9f)
                .background(c.bgSurface, RoundedCornerShape(12.dp))
                .border(1.dp, c.borderDefault, RoundedCornerShape(12.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("输入映射", style = t.bodyMedium, color = c.textPrimary, modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.Close, "关闭", tint = c.textSecondary, modifier = Modifier.size(18.dp))
                }
            }
            HorizontalDivider(color = c.borderSubtle)
            Text(
                "按一下设备按键，对应项会亮起；面板打开期间按键不触发动作。",
                style = t.hint,
                color = c.textHint,
                modifier = Modifier.padding(top = 6.dp)
            )
            Spacer(Modifier.height(6.dp))

            // 配置选择
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                profiles.take(3).forEach { p ->
                    MiniChip(
                        label = if (p.typeDefault) "${p.name} ·默认" else p.name,
                        active = p.name == current.name
                    ) { currentName = p.name }
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("bluetooth" to "+蓝牙", "keyboard" to "+键盘", "gamepad" to "+手柄").forEach { (type, label) ->
                    MiniChip(label, false) {
                        val n = profiles.count { it.deviceType == type } + 1
                        store.upsert(
                            BindingProfile(
                                name = "${typeLabel(type)} $n",
                                deviceType = type,
                                typeDefault = profiles.none { it.deviceType == type && it.typeDefault }
                            )
                        )
                        reload()
                        currentName = store.profiles().last().name
                    }
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("蓝牙接管", style = t.hint, color = c.textHint, modifier = Modifier.weight(1f))
                val prefs = remember { Settings(ctx) }
                var policy by remember { mutableStateOf(prefs.inputFocusPolicy) }
                MiniChip("仅空闲时", policy == "whenIdle") {
                    policy = "whenIdle"; prefs.inputFocusPolicy = policy
                }
                Spacer(Modifier.width(6.dp))
                MiniChip("强制接管", policy == "force") {
                    policy = "force"; prefs.inputFocusPolicy = policy
                }
            }
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "类型：${typeLabel(current.deviceType)}",
                    style = t.hint,
                    color = c.textHint,
                    modifier = Modifier.weight(1f)
                )
                Text("设为该类型默认", style = t.hint, color = c.textHint)
                Checkbox(
                    checked = current.typeDefault,
                    onCheckedChange = { on ->
                        store.upsert(current.copy(typeDefault = on))
                        reload()
                    },
                    colors = CheckboxDefaults.colors(checkedColor = c.accentPrimary)
                )
            }
            Spacer(Modifier.height(4.dp))
            HorizontalDivider(color = c.borderSubtle)
            Spacer(Modifier.height(4.dp))

            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                InputGroup("蓝牙媒体键", BindingStore.BLUETOOTH_INPUTS, current, flashed) { input ->
                    editing = current.name to (current.bindingOf(input) ?: InputBinding(input, "none"))
                }
                InputGroup("键盘", keyboardInputs(), current, flashed) { input ->
                    editing = current.name to (current.bindingOf(input) ?: InputBinding(input, "none"))
                }
                InputGroup("手柄按键", BindingStore.GAMEPAD_INPUTS.filterNot { it.first.contains("AXIS") }, current, flashed) { input ->
                    editing = current.name to (current.bindingOf(input) ?: InputBinding(input, "none"))
                }
                InputGroup("手柄摇杆", BindingStore.GAMEPAD_INPUTS.filter { it.first.contains("AXIS") }, current, flashed) { input ->
                    editing = current.name to (current.bindingOf(input) ?: InputBinding(input, "none"))
                }
                Spacer(Modifier.height(12.dp))
                Text(
                    "键盘与手柄仅在本应用前台有效；蓝牙媒体键可后台生效。",
                    style = t.caption,
                    color = c.textTertiary
                )
                Spacer(Modifier.height(10.dp))
            }
        }
    }

    editing?.let { (profileName, binding) ->
        BindingEditor(
            input = binding,
            onDismiss = { editing = null },
            onSave = { nb ->
                val p = profiles.first { it.name == profileName }
                store.upsert(if (nb.action == "none") p.without(nb.input) else p.with(nb))
                reload()
                editing = null
            }
        )
    }
}

@Composable
private fun InputGroup(
    title: String,
    inputs: List<Pair<String, String>>,
    profile: BindingProfile,
    flashed: String?,
    onClick: (String) -> Unit,
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Column(modifier = Modifier.padding(vertical = 4.dp)) {
        Text(title, style = t.caption, color = c.textTertiary, modifier = Modifier.padding(bottom = 2.dp))
        inputs.forEach { (id, label) ->
            val b = profile.bindingOf(id)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        if (flashed == id) c.accentSubtle else androidx.compose.ui.graphics.Color.Transparent,
                        RoundedCornerShape(4.dp)
                    )
                    .clickable { onClick(id) }
                    .padding(horizontal = 4.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(label, style = t.body, color = c.textSecondary, modifier = Modifier.weight(1f))
                Text(
                    b?.let { if (it.action == "none") "未绑定" else ActionCatalog.labelOf(it.action) } ?: "未绑定",
                    style = t.hint,
                    color = if (b == null || b.action == "none") c.textTertiary else c.accentPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** 动作选择 + 参数编辑。参数按动作的 [ValueKind] 只显示相关字段。 */
@Composable
private fun BindingEditor(
    input: InputBinding,
    onDismiss: () -> Unit,
    onSave: (InputBinding) -> Unit,
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    var action by remember { mutableStateOf(input.action) }
    var tap by remember { mutableStateOf(input.tap.toString()) }
    var hold by remember { mutableStateOf(input.hold.toString()) }
    var step by remember { mutableStateOf(input.step.toString()) }
    var deadzone by remember { mutableStateOf(input.deadzone.toString()) }
    var maxRate by remember { mutableStateOf(input.maxRate.toString()) }
    var curve by remember { mutableStateOf(input.curve) }
    var invert by remember { mutableStateOf(input.invert) }

    val spec = ActionCatalog.byId(action)
    val analog = spec?.analog == true

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.85f)
                .background(c.bgSurface, RoundedCornerShape(12.dp))
                .border(1.dp, c.borderDefault, RoundedCornerShape(12.dp))
                .padding(14.dp)
        ) {
            Text("映射：${input.input}", style = t.bodyMedium, color = c.textPrimary)
            Spacer(Modifier.height(8.dp))
            Column(modifier = Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                ActionCatalog.groups().forEach { group ->
                    Text(
                        group.label,
                        style = t.caption,
                        color = c.textTertiary,
                        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp)
                    )
                    ActionCatalog.all.filter { it.group == group }.forEach { a ->
                        Row(
                            Modifier.fillMaxWidth()
                                .clickable { action = a.id }
                                .padding(vertical = 6.dp)
                        ) {
                            Text(
                                if (a.id == action) "● ${a.label}" else "○ ${a.label}",
                                style = t.body,
                                color = if (a.id == action) c.accentPrimary else c.textSecondary
                            )
                        }
                    }
                }
            }
            HorizontalDivider(color = c.borderSubtle)
            Spacer(Modifier.height(6.dp))
            // 参数区
            when (spec?.valueKind) {
                ValueKind.RATIO -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumField("短按比例", tap, Modifier.weight(1f)) { tap = it }
                    NumField("长按比例", hold, Modifier.weight(1f)) { hold = it }
                }
                ValueKind.STEP -> NumField("每次步数", step, Modifier.fillMaxWidth()) { step = it }
                ValueKind.RATE, null -> Unit
                else -> Unit
            }
            if (analog) {
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumField("死区", deadzone, Modifier.weight(1f)) { deadzone = it }
                    NumField("最大速率", maxRate, Modifier.weight(1f)) { maxRate = it }
                }
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("linear", "quadratic", "cubic").forEach { k ->
                        MiniChip(k, curve == k) { curve = k }
                    }
                    MiniChip(if (invert) "反向 ✓" else "反向", invert) { invert = !invert }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onDismiss) { Text("取消", color = c.textSecondary) }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = {
                    onSave(
                        input.copy(
                            action = action,
                            tap = tap.toFloatOrNull() ?: 0f,
                            hold = hold.toFloatOrNull() ?: 0f,
                            step = step.toIntOrNull() ?: 1,
                            deadzone = (deadzone.toFloatOrNull() ?: 0.12f).coerceIn(0f, 0.9f),
                            maxRate = (maxRate.toFloatOrNull() ?: 2.5f).coerceIn(0.1f, 20f),
                            curve = curve,
                            invert = invert
                        )
                    )
                }) { Text("保存", color = c.accentPrimary) }
            }
        }
    }
}

@Composable
private fun NumField(label: String, value: String, modifier: Modifier = Modifier, onChange: (String) -> Unit) {
    val c = SdrTheme.colors
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label, style = SdrTheme.type.caption) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = modifier
    )
}

@Composable
private fun MiniChip(label: String, active: Boolean, onClick: () -> Unit) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Box(
        modifier = Modifier
            .height(32.dp)
            .background(if (active) c.accentSubtle else c.bgSurfaceRaised, RoundedCornerShape(6.dp))
            .border(
                1.dp,
                if (active) c.accentPrimary else c.borderSubtle,
                RoundedCornerShape(6.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, style = t.hint, color = if (active) c.accentPrimary else c.textSecondary)
    }
}

private fun typeLabel(type: String): String = when (type) {
    "bluetooth" -> "蓝牙"
    "keyboard" -> "键盘"
    "gamepad" -> "手柄"
    else -> "全部设备（默认）"
}

/** 键盘常用键。完整列表会让界面变成一片 KEYCODE_，这里只放会用来映射的。 */
private fun keyboardInputs(): List<Pair<String, String>> = listOf(
    "keyboard:KEYCODE_DPAD_LEFT" to "方向键 左",
    "keyboard:KEYCODE_DPAD_RIGHT" to "方向键 右",
    "keyboard:KEYCODE_DPAD_UP" to "方向键 上",
    "keyboard:KEYCODE_DPAD_DOWN" to "方向键 下",
    "keyboard:KEYCODE_SPACE" to "空格",
    "keyboard:KEYCODE_ENTER" to "回车",
    "keyboard:KEYCODE_M" to "M",
    "keyboard:KEYCODE_R" to "R",
    "keyboard:KEYCODE_Z" to "Z",
    "keyboard:KEYCODE_X" to "X",
)

private fun ActionCatalog.groups(): List<cn.pokebox.droidsdr.core.actions.ActionGroup> =
    cn.pokebox.droidsdr.core.actions.ActionGroup.entries
