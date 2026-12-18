package cn.pokebox.droidsdr.ui.panel

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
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
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import cn.pokebox.droidsdr.core.Settings
import cn.pokebox.droidsdr.core.actions.ActionCatalog
import cn.pokebox.droidsdr.core.actions.ActionGroup
import cn.pokebox.droidsdr.core.actions.ActionSpec
import cn.pokebox.droidsdr.core.actions.BindingProfile
import cn.pokebox.droidsdr.core.actions.BindingStore
import cn.pokebox.droidsdr.core.actions.InputBinding
import cn.pokebox.droidsdr.core.actions.InputDispatcher
import cn.pokebox.droidsdr.core.actions.InputHub
import cn.pokebox.droidsdr.core.actions.ValueKind
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import kotlinx.coroutines.delay
import cn.pokebox.droidsdr.core.i18n.tr

/**
 * 输入映射设置（动作优先）。
 *
 * 为什么是"动作在左、按键在右"：键盘上百个键、手柄十几个按钮，按输入列举既列不全、
 * 也不是用户想问题的方式——用户想的是"我要做这件事，给我一个键"。
 *
 * 顶部三个标签把设备类型分开：同一动作可以在蓝牙、键盘、手柄各绑一个键，互不覆盖。
 * 点右侧按键格进入捕获模式（`InputHub.dispatcher.captureMode`），此时按键只用于识别、
 * 不执行动作，按下即完成绑定。
 */
@Composable
fun InputMappingOverlay(onDismiss: () -> Unit) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val ctx = LocalContext.current
    val store = remember { BindingStore(ctx).also { it.ensureTypeProfiles() } }
    var profiles by remember { mutableStateOf(store.profiles()) }
    var tab by remember { mutableStateOf("bluetooth") }
    var captureAction by remember { mutableStateOf<ActionSpec?>(null) }
    var captureBaseSeq by remember { mutableStateOf(0L) }
    var editing by remember { mutableStateOf<InputBinding?>(null) }
    var hint by remember { mutableStateOf<String?>(null) }
    var flashedInput by remember { mutableStateOf<String?>(null) }
    var debugOpen by remember { mutableStateOf(Settings(ctx).inputDebugOpen) }
    var confirmReset by remember { mutableStateOf(false) }

    // 覆盖层不是 Dialog 窗口，返回键不会自动关闭：必须自己接管，否则会退出应用。
    // 捕获中先退出捕获（保留面板），再按一次才关面板。
    BackHandler {
        when {
            confirmReset -> confirmReset = false
            editing != null -> editing = null
            captureAction != null -> captureAction = null
            else -> onDismiss()
        }
    }
    // 每个动作行在滚动内容里的 y 偏移，用于"按下已绑定的键时自动滚到该行"
    val rowTops = remember { mutableStateMapOf<String, Int>() }
    val listScroll = rememberScrollState()

    val dispatcher = remember { InputHub.dispatcher }
    val press by (dispatcher?.presses ?: remember { kotlinx.coroutines.flow.MutableStateFlow(null) })
        .collectAsState()
    val rawEvents by (dispatcher?.rawEvents ?: remember { kotlinx.coroutines.flow.MutableStateFlow(emptyList<InputDispatcher.RawEvent>()) })
        .collectAsState()

    // 面板打开期间按键只用于识别与高亮
    DisposableEffect(Unit) {
        dispatcher?.captureMode = true
        onDispose { dispatcher?.captureMode = false }
    }

    val profile: BindingProfile = profiles.firstOrNull { it.deviceType == tab }
        ?: profiles.firstOrNull { it.deviceType == "any" }
        ?: BindingStore.DEFAULT_PROFILE

    fun save(b: InputBinding) {
        // 同一动作在同一类型下只保留一个按键
        val cleaned = profile.copy(bindings = profile.bindings.filterNot { it.action == b.action })
        store.upsert(cleaned.with(b))
        profiles = store.profiles()
    }

    fun unbind(action: String) {
        val target = profile.bindings.firstOrNull { it.action == action } ?: return
        store.upsert(profile.without(target.input))
        profiles = store.profiles()
    }

    // 未在捕获时：按下任意设备按键，高亮它绑定的那一行动作与按键格
    LaunchedEffect(press?.seq) {
        if (captureAction != null) return@LaunchedEffect
        val id = press?.input ?: return@LaunchedEffect
        flashedInput = id

        // 滚到这一行：列表可能很长，只高亮不滚动等于没提示
        val actionId = profile.bindings.firstOrNull { it.input == id }?.action
        rowTops[actionId]?.let { y ->
            listScroll.animateScrollTo((y - 140).coerceIn(0, listScroll.maxValue))
        }

        delay(1600)
        flashedInput = null
    }

    // 捕获：只接受与当前标签同类型的输入
    LaunchedEffect(captureAction, press?.seq) {
        val action = captureAction ?: return@LaunchedEffect
        val ev = press ?: return@LaunchedEffect
        if (ev.seq <= captureBaseSeq) return@LaunchedEffect
        val type = BindingStore.inputTypeOf(ev.input)
        if (type != tab) {
            hint = tr("这是{type}的输入，当前标签是{tab}", "type" to tr(BindingStore.TYPE_LABELS[type] ?: type.toString()), "tab" to tr(BindingStore.TYPE_LABELS[tab].orEmpty()))
            return@LaunchedEffect
        }
        save(defaultBindingFor(ev.input, action))
        captureAction = null
        hint = null
    }

    // 覆盖层而不是 Dialog：Dialog 会另开窗口，硬件按键不走 Activity.dispatchKeyEvent，
    // 面板打开时按任何键都收不到。放在主窗口里，按键与摇杆才能被 InputDispatcher 看见。
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.5f)),
        contentAlignment = Alignment.Center
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .fillMaxHeight(0.9f)
                .background(c.bgSurface, RoundedCornerShape(12.dp))
                .border(1.dp, c.borderDefault, RoundedCornerShape(12.dp))
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("输入映射"), style = t.bodyMedium, color = c.textPrimary, modifier = Modifier.weight(1f))
                IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Default.Close, tr("关闭"), tint = c.textSecondary, modifier = Modifier.size(18.dp))
                }
            }

            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                listOf("bluetooth", "keyboard", "gamepad").forEach { type ->
                    MiniChip(tr(BindingStore.TYPE_LABELS[type] ?: type), tab == type) {
                        tab = type
                        hint = null
                    }
                }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { confirmReset = true }) {
                    Text(tr("恢复默认"), style = t.hint, color = c.textSecondary)
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                tr("点右侧按键格 → 按下设备上的键即可绑定；同类型重复绑定会覆盖。"),
                style = t.hint,
                color = c.textHint
            )
            Spacer(Modifier.height(4.dp))
            HorizontalDivider(color = c.borderSubtle)

            // 列表包在 Box 里：捕获提示浮在底部，不参与布局，避免"弹出就把内容往下推"
            Box(modifier = Modifier.weight(1f)) {
            Column(modifier = Modifier.fillMaxSize().verticalScroll(listScroll)) {
                ActionGroup.entries.forEach { group ->
                    val items = ActionCatalog.all.filter { it.group == group }
                    if (items.isEmpty()) return@forEach
                    Text(
                        group.label,
                        style = t.caption,
                        color = c.textTertiary,
                        modifier = Modifier.padding(top = 10.dp, bottom = 2.dp)
                    )
                    items.forEach { a ->
                        val bound = profile.bindings.firstOrNull { it.action == a.id }
                        val flash = bound != null && bound.input == flashedInput
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .onGloballyPositioned { rowTops[a.id] = it.positionInParent().y.toInt() }
                                .background(
                                    if (flash) c.accentSubtle else androidx.compose.ui.graphics.Color.Transparent,
                                    RoundedCornerShape(4.dp)
                                )
                                .padding(horizontal = 4.dp, vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                a.label,
                                style = t.body,
                                color = c.textSecondary,
                                modifier = Modifier.weight(1f)
                            )
                            KeyCell(
                                label = bound?.let { BindingStore.inputLabel(it.input) } ?: tr("未绑定"),
                                bound = bound != null,
                                flash = flash
                            ) {
                                if (bound != null) {
                                    editing = bound
                                } else {
                                    captureBaseSeq = press?.seq ?: 0L
                                    captureAction = a
                                    hint = null
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(tr("蓝牙接管"), style = t.hint, color = c.textHint, modifier = Modifier.weight(1f))
                    val prefs = remember { Settings(ctx) }
                    var policy by remember { mutableStateOf(prefs.inputFocusPolicy) }
                    MiniChip(tr("仅空闲时"), policy == "whenIdle") {
                        policy = "whenIdle"; prefs.inputFocusPolicy = policy
                    }
                    Spacer(Modifier.width(6.dp))
                    MiniChip(tr("强制接管"), policy == "force") {
                        policy = "force"; prefs.inputFocusPolicy = policy
                    }
                }
                Spacer(Modifier.height(12.dp))
            }

            // 捕获提示：浮在列表底部，压在最后几行上方，但不改变任何行的位置
            captureAction?.let { action ->
                Row(
                    // 宽度随内容：横屏下满宽会横跨整个屏幕，视觉上像一条横幅，压住过多行
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(8.dp)
                        .widthIn(max = 460.dp)
                        .background(c.bgSurfaceRaised, RoundedCornerShape(8.dp))
                        .border(1.dp, c.accentPrimary, RoundedCornerShape(8.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.padding(end = 12.dp)) {
                        Text(tr("请按下按键"), style = t.label, color = c.accentPrimary)
                        Text(
                            tr("为「{action}」绑定{type}按键", "action" to action.label, "type" to tr(BindingStore.TYPE_LABELS[tab].orEmpty())),
                            style = t.hint,
                            color = c.textSecondary
                        )
                        hint?.let { Text(it, style = t.hint, color = c.danger) }
                    }
                    TextButton(onClick = { captureAction = null }) { Text(tr("取消"), color = c.textSecondary) }
                }
            }
            }

            // —— 输入调试：收到什么就显示什么，未识别的键也照登 ——
            HorizontalDivider(color = c.borderSubtle)
            InputDebugPanel(
                events = rawEvents,
                open = debugOpen,
                onToggle = {
                    debugOpen = !debugOpen
                    Settings(ctx).inputDebugOpen = debugOpen
                },
                onClear = { dispatcher?.clearRawEvents() }
            )
        }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text(tr("恢复默认映射"), style = t.bodyMedium) },
            text = {
                Text(
                    tr("将「{type}」的 {n} 条绑定替换为内置默认，此操作不可撤销。", "type" to tr(BindingStore.TYPE_LABELS[tab].orEmpty()), "n" to profile.bindings.size),
                    style = t.body,
                    color = c.textSecondary
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    store.resetToDefaults(tab)
                    profiles = store.profiles()
                    captureAction = null
                    editing = null
                    hint = null
                    confirmReset = false
                }) { Text(tr("恢复"), color = c.danger) }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }) { Text(tr("取消"), color = c.textSecondary) }
            }
        )
    }

    editing?.let { b ->
        BindingEditor(
            input = b,
            onDismiss = { editing = null },
            onSave = { nb ->
                save(nb)
                editing = null
            },
            onClear = {
                unbind(b.action)
                editing = null
            }
        )
    }
}

/** 动作在某一设备类型下的默认参数：平移类给"短按 15%、长按 60%"，步进类 1 格。 */
private fun defaultBindingFor(input: String, action: ActionSpec): InputBinding = when (action.valueKind) {
    ValueKind.RATIO -> InputBinding(input, action.id, tap = 0.15f, hold = 0.6f)
    ValueKind.STEP -> InputBinding(input, action.id, step = 1, tap = 1f)
    ValueKind.RATE -> InputBinding(input, action.id, deadzone = 0.12f, maxRate = 2.5f)
    else -> InputBinding(input, action.id)
}

@Composable
private fun KeyCell(label: String, bound: Boolean, flash: Boolean, onClick: () -> Unit) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Box(
        modifier = Modifier
            .height(30.dp)
            .background(if (bound) c.accentSubtle else c.bgSurfaceRaised, RoundedCornerShape(6.dp))
            .border(
                if (flash) 2.dp else 1.dp,
                if (bound || flash) c.accentPrimary else c.borderSubtle,
                RoundedCornerShape(6.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            style = t.hint,
            color = if (bound) c.accentPrimary else c.textTertiary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun MiniChip(label: String, active: Boolean, onClick: () -> Unit) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Box(
        modifier = Modifier
            .height(32.dp)
            .background(if (active) c.accentSubtle else c.bgSurfaceRaised, RoundedCornerShape(6.dp))
            .border(1.dp, if (active) c.accentPrimary else c.borderSubtle, RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(label, style = t.hint, color = if (active) c.accentPrimary else c.textSecondary)
    }
}

/** 参数编辑：短按/长按幅度、步数、摇杆死区与曲线。 */
@Composable
private fun BindingEditor(
    input: InputBinding,
    onDismiss: () -> Unit,
    onSave: (InputBinding) -> Unit,
    onClear: () -> Unit,
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val spec = ActionCatalog.byId(input.action)
    var tap by remember { mutableStateOf(input.tap.toString()) }
    var hold by remember { mutableStateOf(input.hold.toString()) }
    var step by remember { mutableStateOf(input.step.toString()) }
    var deadzone by remember { mutableStateOf(input.deadzone.toString()) }
    var maxRate by remember { mutableStateOf(input.maxRate.toString()) }
    var curve by remember { mutableStateOf(input.curve) }
    var channel by remember { mutableStateOf(input.channel) }

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(c.bgSurface, RoundedCornerShape(12.dp))
                .border(1.dp, c.borderDefault, RoundedCornerShape(12.dp))
                .padding(16.dp)
        ) {
            Text(spec?.label ?: input.action, style = t.bodyMedium, color = c.textPrimary)
            Text(tr("按键：{key}", "key" to BindingStore.inputLabel(input.input)), style = t.hint, color = c.textHint)
            Spacer(Modifier.height(10.dp))
            when (spec?.valueKind) {
                ValueKind.RATIO -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumField(tr("短按比例"), tap, Modifier.weight(1f)) { tap = it }
                    NumField(tr("长按比例"), hold, Modifier.weight(1f)) { hold = it }
                }
                ValueKind.STEP -> NumField(tr("每次步数"), step, Modifier.fillMaxWidth()) { step = it }
                ValueKind.RATE -> Unit
                else -> Unit
            }
            if (spec?.analog == true) {
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumField(tr("死区"), deadzone, Modifier.weight(1f)) { deadzone = it }
                    NumField(tr("最大速率"), maxRate, Modifier.weight(1f)) { maxRate = it }
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("linear", "quadratic", "cubic").forEach { k ->
                        MiniChip(k, curve == k) { curve = k }
                    }
                }
            }
            // 扳机这类"一键两通道"的输入，必须让用户裁决，否则按一次触发两次
            if (isPairedInput(input.input)) {
                Spacer(Modifier.height(10.dp))
                Text(tr("通道"), style = t.caption, color = c.textTertiary)
                Spacer(Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        "auto" to tr("自动（数字优先）"),
                        "key" to tr("仅数字"),
                        "axis" to tr("仅模拟"),
                    ).forEach { (k, label) ->
                        MiniChip(label, channel == k) { channel = k }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onClear) { Text(tr("清除绑定"), color = c.danger) }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss) { Text(tr("取消"), color = c.textSecondary) }
                TextButton(onClick = {
                    onSave(
                        input.copy(
                            tap = tap.toFloatOrNull() ?: 0f,
                            hold = hold.toFloatOrNull() ?: 0f,
                            step = step.toIntOrNull() ?: 1,
                            deadzone = (deadzone.toFloatOrNull() ?: 0.12f).coerceIn(0f, 0.9f),
                            maxRate = (maxRate.toFloatOrNull() ?: 2.5f).coerceIn(0.1f, 20f),
                            curve = curve,
                            channel = channel
                        )
                    )
                }) { Text(tr("保存"), color = c.accentPrimary) }
            }
        }
    }
}

@Composable
private fun NumField(label: String, value: String, modifier: Modifier = Modifier, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label, style = SdrTheme.type.caption) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = modifier
    )
}

/**
 * 输入调试面板。
 *
 * 记录发生在映射解析**之前**，所以"按了没反应"的键同样会出现——这正是排查
 * 车机接听/挂断这类按键的唯一手段：先确认事件有没有到，再谈怎么映射。
 */
@Composable
private fun InputDebugPanel(
    events: List<InputDispatcher.RawEvent>,
    open: Boolean,
    onToggle: () -> Unit,
    onClear: () -> Unit,
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val scroll = rememberScrollState()

    // 新事件总是滚到最新一条
    LaunchedEffect(events.size) {
        if (events.isNotEmpty()) scroll.animateScrollTo(scroll.maxValue)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (open) Modifier.height(132.dp) else Modifier)
            .padding(top = 6.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // 收起时把最新一条挂在标题后面，不用展开也能确认"有没有收到"
            Text(
                if (open) tr("输入调试") else tr("输入调试 · ") + (events.lastOrNull()?.let { describe(it) } ?: tr("无事件")),
                style = t.caption,
                color = c.textTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (open) {
                TextButton(onClick = onClear) { Text(tr("清空"), style = t.hint, color = c.textSecondary) }
            }
            TextButton(onClick = onToggle) {
                Text(if (open) tr("收起") else tr("展开"), style = t.hint, color = c.accentPrimary)
            }
        }
        if (!open) return@Column
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(scroll)
        ) {
            if (events.isEmpty()) {
                Text(tr("等待输入事件…"), style = t.hint, color = c.textTertiary)
            }
            events.forEach { e ->
                Text(
                    describe(e),
                    style = t.hint,
                    color = if (e.mapped == null) c.textTertiary else c.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** 扳机类的"键 + 轴"双通道输入：LT/R2 与它们对应的 ABS_Z / ABS_RZ。 */
private fun isPairedInput(id: String): Boolean =
    id == "gamepad:BUTTON_L2" || id == "gamepad:BUTTON_R2" ||
        id.startsWith("gamepad:AXIS_2") || id.startsWith("gamepad:AXIS_5")

/** 一条原始事件的单行描述，展开列表与收起摘要共用。 */
private fun describe(e: InputDispatcher.RawEvent): String = buildString {
    append("#").append(e.seq).append("  ")
    append(e.source).append("  ")
    append(e.code).append("  ")
    append(e.action)
    append("  →  ")
    append(e.mapped ?: tr("未识别"))
}
