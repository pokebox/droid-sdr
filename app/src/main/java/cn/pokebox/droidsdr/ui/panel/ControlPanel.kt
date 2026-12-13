package cn.pokebox.droidsdr.ui.panel

import android.content.pm.PackageManager
import android.Manifest
import androidx.core.content.ContextCompat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Delete
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.geometry.Size
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.StateFlow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cn.pokebox.droidsdr.core.AudioEncoders
import cn.pokebox.droidsdr.core.BandPlan
import cn.pokebox.droidsdr.core.Bookmark
import cn.pokebox.droidsdr.core.ConnectionState
import cn.pokebox.droidsdr.core.CtcssTones
import cn.pokebox.droidsdr.core.DemodMode
import cn.pokebox.droidsdr.core.DeempMode
import cn.pokebox.droidsdr.core.FreqFormat
import cn.pokebox.droidsdr.core.channelSetSummary
import cn.pokebox.droidsdr.core.vfosInView
import cn.pokebox.droidsdr.core.recordingElapsed
import cn.pokebox.droidsdr.core.Kind
import cn.pokebox.droidsdr.core.RecordingFiles
import cn.pokebox.droidsdr.core.RecordStorage
import cn.pokebox.droidsdr.core.SdrController
import cn.pokebox.droidsdr.core.STEP_STEPS_HZ
import cn.pokebox.droidsdr.core.SdrUiState
import cn.pokebox.droidsdr.core.stepLabel
import cn.pokebox.droidsdr.core.VfoState
import cn.pokebox.droidsdr.core.normalizeDb
import cn.pokebox.droidsdr.core.VFO_COLORS
import cn.pokebox.droidsdr.core.vfoColorOf
import cn.pokebox.droidsdr.ui.drawer.ChipRow
import cn.pokebox.droidsdr.ui.drawer.ChipScrollRow
import cn.pokebox.droidsdr.ui.theme.NumericFontFamily
import cn.pokebox.droidsdr.ui.theme.SdrColors
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.round
import kotlin.math.roundToInt

/**
 * 大字号频率读数 + 步进 + 直接输入。
 *
 * 读数是最显眼的元素：调台时眼睛盯着的是频率，不是频谱。
 * 分级字号（MHz 整数 / kHz 小数）让"跨频段"和"细调"都能一眼读出来。
 */
@Composable
fun FrequencyHeader(
    state: SdrUiState,
    controller: SdrController,
    modifier: Modifier = Modifier,
    /** 横屏没有独立标题栏，菜单按钮并进这一行的末尾。 */
    trailing: (@Composable () -> Unit)? = null
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val adsbMode = state.adsbMode
    val vfo = state.selectedVfo
    // ADS-B 不是一条通道：它占满整个 2 MSPS 带宽，所有 VFO 都在带外。
    // 此时顶部必须显示 1090 MHz，否则"顶部 433.7 / 频谱 1089–1091M"自相矛盾。
    val hz = if (adsbMode) SdrController.ADSB_FREQ_HZ else (vfo?.freqHz ?: state.view.centerHz)
    val parts = FreqFormat.forDisplay(hz)
    val freqColor = when {
        adsbMode -> c.accentPrimary
        vfo != null -> vfoColorOf(vfo.slot, vfo.colorIndex)
        else -> c.textPrimary
    }

    // 粒度属于通道，不是全局：多通道时一路广播(100k)、一路对讲(12.5k) 是常态
    val stepHz = vfo?.stepHz ?: 1_000L
    var editing by remember { mutableStateOf(false) }
    // 只有"既有选中通道、又已解锁"才算可调。
    // 只看 selectedVfo 不够：通道全部锁定时它仍然非空，但任何写入都会被 canEdit 拒掉，
    // 表现就是"对话框能开、点跳转没反应"。
    val editable = !adsbMode && vfo != null && state.editingVfoId == vfo.id
    // 对话框开着的时候通道被锁定/拔掉，就把它收掉，别留一个点了没反应的框
    LaunchedEffect(editable) { if (!editable) editing = false }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            // 直接点频率数字就能编辑 —— 比角落里那个铅笔符号符合直觉。
            // 不可调时整块不响应点击（不是弹个用不了的框）。
            Row(
                verticalAlignment = Alignment.Bottom,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .clickable(
                        enabled = editable,
                        onClickLabel = if (editable) "输入频率" else "没有可调的通道"
                    ) { editing = true }
                    .padding(horizontal = 2.dp, vertical = 1.dp)
            ) {
                Text(
                    text = parts.major,
                    color = freqColor,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
                Text(
                    text = "." + parts.minor,
                    color = freqColor,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    modifier = Modifier.padding(bottom = 3.dp)
                )
                Text(
                    text = " " + parts.unit,
                    color = c.textTertiary,
                    style = t.caption,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
                val modeLabel = if (adsbMode) "ADS-B" else vfo?.mode?.label
                if (modeLabel != null) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = modeLabel,
                        color = if (adsbMode) c.accentPrimary else c.textSecondary,
                        style = t.caption,
                        modifier = Modifier.padding(bottom = 4.dp)
                    )
                }
            }
            Text(
                text = if (adsbMode) {
                    "全带宽 ${FreqFormat.bandwidth(state.sampleRateHz)} · ADS-B 解调中 · 音频通道已暂停"
                } else {
                    buildString {
                        append("带宽 ").append(vfo?.let { FreqFormat.bandwidth(it.bandwidthHz) } ?: "—")
                        append(" · 跨度 ").append(FreqFormat.bandwidth(state.view.spanHz.toInt()))
                        append(" · ").append(FreqFormat.sampleRate(state.sampleRateHz))
                    }
                },
                color = c.textTertiary,
                style = t.caption,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        if (adsbMode) {
            // 这里的频率不是"调谐目标"，步进/直接输入都没有意义，换成退出入口
            TextButton(onClick = { controller.setAdsbEnabled(false) }) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = null,
                    tint = c.textSecondary,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(Modifier.width(4.dp))
                Text("退出 ADS-B", style = t.caption, color = c.textSecondary)
            }
        } else {
            // 下面这一排都在"写当前通道"：没有可调通道时一律置灰。
            // 以前它们只是静默 no-op，点下去什么都不发生，看起来像程序坏了。
            val hasVfo = editable
            // 步进选择（写入当前通道）
            StepSelector(stepHz, enabled = hasVfo) { vfo?.let { v -> controller.setVfoStep(v.id, it) } }
            Spacer(Modifier.width(6.dp))
            StepButton("−", enabled = hasVfo) { vfo?.let { controller.stepVfo(it.id, -stepHz) } }
            Spacer(Modifier.width(4.dp))
            StepButton("+", enabled = hasVfo) { vfo?.let { controller.stepVfo(it.id, stepHz) } }
        }
        trailing?.invoke()
    }

    if (editing) {
        // 编辑框只填有效位：107.510000 → 107.51，100.000000 → 100。
        // 主界面读数仍是 6 位小数，这里只是省掉用户删一串 0 的力气。
        var text by remember { mutableStateOf(FreqFormat.editText(hz)) }
        // 确认才跳。以前在 isError 里顺手调了 parseAndGoto —— composition 里的副作用，
        // 每敲一个字符就真跳一次频，从 470 删到 100 会一路跳到 47、4、1。
        val commit: () -> Unit = {
            if (controller.parseAndGoto(text)) editing = false
        }
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text("输入频率") },
            text = {
                Column {
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        singleLine = true,
                        label = { Text("MHz / kHz / Hz") },
                        // 纯解析，不动频率：只用来标红非法输入
                        isError = text.isNotBlank() && controller.parseHz(text) == null,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { commit() })
                    )
                    Text(
                        "回车或「跳转」生效；支持单位后缀（145.5 MHz、433920 kHz）。",
                        style = t.hint,
                        color = c.textHint,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            },
            confirmButton = {
                // 通道可能在对话框开着的时候被锁定/移除，这时不能让它看起来能点
                TextButton(onClick = commit, enabled = editable) { Text("跳转") }
            },
            dismissButton = { TextButton(onClick = { editing = false }) { Text("取消") } }
        )
    }
}

@Composable
private fun StepButton(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    val c = SdrTheme.colors
    Box(
        modifier = Modifier
            .size(36.dp)
            .background(c.bgSurfaceRaised, RoundedCornerShape(6.dp))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            color = if (enabled) c.textPrimary else c.textDisabled,
            fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun StepSelector(stepHz: Long, enabled: Boolean = true, onSelect: (Long) -> Unit) {
    val c = SdrTheme.colors
    var open by remember { mutableStateOf(false) }
    Box {
        Box(
            modifier = Modifier
                .height(36.dp)
                .background(c.bgSurfaceRaised, RoundedCornerShape(6.dp))
                .clickable(enabled = enabled) { open = true }
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                stepLabel(stepHz),
                color = if (enabled) c.textSecondary else c.textDisabled,
                fontSize = 11.sp
            )
        }
        androidx.compose.material3.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            STEP_STEPS_HZ.forEach { o ->
                androidx.compose.material3.DropdownMenuItem(
                    text = {
                        Text(
                            stepLabel(o),
                            color = if (o == stepHz) c.accentPrimary else c.textPrimary
                        )
                    },
                    onClick = { onSelect(o); open = false }
                )
            }
        }
    }
}



/**
 * VFO 选择条。
 *
 * 多通道时这块是"哪一路在响"的唯一入口：点选切换、×删除、+新增。
 * 序号与颜色和瀑布上的标记一一对应。
 */
@Composable
fun VfoStrip(
    state: SdrUiState,
    controller: SdrController,
    /** 20fps 的实时电平（vfoId → dBFS）；为空时回落到 state 里的 200ms 快照。 */
    levels: Map<Int, Float> = emptyMap(),
    modifier: Modifier = Modifier
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    var showGroups by remember { mutableStateOf(false) }
    val groupsState by controller.channelGroups.collectAsStateWithLifecycle()
    // 只有当前通道还和分组一致时才算"处在这一组"：删过通道、改过频率之后
    // 还挂着分组名，会让人以为已经切换过去了
    val matchedGroupId = groupsState.groups
        .firstOrNull { it.id == groupsState.activeId && it.matches(state.vfos) }?.id
    // 临时组只在"通道还是建组时那一套"时才算数，否则 chip 会撒一个"临时组"的谎
    val tempGroup = groupsState.temp?.takeIf { it.group.matches(state.vfos) }
    Row(
        modifier = modifier
            .fillMaxWidth()
            // 通道多了要能滑：原来是一行固定 Row，第 3 个通道就把「+」挤出屏幕、
            // 末尾的通道还会被压扁（Row 会均分超出部分）。
            // 横向滚动里子项拿到无限宽度，chip 保持自身尺寸，最右边始终能划到「+」。
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (state.adsbMode) {
            // ADS-B 占满整个 2 MSPS 带宽，通道的调谐点都在带外，留着 chip 只会让人以为
            // "还能听"。这里直接换成一句说明，退出 ADS-B 后通道原样回来。
            Text(
                text = "ADS-B 占用 1089–1091 MHz 全带宽，音频通道已暂停",
                style = t.caption,
                color = c.textHint,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp)
            )
            return@Row
        }
        state.vfos.forEach { v ->
            VfoChip(
                vfo = v,
                selected = v.id == state.selectedVfoId,
                editing = v.id == state.editingVfoId,
                liveDb = levels[v.id] ?: v.levelDb,
                onClick = { controller.toggleEditingVfo(v.id) },
                onRemove = { controller.removeVfo(v.id) }
            )
        }
        Box(
            modifier = Modifier
                .size(32.dp)
                .background(c.bgSurfaceRaised, RoundedCornerShape(6.dp))
                .clickable(enabled = state.vfos.size < SdrController.MAX_VFOS) { controller.addVfo() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Default.Add,
                contentDescription = "新增 VFO",
                tint = if (state.vfos.size < SdrController.MAX_VFOS) c.textSecondary else c.textDisabled,
                modifier = Modifier.size(18.dp)
            )
        }

        // 分组入口：不同频段常要换整套通道，逐条改频率太慢，这里一键整组切换
        Box(
            modifier = Modifier
                .height(32.dp)
                .background(
                    if (matchedGroupId != null || tempGroup != null) {
                        c.accentPrimary.copy(alpha = 0.16f)
                    } else {
                        c.bgSurfaceRaised
                    },
                    RoundedCornerShape(6.dp)
                )
                .clickable(onClickLabel = "通道分组") { showGroups = true }
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = tempGroup?.group?.name
                    ?: groupsState.groups.firstOrNull { it.id == matchedGroupId }?.name
                    ?: "分组",
                style = t.caption,
                color = if (matchedGroupId != null || tempGroup != null) c.accentPrimary else c.textSecondary,
                fontSize = 11.sp,
                maxLines = 1
            )
        }
    }

    if (showGroups) {
        val canUse = state.connection == ConnectionState.Connected && !state.adsbMode
        // 画面内通道：和"建临时组"用的是同一个判定，避免按钮上写着 3 条、点下去变 2 条
        val visibleFreqs = vfosInView(state.vfos, state.view).map { it.freqHz }
        ChannelGroupDialog(
            // 只有真正匹配的那一组才显示"当前"标记
            state = groupsState.copy(activeId = matchedGroupId),
            currentSummary = channelSetSummary(state.vfos.map { it.freqHz }),
            enabled = canUse,
            visibleSummary = if (visibleFreqs.isEmpty()) null else channelSetSummary(visibleFreqs),
            onSave = { name -> controller.saveChannelGroup(name) },
            onUpdate = { id -> controller.saveChannelGroup(currentName(groupsState, id), replaceId = id) },
            onApply = { id -> controller.applyChannelGroup(id) },
            onDelete = { id -> controller.deleteChannelGroup(id) },
            onCreateTemp = { controller.createTempGroupFromView() },
            onDiscardTemp = { controller.discardTempGroup() },
            onSaveTempAs = { name -> controller.saveTempGroupAs(name) },
            onSaveTempTo = { id -> controller.saveTempGroupTo(id) },
            onDismiss = { showGroups = false }
        )
    }
}

/** 覆盖保存时沿用原分组名（弹层没有单独的改名输入）。 */
private fun currentName(state: SdrController.ChannelGroupsState, id: String): String =
    state.groups.firstOrNull { it.id == id }?.name ?: "分组"

@Composable
private fun VfoChip(
    vfo: VfoState,
    /** 面板里显示的是它（不一定可编辑）。 */
    selected: Boolean,
    /** 20fps 的实时电平：状态点要跟着声音动，不能用 200ms 的快照。 */
    liveDb: Float = vfo.levelDb,
    /** 它是当前"解锁可改"的那一个。 */
    editing: Boolean,
    onClick: () -> Unit,
    onRemove: () -> Unit
) {
    val c = SdrTheme.colors
    val color = vfoColorOf(vfo.slot, vfo.colorIndex)
    Row(
        modifier = Modifier
            .height(32.dp)
            .background(if (editing) c.bgSelected else c.bgSurface, RoundedCornerShape(6.dp))
            // 边框宽度恒定：改宽度会让 chip 尺寸变化，解锁/上锁时整条通道条会横向抖一下
            .border(
                width = 1.5.dp,
                color = when {
                    editing -> color                       // 可编辑：实色边框
                    selected -> c.borderSubtle
                    else -> c.borderSubtle.copy(alpha = 0.6f)
                },
                shape = RoundedCornerShape(6.dp)
            )
            .clickable(onClick = onClick)
            .padding(start = 8.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // 静噪关断时这一路没有输出，喇叭应该显示成"没声"而不是跟着信号强度发亮
        val rfSqOn = vfo.rfSquelchDb > -119f
        val rfSqClosed = rfSqOn && vfo.rfLevelDb < vfo.rfSquelchDb
        Text(
            text = "${vfo.slot + 1}",
            color = color,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold
        )
        // 录音指示：只有录音时才出现（发声状态已经由下面的喇叭颜色表达了）
        if (vfo.recording) {
            Spacer(Modifier.width(4.dp))
            Box(
                Modifier
                    .size(6.dp)
                    .background(c.warning, CircleShape)
            )
        }
        Spacer(Modifier.width(4.dp))
        Text(vfo.mode.label, color = if (selected) c.textPrimary else c.textSecondary, fontSize = 11.sp)
        Spacer(Modifier.width(6.dp))
        Text(
            FreqFormat.compact(vfo.freqHz, 3),
            color = if (selected) c.textSecondary else c.textTertiary,
            fontSize = 10.sp
        )
        // 喇叭 = 静音状态 + 输出电平（原先这里是锁）。
        // 静音时画静音图标并变灰；否则画喇叭，颜色从暗灰（无声/静噪关断）经绿到琥珀（接近满度）。
        Spacer(Modifier.width(3.dp))
        Box(modifier = Modifier.size(16.dp), contentAlignment = Alignment.Center) {
            if (vfo.muted) {
                Icon(
                    Icons.Default.VolumeOff,
                    contentDescription = "已静音",
                    tint = c.textDisabled,
                    modifier = Modifier.size(14.dp)
                )
            } else {
                Icon(
                    Icons.Default.VolumeUp,
                    contentDescription = "未静音",
                    tint = speakerTint(if (rfSqClosed) -140f else liveDb),
                    modifier = Modifier.size(14.dp)
                )
            }
        }
        // 选中 → ×（关掉这一路）；未选中 → 锁（它不是当前可调的那一路）。
        // 两个状态都装在 24dp 的盒子里，切换时 chip 宽度不变，通道条不会跟着抖。
        Spacer(Modifier.width(2.dp))
        Box(
            modifier = Modifier
                .size(24.dp)
                .clickable(enabled = selected) { onRemove() },
            contentAlignment = Alignment.Center
        ) {
            if (selected) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = "删除",
                    tint = c.textTertiary,
                    modifier = Modifier.size(13.dp)
                )
            } else {
                Icon(
                    Icons.Default.Lock,
                    contentDescription = "未选中（锁定）",
                    tint = c.textHint,
                    modifier = Modifier.size(13.dp)
                )
            }
        }
    }
}

/**
 * 喇叭的颜色 = 这一路的输出电平。
 *
 * 暗灰（-70dB 以下，实际就是没声）→ 绿（正常说话）→ 琥珀（接近满度，该调小音量了）。
 * 用颜色而不是数字，是因为通道条上只有 14dp 的位置，一眼扫过去要能看出"哪一路在响"。
 */
@Composable
private fun speakerTint(db: Float): Color {
    val c = SdrTheme.colors
    val v = normalizeDb(db, -70f, -10f)
    return when {
        v <= 0.02f -> c.textTertiary
        v < 0.7f -> lerp(c.textTertiary, c.success, v / 0.7f)
        else -> lerp(c.success, c.warning, ((v - 0.7f) / 0.3f).coerceIn(0f, 1f))
    }
}

/**
 * 当前 VFO 的解调面板。
 *
 * 参数集合：模式、带宽、静噪、音量、去加重。
 * 没有 AGC 开关（AGC 是各解调器内部实现，暴露出来只会误导）。
 */
@Composable
fun VfoPanel(
    state: SdrUiState,
    controller: SdrController,
    modifier: Modifier = Modifier
) {
    val vfo = state.selectedVfo
    if (vfo == null) {
        EmptyHint("未连接。菜单 → 设备 → 连接。")
        return
    }

    Column(modifier = modifier.verticalScroll(rememberScrollState())) {
        // 发射放最上面：按住说话是最"即时"的动作，用户不看别的参数也要先能按到它。
        // 只在对讲类模式（NFM/WFM/AM/DSB）**且源能发射**时出现——
        // USB/LSB/CW/RAW 没有对应的调制器，RSP1/RTL-SDR 没有发射链路，
        // 显示一个必然失败的按钮比不显示更糟。
        // 总开关关着时整块不出现：发射是受管制的动作，默认不可见。
        if (supportsTx(vfo.mode) && state.source.canTransmit && state.txEnabled) {
            TxSectionVfo(state, controller)
        }
        PanelSection("解调模式") {
            // 频段表自动选模式：用 NFM 去听 200kHz 宽的调频广播只会听到噪声，
            // 这类"听不到"经常被误判成频率不对，所以给个开关让它自动对齐。
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(
                    checked = state.autoBandPlan,
                    onCheckedChange = { controller.setAutoBandPlan(it) },
                    colors = SwitchDefaults.colors(checkedTrackColor = SdrTheme.colors.accentPrimary)
                )
                Spacer(Modifier.width(10.dp))
                Column {
                    Text("按频段自动选模式", color = SdrTheme.colors.textPrimary, style = SdrTheme.type.body)
                    // 有推荐就一并说清用哪个模式；没有推荐就只报频段，不额外解释。
                    val recMode = BandPlan.modeFor(vfo.freqHz)
                    val bandName = BandPlan.nameFor(vfo.freqHz)
                    Text(
                        when {
                            bandName != null && recMode != null ->
                                "$bandName 频段 · 推荐 ${recMode.label}"
                            bandName != null -> "$bandName 频段"
                            recMode != null -> "推荐 ${recMode.label}"
                            else -> "当前频段无推荐"
                        },
                        style = SdrTheme.type.hint,
                        color = SdrTheme.colors.textHint
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            ModeGrid(vfo.mode) { controller.setVfoMode(vfo.id, it) }
            // 上面没有发射分区时，这里要解释"为什么没有"——否则用户会以为是 bug
            if (!supportsTx(vfo.mode)) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "USB/LSB/CW/RAW 仅接收。",
                    style = SdrTheme.type.hint,
                    color = SdrTheme.colors.textHint
                )
            } else if (!state.source.canTransmit) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "${state.source.kind.displayName} 仅接收，无发射链路。",
                    style = SdrTheme.type.hint,
                    color = SdrTheme.colors.textHint
                )
            }
        }
        PanelSection("带宽") {
            val minBw = vfo.mode.minBw
            val maxBw = vfo.mode.maxBw
            ValueSlider(
                title = "带宽",
                value = vfo.bandwidthHz.toFloat(),
                range = minBw.toFloat()..maxBw.toFloat(),
                step = bandwidthStep(vfo.mode),
                label = FreqFormat.bandwidth(vfo.bandwidthHz),
                enabled = minBw != maxBw,
                disabledHint = "RAW 固定 48 kHz（跟随采样率）",
                hint = "${FreqFormat.bandwidth(minBw)} – ${FreqFormat.bandwidth(maxBw)} · 可调范围",
                onChange = { controller.setVfoBandwidth(vfo.id, it.roundToInt()) }
            )
            // 带宽到顶时通道滤波器会把邻台一起放进来（WFM 250k 时通道 ±122.5k，
            // 而电台间隔只有 100k）。这时听到"两种声音"不是模式的问题，是带宽的问题。
            if (maxBw > minBw && vfo.bandwidthHz >= maxBw * 95 / 100) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "接近模式上限，邻道将并入解调；可收窄带宽。",
                    style = SdrTheme.type.hint,
                    color = SdrTheme.colors.warning
                )
            }
        }

        PanelSection("音量") {
            ValueSlider(
                title = "音量",
                value = vfo.volume,
                range = 0f..1f,
                label = "${(vfo.volume * 100).toInt()}%",
                step = 0.01f,
                onChange = { controller.setVfoVolume(vfo.id, it) }
            )
            // 两条电平：通道电平看"解调出多强"（静音时也在动），输出电平看"实际多响"。
            // 两条都走快档（25fps），并排放着才不会一条在动、一条像卡住。
            Spacer(Modifier.height(8.dp))
            LiveLevelBar("通道电平", controller.rawLevels, vfo.id, vfo.rawLevelDb, muted = false)
            Spacer(Modifier.height(6.dp))
            LiveLevelBar("输出电平", controller.levels, vfo.id, vfo.levelDb, muted = vfo.muted)
            // 静音 ≠ 静噪：静音只关扬声器，解调与录制照常，所以能"静音 + 后台录音"
            // 整行可点：开关本体在手机上太小，手指容易点到旁边的文字上
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { controller.setVfoMuted(vfo.id, !vfo.muted) }
            ) {
                Switch(
                    checked = vfo.muted,
                    onCheckedChange = null,
                    colors = SwitchDefaults.colors(checkedTrackColor = SdrTheme.colors.accentPrimary)
                )
                Spacer(Modifier.width(10.dp))
                Column {
                    Text(
                        if (vfo.muted) "已静音（不影响录制）" else "静音",
                        color = SdrTheme.colors.textPrimary,
                        style = SdrTheme.type.body
                    )
                    Text(
                        // 260dp 宽的左栏只放得下两行：原文 23 字会折到第三行，
                        // 而开关行的行高按两行给，第三行直接被裁掉
                        "仅停扬声器，录制继续",
                        style = SdrTheme.type.hint,
                        color = SdrTheme.colors.textHint,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            // 输出延迟：想让声音"晚一点"出来（对齐别的信号源、或者只延迟听）。
            // 默认关闭——不开的时候不占内存也不占版面。
            val delayOn = vfo.delayMs > 0
            Spacer(Modifier.height(10.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        controller.setVfoDelay(vfo.id, if (delayOn) 0 else DEFAULT_DELAY_MS)
                    }
            ) {
                Switch(
                    checked = delayOn,
                    onCheckedChange = null,
                    colors = SwitchDefaults.colors(checkedTrackColor = SdrTheme.colors.accentPrimary)
                )
                Spacer(Modifier.width(10.dp))
                Column {
                    Text("输出延迟", color = SdrTheme.colors.textPrimary, style = SdrTheme.type.body)
                    Text(
                        if (delayOn) "${delayLabel(vfo.delayMs)} · 仅延迟扬声器，录音不受影响" else "关闭",
                        style = SdrTheme.type.hint,
                        color = SdrTheme.colors.textHint
                    )
                }
            }
            if (delayOn) {
                // 10ms~20s 跨三个数量级，必须用对数滑条，线性的话前 1% 就占掉一半行程。
                // 对数映射下 step=0 保持连续：量化会破坏对数的"每格都是固定比例"性质。
                ValueSlider(
                    title = "输出延迟",
                    value = delayToSlider(vfo.delayMs),
                    range = 0f..1f,
                    label = delayLabel(vfo.delayMs),
                    step = 0f,
                    hint = "仅延迟扬声器，录音不受影响",
                    onChange = { controller.setVfoDelay(vfo.id, sliderToDelay(it)) }
                )
            }
        }
        // 静噪：关 / 功率 / CTCSS 静音 / CTCSS 解码。
        // 控件常显、不折叠：调台时这一组几乎每次都要碰。
        val sqMode = vfo.squelchMode
        val sqAllowed = vfo.mode != DemodMode.CW && vfo.mode != DemodMode.RAW
        if (sqAllowed) {
            PanelSection("静噪") {
                ChipScrollRow(
                    options = listOf(0, 1, 2, 3),
                    current = sqMode,
                    labelOf = { SQ_MODE_LABELS[it] },
                    onSelect = { controller.setVfoSquelchMode(vfo.id, it) }
                )
                if (sqMode == 1) {
                    Spacer(Modifier.height(6.dp))
                    // 这个指标是 `10log10(平均幅度)`（幅度 dB，不是功率 dB），
                    // 实际量级只有 -20…0 dB：滑杆若用 -100…0，96% 的行程都在无效区，
                    // 手机上最后几 dB 按不准，表现就是“拉到满也不静噪”。
                    // 判决逻辑与量纲不变，只把滑杆行程收到实际可用区间。
                    Text(
                        "当前 ${FreqFormat.db(vfo.rfLevelDb)}",
                        style = SdrTheme.type.hint,
                        color = SdrTheme.colors.textHint
                    )
                    ValueSlider(
                        title = "门限",
                        value = vfo.rfSquelchDb,
                        range = -60f..0f,
                        label = FreqFormat.db(vfo.rfSquelchDb),
                        step = 0.1f,
                        marker = vfo.rfLevelDb,
                        onChange = { controller.setVfoRfSquelch(vfo.id, it) }
                    )
                }
                if (sqMode == 2 || sqMode == 3) {
                    Spacer(Modifier.height(6.dp))
                    // Any + 51 个标准音调；顺序与 native 的 ctcss_squelch.h 一致
                    ChipScrollRow(
                        options = listOf(CtcssTones.ANY) + CtcssTones.HZ.indices.toList(),
                        current = if (sqMode == 3) CtcssTones.ANY else vfo.ctcssTone,
                        enabled = sqMode == 2,
                        labelOf = { CtcssTones.label(it) },
                        onSelect = { controller.setVfoCtcssTone(vfo.id, it) }
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        when {
                            sqMode == 3 -> "仅解码：检测到 ${CtcssTones.label(vfo.ctcssDetected)}"
                            vfo.ctcssDetected == vfo.ctcssTone ->
                                "检测到 ${CtcssTones.label(vfo.ctcssDetected)}，已放行"
                            vfo.ctcssDetected == CtcssTones.NONE -> "未检测到音调，已静音"
                            else -> "检测到 ${CtcssTones.label(vfo.ctcssDetected)}，与所选不符"
                        },
                        style = SdrTheme.type.hint,
                        color = SdrTheme.colors.textHint
                    )
                }
            }
        }
        // IF 降噪：只对 NFM/WFM 开放。
        // NFM 可选预设（NOAA APT / Voice / Narrow Band），WFM 在 native 固定 Broadcast。
        if (vfo.mode == DemodMode.NFM || vfo.mode == DemodMode.WFM) {
            PanelSection("IF 降噪") {
                ToggleRow(
                    "IF Noise Reduction",
                    if (vfo.ifNrOn) "只放行最强谱线，压噪明显但会削掉弱分量" else "关",
                    vfo.ifNrOn
                ) { controller.setVfoIfNr(vfo.id, it, vfo.ifNrPreset) }
                if (vfo.mode == DemodMode.NFM) {
                    ChipScrollRow(
                        options = IFNR_PRESETS.indices.toList(),
                        current = vfo.ifNrPreset,
                        labelOf = { IFNR_PRESETS[it] },
                        hint = "预设分别对应 9 / 15 / 31 点滑窗。",
                        onSelect = { controller.setVfoIfNr(vfo.id, vfo.ifNrOn, it) }
                    )
                }
            }
        }
        // ---- WFM 专属：立体声 / 低通 / 高通 / RDS ----
        if (vfo.mode == DemodMode.WFM) {
            PanelSection("WFM 解码") {
                ToggleRow(
                    "立体声",
                    if (vfo.stereo) "19 kHz 导频 + 38 kHz 差信号" else "强制单声道；弱信号更干净",
                    vfo.stereo
                ) { controller.setVfoStereo(vfo.id, it) }
                ToggleRow(
                    "音频低通",
                    if (vfo.lowPass) "解调后 15 kHz 低通，滤除导频与 RDS" else "关",
                    vfo.lowPass
                ) { controller.setVfoLowPass(vfo.id, it) }
                // 这一项以前是常开的，等于给所有广播强行加了 300 Hz 砖墙高通，
                // 200 Hz 以下被削掉上百 dB —— "声音单薄、没低音"就是这么来的。
                ToggleRow(
                    "300 Hz 高通",
                    if (vfo.highPass) "开启：低频衰减" else "关（音乐节目建议关闭）",
                    vfo.highPass
                ) { controller.setVfoHighPass(vfo.id, it) }
                ToggleRow(
                    "RDS 解码",
                    if (vfo.rds) "解析 57 kHz 副载波：台名与文本" else "关",
                    vfo.rds
                ) { controller.setVfoRds(vfo.id, it) }

                if (vfo.rds) {
                    val r = vfo.rdsInfo
                    Spacer(Modifier.height(8.dp))
                    when {
                        !r.any -> Text(
                            "等待 RDS 组…（该台可能无 RDS 或信号不足）",
                            style = SdrTheme.type.hint,
                            color = SdrTheme.colors.textHint
                        )
                        else -> Column {
                            if (r.psValid) {
                                Text(
                                    r.ps.trim(),
                                    style = SdrTheme.type.body,
                                    color = SdrTheme.colors.textPrimary
                                )
                            }
                            if (r.rtValid && r.radioText.isNotBlank()) {
                                Text(
                                    r.radioText.trim(),
                                    style = SdrTheme.type.caption,
                                    color = SdrTheme.colors.textSecondary
                                )
                            }
                            val meta = listOfNotNull(
                                if (r.piValid) "PI ${r.pi}" else null,
                                if (r.ptyValid) r.pty else null
                            )
                            if (meta.isNotEmpty()) {
                                Text(
                                    meta.joinToString(" · "),
                                    style = SdrTheme.type.caption,
                                    color = SdrTheme.colors.textTertiary
                                )
                            }
                        }
                    }
                }
            }
        }
        // ---- NFM 专属：解调器低通，默认开 ----
        if (vfo.mode.nfmLowPassEditable) {
            PanelSection("NFM") {
                ToggleRow(
                    "解调器低通",
                    if (vfo.nfmLowPass) "3 kHz 低通" else "关闭：噪声增大，弱信号可懂度可能提升",
                    vfo.nfmLowPass
                ) { controller.setVfoNfmLowPass(vfo.id, it) }
            }
        }
        // ---- AM / SSB / CW 的 AGC ----
        if (vfo.mode.agcEditable) {
            PanelSection("AGC") {
                if (vfo.mode.carrierAgcEditable) {
                    ToggleRow(
                        "载波 AGC",
                        if (vfo.carrierAgc) "按载波电平；强弱台音量一致"
                        else "按音频电平",
                        vfo.carrierAgc
                    ) { controller.setVfoCarrierAgc(vfo.id, it) }
                    Spacer(Modifier.height(8.dp))
                }
                ValueSlider(
                    title = "攻击时间",
                    value = vfo.agcAttackMs,
                    range = 1f..200f,
                    step = 1f,
                    label = "${vfo.agcAttackMs.toInt()} ms",
                    hint = "强信号衰减速率；过小产生呼吸效应",
                    onChange = { controller.setVfoAgcAttack(vfo.id, it) }
                )
                Spacer(Modifier.height(12.dp))
                ValueSlider(
                    title = "释放时间",
                    value = vfo.agcDecayMs,
                    range = 1f..20f,
                    step = 1f,
                    label = "${vfo.agcDecayMs.toInt()} ms",
                    hint = "弱信号恢复速率；过小放大底噪",
                    onChange = { controller.setVfoAgcDecay(vfo.id, it) }
                )
                if (vfo.mode.cwToneEditable) {
                    Spacer(Modifier.height(12.dp))
                    ValueSlider(
                        title = "侧音频率",
                        value = vfo.cwToneHz.toFloat(),
                        range = 250f..1250f,
                        step = 10f,
                        label = "${vfo.cwToneHz} Hz",
                        hint = "CW 拍频；仅改变音调，不影响中心频率",
                        onChange = { controller.setVfoCwTone(vfo.id, it.toInt()) }
                    )
                }
            }
        }
        // ---- 噪声抑制 + 通道颜色 ----
        // 放在解调参数之后、去加重之前：这两项对任何模式都成立，不属于某个解调器的私有参数。
        PanelSection("噪声抑制") {
            val c = SdrTheme.colors
            val t = SdrTheme.type
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { controller.setVfoNoiseBlanker(vfo.id, !vfo.noiseBlanker) }
            ) {
                Switch(
                    checked = vfo.noiseBlanker,
                    onCheckedChange = null,
                    colors = SwitchDefaults.colors(checkedTrackColor = c.accentPrimary)
                )
                Spacer(Modifier.width(10.dp))
                Column {
                    Text("脉冲噪声抑制", style = t.controlLabel, color = c.textPrimary)
                    Text(
                        "抑制脉冲干扰（点火、开关电源）；对连续噪声无效",
                        style = t.hint,
                        color = c.textHint
                    )
                }
            }
            if (vfo.noiseBlanker) {
                Spacer(Modifier.height(10.dp))
                ValueSlider(
                    title = "强度",
                    value = vfo.noiseBlankerLevel,
                    range = 1.5f..8f,
                    step = 0.1f,
                    label = String.format(java.util.Locale.US, "%.1f", vfo.noiseBlankerLevel),
                    hint = "数值越小压缩越强；过强产生空洞感",
                    onChange = { controller.setVfoNoiseBlankerLevel(vfo.id, it) }
                )
            }

            // AM 降噪：谱减针对的是解调后的稳态宽带底噪，短波广播最明显。
            // 只对 AM 露出——FM 的噪声是限幅后的调幅噪声、SSB 是语音，
            // 同一套噪声估计套上去只会伤信号。
            if (vfo.mode == DemodMode.AM) {
                Spacer(Modifier.height(14.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { controller.setVfoAmSync(vfo.id, !vfo.amSync) }
                ) {
                    Switch(
                        checked = vfo.amSync,
                        onCheckedChange = null,
                        colors = SwitchDefaults.colors(checkedTrackColor = c.accentPrimary)
                    )
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text("同步检波", style = t.controlLabel, color = c.textPrimary)
                        Text(
                            "消除包络检波的刺耳失真与忽闷忽亮；弱台锁不住时关掉",
                            style = t.hint,
                            color = c.textHint
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            val next = if (vfo.amNrLevel > 0f) 0f else 0.5f
                            controller.setVfoAmNr(vfo.id, next)
                        }
                ) {
                    Switch(
                        checked = vfo.amNrLevel > 0f,
                        onCheckedChange = null,
                        colors = SwitchDefaults.colors(checkedTrackColor = c.accentPrimary)
                    )
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text("AM 降噪", style = t.controlLabel, color = c.textPrimary)
                        Text(
                            "压低短波广播的稳态底噪；压太狠音乐节目会发闷",
                            style = t.hint,
                            color = c.textHint
                        )
                    }
                }
                if (vfo.amNrLevel > 0f) {
                    Spacer(Modifier.height(10.dp))
                    // 两种实现的取舍不一样，让用户自己选：
                    // 维纳对所有节目安全；RNNoise 是"语音提取"，音乐会被削薄。
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("算法", style = t.controlLabel, color = c.textSecondary)
                        Spacer(Modifier.width(12.dp))
                        listOf(0 to "经典（通用）", 1 to "AI 语音").forEach { (mode, label) ->
                            val on = vfo.amNrMode == mode
                            Text(
                                label,
                                style = t.label,
                                color = if (on) c.accentPrimary else c.textHint,
                                modifier = Modifier
                                    .clickable {
                                        controller.setVfoAmNr(vfo.id, vfo.amNrLevel, mode)
                                    }
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                    Text(
                        if (vfo.amNrMode == 1) "按人声模型压制非语音成分：新闻/谈话很强，音乐台会变薄"
                        else "按噪声谱压制：对音乐与语音都安全，弱台改善约 6–8 dB",
                        style = t.hint,
                        color = c.textHint
                    )
                    Spacer(Modifier.height(10.dp))
                    ValueSlider(
                        title = "降噪强度",
                        value = vfo.amNrLevel,
                        range = 0.1f..1f,
                        step = 0.05f,
                        label = "${(vfo.amNrLevel * 100).toInt()}%",
                        hint = "越高底噪越干净；AI 模式下过高会削掉人声尾音",
                        onChange = { controller.setVfoAmNr(vfo.id, it) }
                    )
                }
            }
        }

        PanelSection("通道颜色") {
            // 这一节的闭包里拿不到外层便捷别名，显式取一次
            val cc = SdrTheme.colors
            val tt = SdrTheme.type
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                VFO_COLORS.forEachIndexed { idx, col ->
                    val active = vfo.colorIndex == idx
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .clip(CircleShape)
                            .background(if (active) col else col.copy(alpha = 0.45f))
                            .border(
                                width = if (active) 2.dp else 1.dp,
                                color = if (active) cc.textPrimary else col.copy(alpha = 0.6f),
                                shape = CircleShape
                            )
                            .clickable { controller.setVfoColor(vfo.id, if (active) -1 else idx) }
                    )
                }
            }
            Text(
                "应用于频谱标记、标签与本面板标题；再次点击恢复按槽位分配",
                style = tt.hint,
                color = cc.textHint
            )
        }

        if (vfo.mode.deempAllowed) {
            PanelSection("去加重") {
                // 四档在 411dp 的手机上正好排满，再窄就要横向滚，用 LazyRow 兜住
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(DeempMode.entries) { m ->
                        SmallChip(
                            label = m.label,
                            active = vfo.deempMode == m.id,
                            onClick = { controller.setVfoDeempMode(vfo.id, m.id) }
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    DeempMode.fromId(vfo.deempMode).hint,
                    style = SdrTheme.type.hint,
                    color = SdrTheme.colors.textHint
                )
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun ToggleRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onChange(!checked) }
    ) {
        Switch(
            checked = checked,
            onCheckedChange = null,
            colors = SwitchDefaults.colors(checkedTrackColor = SdrTheme.colors.accentPrimary)
        )
        Spacer(Modifier.width(10.dp))
        Column {
            Text(title, color = SdrTheme.colors.textPrimary, style = SdrTheme.type.body)
            // 与滑块说明统一成 hint：caption(11/14) 与 hint(11/16) 字号相同、只差行高与色值，
            // 并排时"差一点点"最显脏。title 保持 body 14sp —— 开关行整行可点，需要更大的语义锚点。
            Text(subtitle, style = SdrTheme.type.hint, color = SdrTheme.colors.textHint)
        }
    }
}

/**
 * 只在电平流更新时重组的那一条电平条。
 *
 * 关键是**让 flow 的 collect 发生在这一层**：放到 VfoPanel 里就会每次电平变化
 * 把整个面板（几十个滑块、模式表、开关）重组一遍，20fps 下是纯浪费。
 *
 * @param levels 该条电平的数据源（输出电平或通道电平）
 * @param fallbackDb 流里还没有这条通道时的备用值（取 uiState 里的同名读数）
 */
@Composable
private fun LiveLevelBar(
    label: String,
    levels: StateFlow<Map<Int, Float>>,
    vfoId: Int,
    fallbackDb: Float,
    muted: Boolean
) {
    val values by levels.collectAsState()
    LevelBar(label = label, db = values[vfoId] ?: fallbackDb, muted = muted)
}

/** 电平条的显示下限：低于它就没有可听的信号，读数按 −∞ 显示。 */
private const val METER_FLOOR_DB = -60f

/** 电平条的显示上限：0 dBFS 即满刻度。 */
private const val METER_CEIL_DB = 0f

/** 分段配色：-18 dB 以下绿、-18..-6 黄、-6 以上红。 */
private const val METER_YELLOW_DB = -18f
private const val METER_RED_DB = -6f

/**
 * 按电平把条形分成三段着色，与录音软件的电平表一致。
 *
 * 用"当前电平截断"的三个矩形，而不是给整条轨道上渐变：渐变在高电平时会
 * 让人以为中间那截黄色也算"过载"，而分段能一眼看出峰值落在哪一档。
 */
private fun DrawScope.drawMeterFill(fill: Float, c: SdrColors) {
    if (fill <= 0f) return
    val w = size.width
    val h = size.height
    val warnAt = w * normalizeDb(METER_YELLOW_DB, METER_FLOOR_DB, METER_CEIL_DB)
    val hotAt = w * normalizeDb(METER_RED_DB, METER_FLOOR_DB, METER_CEIL_DB)
    val end = w * fill
    val greenEnd = min(end, warnAt)
    if (greenEnd > 0f) drawRect(c.success, size = Size(greenEnd, h))
    if (end > warnAt) {
        drawRect(c.warning, topLeft = Offset(warnAt, 0f), size = Size(min(end, hotAt) - warnAt, h))
    }
    if (end > hotAt) {
        drawRect(c.danger, topLeft = Offset(hotAt, 0f), size = Size(end - hotAt, h))
    }
}

@Composable
private fun LevelBar(label: String, db: Float, muted: Boolean) {
    val c = SdrTheme.colors
    // 量程 -60..0 dBFS：与调音台/录音软件的电平表一致，0 是满刻度、-60 是"听不见"。
    // 用更宽的量程（-80 起）时，条形走到一半才 -40 dB，声音早就很小了，
    // 视觉上"还有一半"和耳朵里的"几乎没声"对不上。
    val v = if (muted) 0f else normalizeDb(db, METER_FLOOR_DB, METER_CEIL_DB)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            label,
            // 11sp 不动：这是图表辅助数据行，不是控件标题。
            // `−120.0 dB` 是 9 个字形，13sp 需要 70.2dp、按 20% 余量门槛得 88dp 列宽，
            // 要从条形长度里扣 26dp——为 2sp 牺牲条形不划算。只把颜色提到 textHint
            // （textTertiary 在 bgSurfaceRaised 上 4.24:1，读不清）。
            style = SdrTheme.type.caption,
            color = c.textHint,
            modifier = Modifier.width(56.dp)
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(c.bgSunken)
                .drawBehind { drawMeterFill(v, c) }
        )
        Spacer(Modifier.width(8.dp))
        Text(
            if (muted) "静音" else meterText(db),
            // 数值是这行的重点：11sp 等宽保持（62dp 列只装得下 11sp 的 59.4dp），
            // 亮度用满 primary 把它和左侧标签分开。
            style = SdrTheme.type.caption,
            color = c.textPrimary,
            modifier = Modifier.width(62.dp)
        )
    }
}

/**
 * 电平读数。
 *
 * 低于显示下限就是"没有可听的信号"，写成 -∞：那种时候具体是 -62 还是 -180 dB
 * 对判断毫无帮助，反而让人以为"还有 120 dB 余量"。
 */
private fun meterText(db: Float): String =
    if (db <= METER_FLOOR_DB) "-∞ dB" else FreqFormat.db(db)


/** 10ms → 20s 的对数映射，滑条 0..1。 */
private const val DELAY_MIN_MS = 10.0
/** 打开延迟时给的初始值：0.5 秒，能听出差别又不至于等太久。 */
private const val DEFAULT_DELAY_MS = 500
private const val DELAY_MAX_MS = 20_000.0

private fun delayToSlider(ms: Int): Float {
    val v = ms.coerceIn(DELAY_MIN_MS.toInt(), DELAY_MAX_MS.toInt()).toDouble()
    return (ln(v / DELAY_MIN_MS) / ln(DELAY_MAX_MS / DELAY_MIN_MS)).toFloat().coerceIn(0f, 1f)
}

private fun sliderToDelay(t: Float): Int {
    val v = DELAY_MIN_MS * Math.pow(DELAY_MAX_MS / DELAY_MIN_MS, t.coerceIn(0f, 1f).toDouble())
    return v.roundToInt().coerceIn(DELAY_MIN_MS.toInt(), DELAY_MAX_MS.toInt())
}

private fun delayLabel(ms: Int): String =
    if (ms < 1000) "$ms ms" else String.format(java.util.Locale.US, "%.2f s", ms / 1000.0)

/**
 * 模式按钮网格：4 列 × 2 行。
 *
 * 尺寸账：视觉 40dp + 命中区上下各 4dp = 48dp 命中，行距由这 4+4 给出（8dp），
 * 所以外层 Cell 高 48、Column 不再额外加间距。这样 pitch 仍是 48dp（总高一分不增），
 * 但视觉重量比 36dp/12dp 那版重 11%、行距收紧 33% —— 8 个模式才读作"一个选择器"，
 * 而不是 8 个各自独立的块（组内间距一旦超过 4dp，分组感就散了）。
 */
@Composable
private fun ModeGrid(selected: DemodMode, onSelect: (DemodMode) -> Unit) {
    val c = SdrTheme.colors
    Column(verticalArrangement = Arrangement.spacedBy(0.dp)) {
        DemodMode.entries.chunked(4).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { mode ->
                    val active = mode == selected
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .clickable { onSelect(mode) },
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(40.dp)
                                .background(
                                    if (active) c.accentSubtle else c.bgSurfaceRaised,
                                    RoundedCornerShape(6.dp)
                                )
                                .border(
                                    1.dp,
                                    if (active) c.accentPrimary else c.borderSubtle,
                                    RoundedCornerShape(6.dp)
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                mode.label,
                                color = if (active) c.accentPrimary else c.textSecondary,
                                fontSize = 12.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
                            )
                        }
                    }
                }
                // 最后一行不足 4 个时补空位，保证列宽一致
                repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

// ---------------------------------------------------------------- 录制

/**
 * 录制页。
 *
 * 只有两个域，因为录制本来就是两件不同的事：
 *  - **录音频**：录某条通道解码后的声音，一分钟几 MB，可以边听边录（"收音机"）；
 *  - **IQ 录制重放**：录整个带宽的基带 1:1，一分钟几十上百 MB，录下来是为了**发回去**
 *    （"录制重放"）。
 *
 * 之前这两件事被摊成六个平铺分区（保存位置 / 通道音频 / IQ 录制 / IQ 发射 / 最近一次 /
 * 说明），结果是"三段说明 + 两套互不相通的文件列表"，用户每做一件事都得先读完再找控件。
 * 现在按"干什么"分域：每个域里只有该域的那一个录制按钮、那一个文件入口。
 */
@Composable
fun RecordPanel(
    state: SdrUiState,
    controller: SdrController,
    modifier: Modifier = Modifier
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val ctx = LocalContext.current

    var showLocation by remember { mutableStateOf(false) }
    /** 文件列表变化后自增，用来重算两个域的"数量与占用"。 */
    var dataVersion by remember { mutableIntStateOf(0) }
    var stats by remember { mutableStateOf<Map<Kind, Pair<Int, Long>>>(emptyMap()) }

    // 进页面：清掉上次进程被杀留下的外部发射副本，并把文件统计刷新一次
    LaunchedEffect(Unit) { controller.cleanTxTemp() }
    // 录制结束（path 变化）与增删文件（dataVersion）都要重算：入口行的"数量与占用"
    // 是用户判断"要不要清一下"的唯一依据，停在旧数字上比不显示更误导
    LaunchedEffect(
        dataVersion,
        state.recordTreeUri,
        state.recording.active,
        state.recording.path,
        state.channelRec.active,
        state.channelRec.path
    ) {
        stats = withContext(Dispatchers.IO) {
            val all = RecordingFiles.list(
                ctx,
                state.recordTreeUri?.let { runCatching { android.net.Uri.parse(it) }.getOrNull() }
            )
            Kind.entries.associateWith { k ->
                val of = all.filter { it.kind == k }
                of.size to of.sumOf { it.sizeBytes }
            }
        }
    }

    Column(modifier = modifier.verticalScroll(rememberScrollState())) {
        LocationRow(state, onClick = { showLocation = true })
        Spacer(Modifier.height(8.dp))
        AudioDomain(
            state = state,
            controller = controller,
            count = stats[Kind.AUDIO]?.first ?: 0,
            bytes = stats[Kind.AUDIO]?.second ?: 0L,
            onFilesChanged = { dataVersion++; controller.refreshTxFiles() }
        )
        Spacer(Modifier.height(8.dp))
        IqDomain(
            state = state,
            controller = controller,
            count = stats[Kind.IQ]?.first ?: 0,
            bytes = stats[Kind.IQ]?.second ?: 0L,
            onFilesChanged = { dataVersion++; controller.refreshTxFiles() }
        )
        Spacer(Modifier.height(4.dp))
        CollapsibleSection(
            title = "说明",
            summary = "",
            defaultExpanded = false
        ) {
            Text(
                "文件体积与采样率成正比：2 MS/s ≈ 23 MB/分\n录制与收听并行，互不影响",
                style = t.hint,
                color = c.textHint
            )
        }
        Spacer(Modifier.height(24.dp))
    }

    if (showLocation) {
        LocationSheet(state, controller, onDismiss = { showLocation = false })
    }
}

/** 目录名太长时中间省略：结尾那两个字（通常才是用户认得出的）必须留住。 */
private fun middleEllipsis(s: String, max: Int = 22): String =
    if (s.length <= max) s else s.take(max / 2 - 1) + "…" + s.takeLast(max / 2)

/**
 * 保存位置行（44dp，整行可点）。
 *
 * 单独一行的理由：它是**两个域共用的前提**，不是某个域的设置。
 * 之前它挂在"保存位置"分区里还带一段三选一说明，占了半屏却没解决"在哪儿改"这件事。
 */
@Composable
private fun LocationRow(state: SdrUiState, onClick: () -> Unit) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val ctx = LocalContext.current
    val custom = !state.recordTreeUri.isNullOrEmpty()
    val permOk = remember(state.recordTreeUri) {
        val u = state.recordTreeUri
        if (u.isNullOrEmpty()) true
        else runCatching {
            RecordStorage.hasPermission(ctx, android.net.Uri.parse(u))
        }.getOrDefault(false)
    }
    val name = if (custom) state.recordTreeLabel.ifEmpty { "已选文件夹" } else "应用私有目录"

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("保存位置", style = t.controlLabel, color = c.textSecondary)
        Spacer(Modifier.width(10.dp))
        if (!permOk) {
            Icon(
                Icons.Default.Warning,
                contentDescription = null,
                tint = c.warning,
                modifier = Modifier.size(14.dp)
            )
            Spacer(Modifier.width(4.dp))
            Text(
                "授权失效，点击重选",
                style = t.body,
                color = c.warning,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        } else {
            Text(
                middleEllipsis(name),
                style = t.body,
                color = if (custom) c.textPrimary else c.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(Modifier.width(8.dp))
        Text("更改", style = t.label, color = c.accentPrimary)
    }
}

/** 保存位置弹层：只放"换一个"与"恢复默认"，说明压到一行。 */
@Composable
private fun LocationSheet(state: SdrUiState, controller: SdrController, onDismiss: () -> Unit) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val ctx = LocalContext.current
    val custom = !state.recordTreeUri.isNullOrEmpty()
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            controller.setRecordTree(uri, RecordStorage.label(ctx, uri))
            onDismiss()
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
                color = c.bgSurface
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text("保存位置", style = t.title, color = c.textPrimary)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (custom) state.recordTreeLabel.ifEmpty { "已选文件夹" } else "应用私有目录",
                        style = t.body,
                        color = c.textPrimary
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        if (custom) {
                            "停止录制后复制到该目录，应用内暂存随即删除。"
                        } else {
                            "存于应用私有目录（files/recordings），卸载时一并删除。"
                        },
                        style = t.hint,
                        color = c.textHint
                    )
                    Spacer(Modifier.height(12.dp))
                    SheetAction("更改文件夹", c.accentPrimary) { runCatching { picker.launch(null) } }
                    if (custom) {
                        Spacer(Modifier.height(8.dp))
                        SheetAction("恢复默认", c.textSecondary) {
                            controller.setRecordTree(null, null)
                            onDismiss()
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
                        Text("取消", style = t.label, color = c.textSecondary)
                    }
                }
            }
        }
    }
}

@Composable
private fun SheetAction(text: String, color: Color, onClick: () -> Unit) {
    val c = SdrTheme.colors
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(c.bgSurfaceRaised)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(text, style = SdrTheme.type.controlLabel, color = color)
    }
}

/**
 * 域容器。
 *
 * 顶部 3dp 色条是"这是哪个域"的唯一线索：IQ 域用强调色、音频域用中性边框色、
 * 录制中一律变 `danger`。色条贴在容器顶边（用容器自身 clip），
 * 而不是画在 padding 里面——画在里面会变成"一条装饰线"，读不出"整个域的状态"。
 *
 * @param recording 正在录制/发射：描边从 borderSubtle 换成 danger，与色条同时变
 * @param status 右侧状态位（固定尺寸，不参与压缩）——它要能放"录制中 02:13"这种会变的字
 */
@Composable
private fun DomainBox(
    accent: Boolean,
    recording: Boolean,
    title: String,
    icon: ImageVector,
    status: @Composable () -> Unit,
    content: @Composable ColumnScope.() -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val bar = when {
        recording -> c.danger
        accent -> c.accentPrimary
        else -> c.borderDefault
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(c.bgSurface)
            .border(
                1.dp,
                if (recording) c.danger else c.borderSubtle,
                RoundedCornerShape(8.dp)
            )
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(3.dp)
                .background(bar)
        )
        Column(Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(20.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = c.textSecondary,
                    modifier = Modifier.size(14.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    title,
                    style = t.caption,
                    fontWeight = FontWeight.Medium,
                    color = c.textSecondary,
                    maxLines = 1
                )
                Spacer(Modifier.weight(1f))
                status()
            }
            Spacer(Modifier.height(8.dp))
            content()
        }
    }
}

/** 域标题右侧的状态位。空字符串时什么都不画，保持标题行的位置稳定。 */
@Composable
private fun DomainStatus(text: String, mono: Boolean = true, saved: Boolean = false) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    if (text.isEmpty()) return
    Text(
        text,
        style = t.caption,
        fontFamily = if (mono) NumericFontFamily else null,
        // saved = 拔线自动保存：绿色；其余（录制中/发射中）沿用红色告警色
        color = if (saved) c.success else c.danger,
        maxLines = 1
    )
}

/**
 * 全宽录制按钮 44dp。
 *
 * 前置符号是"这是个开关"的唯一线索：空闲时 18dp 实心圆（录音机的红点），
 * 录制中变成 12dp 方块（停止）。文字随之从「开始录制」变「停止录制」，
 * 颜色从 textPrimary 变 danger —— 三处同时变，不用猜现在按下去会发生什么。
 */
@Composable
private fun DomainRecordButton(
    active: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val c = SdrTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) c.dangerBg else c.bgSurfaceRaised)
            .border(1.dp, if (active) c.danger else c.borderDefault, RoundedCornerShape(8.dp))
            .clickable(enabled = enabled, onClick = onClick),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(if (active) 12.dp else 18.dp)
                .background(
                    if (enabled) c.danger else c.textDisabled,
                    if (active) RoundedCornerShape(2.dp) else CircleShape
                )
        )
        Spacer(Modifier.width(8.dp))
        Text(
            if (active) "停止录制" else "开始录制",
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = when {
                !enabled -> c.textDisabled
                active -> c.danger
                else -> c.textPrimary
            }
        )
    }
}

/**
 * 文件入口行 44dp：两个域各自一个，指向同一个列表组件（只是过滤器不同）。
 *
 * 数量与占用写在这里而不是做成"最近一次录制"：用户要找的是"我录的东西在哪"，
 * 而不是"上一条叫什么"——后者在列表里第一行就是。
 */
@Composable
private fun FileEntryRow(count: Int, bytes: Long, onClick: () -> Unit) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            Icons.Default.Folder,
            contentDescription = null,
            tint = c.textSecondary,
            modifier = Modifier.size(16.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text("文件", style = t.controlLabel, color = c.textSecondary)
        Spacer(Modifier.width(8.dp))
        Text(
            if (count == 0) "暂无" else "$count 个 · ${FileSizeText(bytes)}",
            style = t.caption,
            fontFamily = NumericFontFamily,
            color = c.textTertiary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Icon(
            Icons.Default.ChevronRight,
            contentDescription = null,
            tint = c.textTertiary,
            modifier = Modifier.size(16.dp)
        )
    }
}

/** 占用体积：直接复用录制文件那边的格式化，避免两处各写一套小数位。 */
private fun FileSizeText(bytes: Long): String = RecordingFiles.formatSize(bytes)

/**
 * 域 A：录音频。
 *
 * 录的是**该通道解码后的声音**（1 分钟几 MB），与听不听得到无关——静音、静噪关掉
 * 扬声器时照样录，这是"后台录一段"的前提。
 */
@Composable
private fun AudioDomain(
    state: SdrUiState,
    controller: SdrController,
    count: Int,
    bytes: Long,
    onFilesChanged: () -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val ctx = LocalContext.current
    val rec = state.channelRec
    val vfo = state.selectedVfo
    val isOgg = rec.format == "OGG"
    var showList by remember { mutableStateOf(false) }

    DomainBox(
        accent = false,
        recording = rec.active,
        title = "录音频",
        icon = Icons.Default.Mic,
        status = {
            // 拔线自动收尾：绿色「已自动保存 + 定格时长」；正常录制中是红色计时
            when {
                rec.autoSaved -> DomainStatus(
                    "已自动保存 ${recordingElapsed(rec.elapsedMs)}", saved = true
                )
                rec.active -> DomainStatus("录制中 ${elapsed(rec.elapsedMs)}")
                else -> DomainStatus("")
            }
        }
    ) {
        // 当前通道：跟着选中通道走，不可点（要换通道就回「解调」页）
        if (vfo != null) {
            Box(Modifier.height(22.dp), contentAlignment = Alignment.CenterStart) {
                Text(
                    "当前通道 ${vfo.slot + 1} · ${vfo.mode.label}",
                    style = t.caption,
                    color = c.textSecondary,
                    maxLines = 1
                )
            }
            Spacer(Modifier.height(6.dp))
        }

        // 说明只有 5 个字：这是本域唯一一条"知道了会少踩坑"的信息
        Text("静音不影响录制", style = t.hint, color = c.textHint)
        Spacer(Modifier.height(6.dp))

        Text("音频格式", style = t.controlLabel, color = c.textPrimary)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AudioEncoders.Format.entries.forEach { f ->
                SmallChip(
                    label = f.label,
                    active = rec.format == f.label,
                    enabled = AudioEncoders.isAvailable(f) && !rec.active
                ) {
                    controller.setChannelRecFormat(f, rec.sampleRate)
                }
            }
        }
        AudioEncoders.Format.entries.firstOrNull { it.label == rec.format }?.let { f ->
            if (!AudioEncoders.isAvailable(f)) {
                Text(AudioEncoders.unavailableReason(f), style = t.caption, color = c.warning)
            }
        }

        Spacer(Modifier.height(6.dp))
        Text(
            if (isOgg) "采样率 · 固定 48k" else "采样率",
            style = t.controlLabel,
            color = c.textPrimary
        )
        if (!isOgg) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(48000, 32000, 24000, 16000).forEach { r ->
                    SmallChip(
                        // 只给可选值：「（原样）」含义不清（用户会问"什么原样"），
                        // 而且原始采样率已经在「文件」行的时长/大小里体现
                        label = "${r / 1000}k",
                        active = rec.sampleRate == r,
                        enabled = !rec.active
                    ) {
                        controller.setChannelRecFormat(
                            AudioEncoders.Format.entries.firstOrNull { it.label == rec.format }
                                ?: AudioEncoders.Format.WAV,
                            r
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(6.dp))
        // 单声道只对 WAV 有效：OGG 走 Opus，通道数是编码器固定的
        RecOptionRow(
            title = "单声道",
            subtitle = if (isOgg) "OGG 固定立体声，此项不适用" else "仅写左声道，体积减半；适用于语音",
            checked = rec.mono && !isOgg,
            enabled = !rec.active && !isOgg
        ) { controller.setChannelRecMono(it) }
        RecOptionRow(
            title = "忽略静音",
            subtitle = "静默段不写入；录音时长将短于实际时长。",
            checked = rec.skipSilence,
            enabled = !rec.active
        ) { controller.setChannelRecSkipSilence(it) }

        Spacer(Modifier.height(8.dp))
        DomainRecordButton(
            active = rec.active,
            enabled = vfo != null && state.connection == ConnectionState.Connected
        ) { controller.toggleChannelRecording() }

        if (rec.active) {
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    rec.fileName,
                    style = t.caption,
                    fontFamily = NumericFontFamily,
                    color = c.textTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                // 体积量纲：WAV 是 PCM16 × 声道数，OGG 是 64 kbps 的 Opus。
                // 原来这里写死单声道（×2 字节），而 WavSink 实际写的是立体声，低估了一倍。
                Text(
                    if (isOgg) "0.5 MB/分"
                    else "${rec.sampleRate * 2 * (if (rec.mono) 1 else 2) * 60 / 1048576} MB/分",
                    style = t.caption,
                    fontFamily = NumericFontFamily,
                    color = c.textTertiary,
                    maxLines = 1
                )
            }
        }

        // 复制失败：文件没丢，但要让人知道该去哪儿找、怎么重选
        if (!rec.active && rec.copyFailed) {
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "保存失败，文件保留在应用内",
                    style = t.caption,
                    color = c.warning,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                TextButton(
                    onClick = { controller.setRecordTree(null, null) },
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp)
                ) { Text("重选文件夹", style = t.label, color = c.accentPrimary) }
            }
        }

        Spacer(Modifier.height(4.dp))
        FileEntryRow(count, bytes) { showList = true }
    }

    if (showList) {
        RecordingListSheet(
            initialFilter = KindFilter.AUDIO,
            treeUri = state.recordTreeUri?.let { runCatching { android.net.Uri.parse(it) }.getOrNull() },
            onDismiss = { showList = false },
            onChanged = onFilesChanged,
            onPickLocation = { uri ->
                controller.setRecordTree(uri, RecordStorage.label(ctx, uri))
            }
        )
    }
}

/**
 * 域 B：IQ 录制重放。
 *
 * 为什么与音频域分开：这一域的产物**唯一用途是发回去**（1:1 基带，2 MS/s 约 23 MB/分），
 * 所以"录制"与"重放"是同一个动作的两端，必须放在一起；而音频域的产物是拿来听/分享的。
 * 之前两者平铺成两个分区 + 一个发射分区，用户很难意识到"录下来的东西就是发射的输入"。
 */
@Composable
private fun IqDomain(
    state: SdrUiState,
    controller: SdrController,
    count: Int,
    bytes: Long,
    onFilesChanged: () -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val ctx = LocalContext.current
    val rec = state.recording
    var showList by remember { mutableStateOf(false) }
    var showInfo by remember { mutableStateOf(false) }
    var showPick by remember { mutableStateOf(false) }

    DomainBox(
        accent = true,
        recording = rec.active || state.tx.playing,
        title = "IQ 录制重放",
        icon = Icons.Default.PlayArrow,
        status = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (state.tx.prepProgress != null) {
                    DomainStatus(state.tx.prepLabel ?: "准备中")
                } else if (state.tx.playing) {
                    DomainStatus("发射中 ${(state.tx.progress * 100).toInt()}%")
                } else if (rec.active) {
                    DomainStatus("录制中 ${elapsed(rec.elapsedMs)}")
                } else if (rec.autoSaved) {
                    // 拔线自动收尾：绿色已保存 + 定格时长（与顶栏徽标同一份数据）
                    DomainStatus("已自动保存 ${recordingElapsed(rec.elapsedMs)}", saved = true)
                }
                Box(
                    modifier = Modifier
                        .size(20.dp)
                        .clickable { showInfo = true },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Default.Info,
                        contentDescription = "IQ 录制与发射说明",
                        tint = c.textTertiary,
                        modifier = Modifier.size(14.dp)
                    )
                }
            }
        }
    ) {
        DomainRecordButton(
            active = rec.active,
            enabled = state.connection == ConnectionState.Connected
        ) { controller.toggleRecording() }

        if (rec.saving) {
            Spacer(Modifier.height(6.dp))
            Text("正在保存…", style = t.caption, color = c.textSecondary)
        }
        if (rec.active) {
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    rec.fileName,
                    style = t.caption,
                    fontFamily = NumericFontFamily,
                    color = c.textTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    "${estimateMbPerMinute(state.sampleRateHz)} MB/分",
                    style = t.caption,
                    fontFamily = NumericFontFamily,
                    color = c.textTertiary,
                    maxLines = 1
                )
            }
        }
        if (!rec.active && rec.copyFailed) {
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "保存失败，文件保留在应用内",
                    style = t.caption,
                    color = c.warning,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                TextButton(
                    onClick = { controller.setRecordTree(null, null) },
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp)
                ) { Text("重选文件夹", style = t.label, color = c.accentPrimary) }
            }
        }

        Spacer(Modifier.height(4.dp))
        FileEntryRow(count, bytes) { showList = true }

        Spacer(Modifier.height(4.dp))
        // 发射总开关没开就整块不出现：重放是把 IQ 发回空中，属于无线电发射
        if (state.source.canTransmit && state.txEnabled) {
            ReplayBlock(state, controller) { showPick = true }
        } else if (state.txEnabled) {
            // 重放是把 IQ 发回空中，RSP1 / RTL-SDR 没有发射链路。
            // 直接不显示按钮，比显示一个灰按钮更省得用户去点它、猜为什么没反应。
            Text(
                "${state.source.kind.displayName} 仅接收：IQ 录制可用；" +
                    "重放需带发射链路的设备（HackRF）。",
                style = t.hint,
                color = c.textHint
            )
        }
    }

    if (showList) {
        RecordingListSheet(
            initialFilter = KindFilter.IQ,
            treeUri = state.recordTreeUri?.let { runCatching { android.net.Uri.parse(it) }.getOrNull() },
            onDismiss = { showList = false },
            onChanged = onFilesChanged,
            onPickLocation = { uri ->
                controller.setRecordTree(uri, RecordStorage.label(ctx, uri))
            }
        )
    }
    if (showPick) {
        RecordingListSheet(
            initialFilter = KindFilter.IQ,
            treeUri = state.recordTreeUri?.let { runCatching { android.net.Uri.parse(it) }.getOrNull() },
            onDismiss = { showPick = false },
            onChanged = onFilesChanged,
            selectMode = true,
            selectedName = state.tx.selected,
            onSelect = { controller.txSelectExternal(it) },
            onPickLocation = { uri ->
                controller.setRecordTree(uri, RecordStorage.label(ctx, uri))
            }
        )
    }
    if (showInfo) {
        InfoSheet(
            title = "IQ 录制重放",
            paragraphs = listOf(
                "录制解调前基带 IQ（cs16 WAV，双声道 I/Q）；中心频率与采样率记入文件名。" +
                    "可用文件作为 IQ 源回放，改带宽与解调模式重新分析。",
                "重放按文件头参数原样发射。"
            ),
            onDismiss = { showInfo = false }
        )
    }
}

/**
 * 重放子块（默认收起）。
 *
 * 收起的理由：录制是本域的主业，重放是"录完之后偶尔做一次"。
 * 但**不能藏起来**——它得在同一屏里被看见，用户才知道"录下来的东西可以发回去"。
 */
@Composable
private fun ReplayBlock(
    state: SdrUiState,
    controller: SdrController,
    onPickFile: () -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    var expanded by rememberSaveable { mutableStateOf(false) }
    val tx = state.tx
    val prepping = tx.prepProgress != null
    val playing = tx.playing
    // 外部文件 + 体积不小：先说清"要复制一份"，别让人以为点了没反应
    val needsCopy = tx.selectedExternal && tx.selectedBytes >= TX_COPY_HINT_BYTES
    val buttonText = when {
        playing -> "发射中 ${(tx.progress * 100).toInt()}%"
        prepping -> tx.prepLabel ?: "准备中"
        needsCopy -> "复制并发"
        else -> "发射"
    }

    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .clip(RoundedCornerShape(8.dp))
                .clickable { expanded = !expanded }
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Default.ExpandMore,
                contentDescription = if (expanded) "收起重放" else "展开重放",
                tint = c.textHint,
                modifier = Modifier
                    .size(16.dp)
                    .rotate(if (expanded) 180f else 0f)
            )
            Spacer(Modifier.width(8.dp))
            Text("重放", style = t.controlLabel, color = c.textSecondary)
            Spacer(Modifier.weight(1f))
            // 这里不要显示文件名：展开后下面第一行就是完整文件名，
            // 两行同一个串（而且都因为列窄被截成 "iq_91950k_10000k_20261026…"）
            // 等于零信息。标题行只交代"选没选、多大"。
            Text(
                when {
                    tx.selected == null -> "未选择"
                    playing -> "${(tx.progress * 100).toInt()}%"
                    else -> "已选 · ${FileSizeText(tx.selectedBytes)}"
                },
                style = t.caption,
                fontFamily = NumericFontFamily,
                color = if (tx.selected == null) c.textTertiary else c.textSecondary,
                maxLines = 1
            )
            // 这里**不放 chevron**：行首的 ExpandMore 已经交代了"这一行能展开"，
            // 行尾再来一个 `>` 是"进入下一级"的语义，会让人以为「未选择」自己
            // 还能点进去选文件，实际整行只做展开/收起。
        }

        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            Column {
                // 选中文件：点开完整列表（选择模式），而不是塞一个下拉——
                // 录音列表要显示频率、体积、来源，下拉里塞不下也不能滚
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(c.bgSurfaceRaised)
                        .clickable(onClick = onPickFile)
                        .padding(start = 10.dp, end = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Default.Folder,
                        contentDescription = null,
                        tint = c.textSecondary,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        // 「暂无 IQ 录音」是**没有文件**时说的话；
                        // 有 6 个文件、只是没选的时候再这么说，就与上面那行
                        // 「文件 6 个 · 455.8 MB」自相矛盾，也会让人以为录音丢了。
                        when {
                            tx.selected != null -> tx.selected
                            tx.files.isEmpty() -> "暂无 IQ 录音"
                            else -> "选择要重放的录音"
                        },
                        style = t.body,
                        color = if (tx.selected == null) c.textTertiary else c.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Icon(
                        Icons.Default.ChevronRight,
                        contentDescription = "选择录音",
                        tint = c.textTertiary,
                        modifier = Modifier.size(16.dp)
                    )
                }

                Spacer(Modifier.height(8.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Row(
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (playing) c.dangerBg else c.bgSurfaceRaised)
                            .border(
                                1.dp,
                                if (playing) c.danger else c.borderDefault,
                                RoundedCornerShape(8.dp)
                            )
                            .clickable(
                                enabled = state.connection == ConnectionState.Connected && !prepping
                            ) {
                                if (playing) controller.stopTx() else controller.prepareTxIfNeeded()
                            },
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = if (playing) Icons.Default.Stop else Icons.Default.PlayArrow,
                            contentDescription = null,
                            tint = when {
                                prepping -> c.textDisabled
                                playing -> c.danger
                                else -> c.accentPrimary
                            },
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            buttonText,
                            style = t.label,
                            fontFamily = NumericFontFamily,
                            color = when {
                                prepping -> c.textDisabled
                                playing -> c.danger
                                else -> c.accentPrimary
                            }
                        )
                        if (playing) {
                            Spacer(Modifier.width(10.dp))
                            LinearProgressIndicator(
                                progress = { tx.progress },
                                modifier = Modifier
                                    .weight(1f)
                                    .height(4.dp)
                                    .clip(RoundedCornerShape(2.dp)),
                                color = c.danger,
                                trackColor = c.bgBase
                            )
                        }
                    }
                    if (prepping) {
                        Spacer(Modifier.width(8.dp))
                        TextButton(onClick = { controller.cancelTxPrepare() }) {
                            Text("取消", style = t.label, color = c.textSecondary)
                        }
                    }
                }

                tx.error?.let {
                    Spacer(Modifier.height(4.dp))
                    Text(it, style = t.caption, color = c.warning)
                }

                // 增益与 AMP 放在发射按钮**之后**：发射是这一块的主操作，
                // 选完文件就该能直接按；增益属于"发射前微调"，按需往下找。
                Spacer(Modifier.height(8.dp))
                ValueSlider(
                    title = "TX 增益",
                    value = tx.vgaGainDb.toFloat(),
                    range = 0f..47f,
                    step = 1f,
                    label = "${tx.vgaGainDb} dB",
                    hint = null,
                    onChange = { controller.setTxGain(it.roundToInt()) }
                )

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { controller.setTxAmp(!tx.amp) }
                ) {
                    Switch(
                        checked = tx.amp,
                        onCheckedChange = null,
                        colors = SwitchDefaults.colors(checkedTrackColor = c.accentPrimary)
                    )
                    Spacer(Modifier.width(10.dp))
                    Text("RF 功放（AMP）", color = c.textPrimary, style = t.body)
                }

                Text(
                    "发射期间接收暂停；结束后恢复原参数",
                    style = t.hint,
                    color = c.textHint
                )
            }
        }
    }
}

/** 复制前提示的体积门槛：20 MB 以下的文件直接静默复制，让用户少看一次"复制中"。 */
private const val TX_COPY_HINT_BYTES = 20L * 1024 * 1024

/** 说明弹层。长文案从常驻面板里搬出来——需要时看一次，不需要时不占屏。 */
@Composable
private fun InfoSheet(
    title: String,
    paragraphs: List<String>,
    onDismiss: () -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
                color = c.bgSurface
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(title, style = t.title, color = c.textPrimary)
                    Spacer(Modifier.height(8.dp))
                    paragraphs.forEach { p ->
                        Text(p, style = t.body, color = c.textSecondary)
                        Spacer(Modifier.height(8.dp))
                    }
                    Spacer(Modifier.height(4.dp))
                    SheetAction("知道了", c.accentPrimary, onDismiss)
                }
            }
        }
    }
}

/**
 * 小圆角 chip。
 *
 * 视觉高 30dp，命中区 48dp：这是 Material 的最小触摸目标。
 * 视觉尺寸不动（chip 行要紧凑），但外面套一层 48dp 的 Box 承担点击，
 * 手指点高一点低一点都算命中——30dp 的 chip 在手机上失败率明显偏高。
 */
@Composable
private fun SmallChip(
    label: String,
    active: Boolean,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val c = SdrTheme.colors
    Box(
        modifier = modifier
            .height(48.dp)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .height(30.dp)
                .background(
                    if (active) c.accentSubtle else c.bgSurfaceRaised,
                    RoundedCornerShape(6.dp)
                )
                .border(
                    1.dp,
                    if (active) c.accentPrimary else c.borderSubtle,
                    RoundedCornerShape(6.dp)
                )
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                label,
                color = when {
                    !enabled -> c.textDisabled
                    active -> c.accentPrimary
                    else -> c.textSecondary
                },
                fontSize = 11.sp,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
            )
        }
    }
}

private fun estimateMbPerMinute(sampleRate: Int): Int =
    (sampleRate.toLong() * 4L * 60L / 1024L / 1024L).toInt()

// ---------------------------------------------------------------- 书签
// 书签页在 BookmarkPanel.kt 里（分组/备注/文件夹管理一整套）。本文件只放各页共用的复用件。

/**
 * 发射分区：常显层（按住说话 + 实时反馈）+ 折叠层（发射参数）。
 *
 * 按下即开始（半双工：接收会停），松开立刻停并发起恢复。
 * 权限没给就先申请，拿到后**不自动开始**——得用户再按一次。
 *
 * 常显层只留每次发射都要碰的东西；音量/微调/增益/信道宽度/亚音/测试音折进
 * 「发射参数」，折叠头用一行摘要交代当前偏离了什么，不必展开确认。
 */
@Composable
private fun TxSectionVfo(state: SdrUiState, controller: SdrController) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val ctx = LocalContext.current
    val on = state.tx.pttOn
    val connected = state.connection == ConnectionState.Connected
    // 折叠层里 NFM 专属项要判断模式，所以在这里取一次
    val vfoNow = state.selectedVfo

    // 授权后只置这个标记，绝不在这里 pttStart：回调到达时手指多半已经抬起，
    // 从回调里开始发射会把状态卡在"发射中"，直到下次按下才恢复。
    var permissionGranted by remember { mutableStateOf(false) }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permissionGranted = granted
        if (granted) {
            android.widget.Toast.makeText(
                ctx,
                "麦克风权限已授予，可按住发射",
                android.widget.Toast.LENGTH_SHORT
            ).show()
        }
    }

    PanelSection("发射") {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .alpha(if (connected) 1f else 0.5f)
                .background(
                    if (on) c.danger else c.bgSurfaceRaised,
                    RoundedCornerShape(10.dp)
                )
                .border(
                    1.dp,
                    if (on) c.danger else c.borderDefault,
                    RoundedCornerShape(10.dp)
                )
                .semantics { role = Role.Button }
                .pointerInput(connected) {
                    // 没连设备就根本不进手势检测：否则按下去照样走 pttStart → 报错
                    if (!connected) return@pointerInput
                    detectTapGestures(
                        onPress = {
                            val granted = permissionGranted || ContextCompat.checkSelfPermission(
                                ctx, Manifest.permission.RECORD_AUDIO
                            ) == PackageManager.PERMISSION_GRANTED
                            if (!granted) {
                                permLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                return@detectTapGestures
                            }
                            controller.pttStart()
                            // tryAwaitRelease 必须留在同一条手势流程里：一旦授权回调里直接
                            // pttStart，本次手势早已 return，抬手永远等不到 → "松手还在发"。
                            tryAwaitRelease()
                            controller.pttStop()
                        }
                    )
                },
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Default.Mic,
                contentDescription = null,
                tint = if (on) c.textOnAccent else c.textSecondary,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                if (on) "正在发射 · 松开发送" else "按住说话",
                style = t.label,
                color = if (on) c.textOnAccent else c.textSecondary
            )
        }
        if (!connected) {
            Text(
                "未连接设备，发射不可用",
                style = t.hint,
                color = c.textHint,
                modifier = Modifier.padding(top = 4.dp)
            )
        }
        // 三种模式的参数差得很远，说清楚现在用的是哪套，别让人以为"带宽 150k 就发 150k"
        val hint = when (vfoNow?.mode) {
            DemodMode.NFM -> {
                val tone = if (state.tx.ctcssIdx > 0) " · 亚音 ${ctcssLabel(state.tx.ctcssIdx)}" else ""
                String.format(
                    java.util.Locale.US,
                    "窄带 FM · Δf %.1f kHz · 语音 300–3000 Hz · 占用 ≈%.1f kHz%s",
                    state.tx.nfmDevHz / 1000.0,
                    (state.tx.nfmDevHz * 2.0 + 6000.0) / 1000.0,
                    tone
                )
            }
            DemodMode.WFM -> "广播 FM · Δf 75 kHz · 含 19 kHz 导频（单声道源）"
            DemodMode.AM, DemodMode.DSB -> "AM · 调制深度 90% · 语音 300–3000 Hz"
            null -> "先选一个通道"
            else -> "${vfoNow.mode.label} 不支持对讲"
        }
        Text(
            hint,
            style = t.hint,
            color = c.textHint,
            modifier = Modifier.padding(top = 4.dp)
        )
        // 错误要紧跟在按钮下面：面板往下滚了半天才看到"麦克风打不开"就白试了
        state.tx.pttError?.let {
            Text(it, style = t.hint, color = c.warning, modifier = Modifier.padding(top = 2.dp))
        }

        // 只有按住说话时才有意义，平时不占地方
        if (on) {
            var agc by remember { mutableStateOf(floatArrayOf(-120f, -120f, 0f)) }
            LaunchedEffect(Unit) {
                while (true) {
                    controller.pttStats()?.let { agc = it }
                    delay(120)
                }
            }
            Spacer(Modifier.height(6.dp))
            LevelBar(label = "麦克风", db = agc[0], muted = false)
            Spacer(Modifier.height(4.dp))
            LevelBar(label = "已调理", db = agc[1], muted = false)
            Text(
                "AGC ${String.format(java.util.Locale.US, "%+.1f dB", agc[2])}",
                style = t.hint,
                color = c.textHint,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
    }

    // ---- 折叠层：发射参数 ----
    // 摘要按"最可能出错的那一项"优先：测试音 > 亚音 > 微调 > AMP > 增益。
    // 前三个是 alert（会把对讲机搞得听不见），后两个只是增强。
    // 增益的基准是**默认值 20**，不是 0：判 0 的话条件恒真，状态点永远亮着，
    // 警示常亮等于没有警示，`else -> null` 这条"完全没偏离"的路径也就不可达了。
    val deviation = when {
        state.tx.testTone -> "测试音"
        state.tx.ctcssIdx > 0 -> "亚音 ${ctcssLabel(state.tx.ctcssIdx)}"
        state.tx.freqTrimHz != 0 -> "微调 ${trimLabel(state.tx.freqTrimHz)}"
        state.tx.amp -> "AMP"
        state.tx.vgaGainDb != 20 -> "增益 ${state.tx.vgaGainDb} dB"
        else -> null
    }
    val txAlert = state.tx.testTone || state.tx.ctcssIdx > 0 || state.tx.freqTrimHz != 0
    val txActive = deviation != null && !txAlert
    val txSummary = if (deviation != null) {
        "$deviation · ${state.tx.levelPercent}%"
    } else {
        "${state.tx.levelPercent}% · ${state.tx.vgaGainDb} dB"
    }

    CollapsibleSection(
        title = "发射参数",
        summary = txSummary,
        alert = txAlert,
        active = txActive,
        defaultExpanded = false
    ) {
        // ---- 发射音量（AGC 目标）----
        // 手机麦克风的原始电平各家差 20dB 以上，直接送进调制器就是"有的听不见、
        // 有的过调制"。这里给的是**目标**，AGC 自己往上抬或往下压。
        ValueSlider(
            title = "发射音量",
            value = state.tx.levelPercent / 100f,
            range = 0.05f..1f,
            step = 0.01f,
            label = "${state.tx.levelPercent}%",
            hint = "自动调整语音电平；100% 对应满频偏",
            onChange = { controller.setTxLevel((it * 100f).roundToInt()) }
        )

        // ---- 发射功率 ----
        // 对讲机的静噪是"载波 + 信噪比"双判据：信号够亮灯、但信噪比不够时它照样不出声。
        // 所以这边能加就加——反正只在按住说话的几秒里发射。
        // 顺序上增益排在微调之前：音量和增益是每次用都碰的，微调是校准一次就不动的低频项。
        HorizontalDivider(
            modifier = Modifier.padding(vertical = 12.dp),
            color = c.borderSubtle
        )
        ValueSlider(
            title = "发射增益",
            value = state.tx.vgaGainDb.toFloat(),
            range = 0f..47f,
            step = 1f,
            label = "${state.tx.vgaGainDb} dB",
            hint = "有载波无声时：提升增益并启用 AMP（仅近距离测试）",
            onChange = { controller.setTxGain(it.roundToInt()) }
        )
        Spacer(Modifier.height(8.dp))
        SmallChip(
            "AMP +14 dB",
            active = state.tx.amp,
            onClick = { controller.setTxAmp(!state.tx.amp) }
        )

        // ---- 频率微调（与音量/增益不同族：那两项是电平，这项是射频偏差）----
        // HackRF 用 25MHz 晶振，到 430MHz 有几 kHz 误差：广播 FM 不在乎，
        // 12.5kHz 信道的对讲机会"听得到载波、听不清话"，靠这格补掉。
        // 步进 50Hz：8.6kHz 的偏差用它挪，100Hz 一步在窄带信道上还是偏粗。
        HorizontalDivider(
            modifier = Modifier.padding(vertical = 12.dp),
            color = c.borderSubtle
        )
        ValueSlider(
            title = "发射频率微调",
            value = state.tx.freqTrimHz.toFloat(),
            range = -15_000f..15_000f,
            step = 50f,
            // 读数必须逐档可见：50 Hz 一步，所以用 Hz 整数（+8 650 Hz）。
            // 格式化在 FreqFormat（纯函数，可单测），单位由这里拼。
            label = FreqFormat.trimLabelValue(state.tx.freqTrimHz) + " Hz",
            hint = "HackRF 晶振误差在 430 MHz 约 ±8 kHz；发射前补偿",
            onChange = { controller.setTxFreqTrim(it.roundToInt()) }
        )

        // ---- NFM 专属：信道宽度与亚音 ----
        // 这两项是"对讲机能亮接收灯、却一点声音都没有"的两大原因：
        // 频偏选小了只有几百 Hz（对讲机听不见），亚音没发对则它一直静音。
        if (vfoNow?.mode == DemodMode.NFM) {
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 12.dp),
                color = c.borderSubtle
            )
            Text(
                "对讲机信道宽度",
                style = t.controlLabel,
                color = c.textPrimary
            )
            Row(
                modifier = Modifier.padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                NFM_CHANNELS.forEach { (label, dev) ->
                    SmallChip(
                        label,
                        active = state.tx.nfmDevHz == dev,
                        onClick = { controller.setNfmDev(dev) }
                    )
                }
            }
            Text(
                "过小：有载波无音频；过大：占用邻道、接收破音。建议从 12.5k 起",
                style = t.hint,
                color = c.textHint,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 6.dp)
            )

            Spacer(Modifier.height(18.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "CTCSS 亚音",
                    style = t.controlLabel,
                    color = c.textPrimary,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    ctcssLabel(state.tx.ctcssIdx),
                    style = t.controlValue,
                    color = c.textHint
                )
            }
            // 38 个标准频点必须是"点选"的：滑条在 38 档上手指一滑就跨三四档，
            // 差 1.2Hz 对讲机的解码器就认不出来，等于白设。
            val ctcssList = rememberLazyListState()
            LaunchedEffect(state.tx.ctcssIdx) {
                // 选中项自动滚进视野（往前留一格，别贴在左边缘）
                ctcssList.animateScrollToItem((state.tx.ctcssIdx - 1).coerceAtLeast(0))
            }
            LazyRow(
                state = ctcssList,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(top = 6.dp)
            ) {
                items(CTCSS_HZ.size) { i ->
                    SmallChip(
                        ctcssChipLabel(i),
                        active = state.tx.ctcssIdx == i,
                        onClick = { controller.setCtcssIdx(i) }
                    )
                }
            }
            Text(
                "对端启用亚音时须同频发射，否则静音（载波指示仍亮）",
                style = t.hint,
                color = c.textHint,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 6.dp)
            )
        }

        // ---- 测试音：先确认链路，再调参数 ----
        HorizontalDivider(
            modifier = Modifier.padding(vertical = 12.dp),
            color = c.borderSubtle
        )
        SmallChip(
            "测试音 1 kHz",
            active = state.tx.testTone,
            onClick = { controller.setTestTone(!state.tx.testTone) }
        )
        Text(
            "仅发单音，用于区分链路故障与参数错误",
            style = t.hint,
            color = c.textHint,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 12.dp, top = 6.dp)
        )
    }
}

/** 有 PTT 调制器的解调模式。USB/LSB/CW/RAW 只接收，界面上不出现发射分区。 */
private fun supportsTx(mode: DemodMode): Boolean = when (mode) {
    DemodMode.NFM, DemodMode.WFM, DemodMode.AM, DemodMode.DSB -> true
    else -> false
}

/**
 * 带宽滑块的量化步进。
 *
 * 两个硬约束：
 * 1. **网格必须覆盖该模式的默认值与常用值**，否则用户一碰滑块，值就被吸到一个
 *    他从未设置过的档位上。例：USB/LSB 起点 500、默认 2800 —— 步进 200 时网格是
 *    500/700/…/2900，2800 不在网格上，一碰就变 2700。
 * 2. **步进必须是读数末位单位的整数倍**。NFM/AM 的读数按"一位小数 kHz"显示，
 *    末位是 100 Hz，所以步进必须是 100 的整数倍；250 会让网格点落在 100/200 之间，
 *    屏幕上出现 `3.3 kHz` 而实值是 3250 Hz 这种与实值不符的读数。
 * 读数分辨率不得粗于控件分辨率，反过来网格也不得落在读数量化点之间。
 * RAW 固定 48 kHz，没有可调范围，步进给 0（滑块本身 disabled）。
 */
private fun bandwidthStep(mode: DemodMode): Float = when (mode) {
    DemodMode.NFM -> 500f     // 1000 起，99 档；命中 12.5k / 50k
    DemodMode.WFM -> 5_000f   // 50000 起，41 档；命中 150k / 250k
    DemodMode.AM -> 200f      // 1000 起，71 档；命中默认 10k（1000 + 45×200）
    DemodMode.DSB -> 200f     // 1000 起，56 档；命中默认 4.6k
    DemodMode.USB, DemodMode.LSB -> 100f  // 500 起，116 档；命中默认 2.8k（500 + 23×100）
    DemodMode.CW -> 5f        // 50 起，91 档；命中 200
    DemodMode.RAW -> 0f
}

/**
 * 对讲机信道宽度 → 频偏档位。
 *
 * 频偏取信道的 20%：再大，语音峰值 + 亚音就会溢出信道（卡森带宽 ≈ 2(Δf + fm)）。
 */
private val NFM_CHANNELS = listOf(
    "12.5k" to 2_500,
    "20k" to 4_000,
    "25k" to 5_000
)

/**
 * 标准 CTCSS 频点，**必须与 native 侧 ptt_mod.h 的 kCtcssHz 逐项一致**
 * （下标就是传给 JNI 的值，改一边不改另一边就会发错亚音）。
 */
private val CTCSS_HZ = floatArrayOf(
    0f,
    67.0f, 69.3f, 71.9f, 74.4f, 77.0f, 79.7f, 82.5f, 85.4f, 88.5f, 91.5f,
    94.8f, 97.4f, 100.0f, 103.5f, 107.2f, 110.9f, 114.8f, 118.8f, 123.0f,
    127.3f, 131.8f, 136.5f, 141.3f, 146.2f, 151.4f, 156.7f, 162.2f, 167.9f,
    173.8f, 179.9f, 186.2f, 192.8f, 203.5f, 210.7f, 218.1f, 225.7f, 233.6f,
    241.8f, 250.3f
)

/** IF 降噪预设名，下标即 native 的 preset 值（9/15/31 点）。 */
private val IFNR_PRESETS = listOf("NOAA APT", "Voice", "Narrow Band")

/** 静噪模式名，下标即 native 的 squelchMode。 */
private val SQ_MODE_LABELS = listOf("关", "功率", "CTCSS 静音", "CTCSS 解码")

private fun ctcssLabel(idx: Int): String {
    if (idx <= 0) { return "关闭" }
    val hz = CTCSS_HZ.getOrElse(idx) { 0f }
    return if (hz <= 0f) "关闭" else String.format(java.util.Locale.US, "%.1f Hz", hz)
}

/** 芯片里只放数字（"88.5"），带单位会把 38 个 chip 撑得太宽。 */
private fun ctcssChipLabel(idx: Int): String {
    if (idx <= 0) { return "关闭" }
    val hz = CTCSS_HZ.getOrElse(idx) { 0f }
    if (hz <= 0f) { return "关闭" }
    return if (hz == kotlin.math.floor(hz)) {
        String.format(java.util.Locale.US, "%.0f", hz)
    } else {
        String.format(java.util.Locale.US, "%.1f", hz)
    }
}

/** 频率微调读数（折叠头摘要用）：0 显示"0"，其它带正负号，用 Hz/kHz 两档免得摘要把行撑满。 */
private fun trimLabel(hz: Int): String = when {
    hz == 0 -> "0"
    kotlin.math.abs(hz) < 1000 -> String.format(java.util.Locale.US, "%+d Hz", hz)
    else -> String.format(java.util.Locale.US, "%+.1f kHz", hz / 1000.0)
}

// 控件读数用的精确格式化在 core/FreqFormat.trimLabelValue()：纯函数、可在 JVM 单测里断言。
// 摘要留 trimLabel（空间小，缩写合适），控件读数用 FreqFormat 那份（分辨率不得粗于控件）。

// ---------------------------------------------------------------- 复用件

@Composable
fun PanelSection(title: String, content: @Composable () -> Unit) {
    val c = SdrTheme.colors
    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
        Text(
            title,
            color = c.textTertiary,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(bottom = 6.dp)
        )
        content()
    }
}

/**
 * 分组头：录制文件列表与书签页共用同一套。
 *
 * 只有一处差异用 [trailing] 表达（书签的文件夹有 ⋮，其余组没有），
 * 其余（高度、chevron、图标、底色、可访问性）必须完全一致——两处各画一份的结果是
 * 同一个 App 里出现两种组头，用户会以为是两种不同的东西。
 *
 * bgBase 比行底（bgSurface）暗一档，靠明度差分层，**不加边框也不做成卡片**：
 * 组头是分隔标记，不是可点的容器。
 *
 * 箭头用 `Outlined.ChevronRight` + 展开时 +90°：**默认态就是 identity**，
 * 折叠分支不做任何 transform，少一个"两处写法不一致"的入口。
 * 收起/展开的组名不能用 Crossfade 换箭头，也不能靠改 size 来"缩一下"——
 * 12×12dp 容器固定，旋转中心才不会让组名左右抖 1px。
 *
 * @param count 右侧读数（已格式化好，如 `6` 或 `3 个 · 1.4 GB`）
 * @param iconTint 组名图标颜色（默认 textSecondary；「未分类」降一档用 textTertiary）
 * @param trailingMenu 是否有 ⋮ 菜单。false 时 ⋮ 整块不渲染，**但仍保留 40dp 横向空间**：
 *   同一列表里有的组有 ⋮、有的没有，读数右边缘必须落在同一条竖线上（对齐优先于填满）。
 * @param trailing ⋮ 的内容，由调用方给（不同组的可做动作不同）
 */
@Composable
fun GroupHeader(
    title: String,
    count: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector = Icons.Default.Folder,
    iconTint: Color? = null,
    trailingMenu: Boolean = true,
    trailing: @Composable () -> Unit = {}
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    // 展开时 +90°（指向"下面有内容"），收起时 identity。
    // FastOutSlowInEasing 与内容展开动画同一个曲线；不用 spring——连续展开多个组时会叠加出晃动
    val angle by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing),
        label = "chevron"
    )
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(40.dp)
            .background(c.bgBase)
            .semantics(mergeDescendants = true) {
                heading()
                stateDescription = if (expanded) "已展开" else "已收起"
            }
            .clickable(onClick = onToggle)
            .padding(start = 12.dp, end = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            Icons.Outlined.ChevronRight,
            contentDescription = null,
            tint = c.textTertiary,
            // 固定 12×12：尺寸跟着内容变会让旋转时的组名左右抖
            modifier = Modifier
                .size(12.dp)
                .rotate(angle)
        )
        Spacer(Modifier.width(8.dp))
        Icon(
            icon,
            contentDescription = null,
            tint = iconTint ?: c.textSecondary,
            modifier = Modifier.size(14.dp)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            title,
            style = t.caption,
            fontWeight = FontWeight.Medium,
            color = c.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Text(
            count,
            style = t.caption,
            fontFamily = NumericFontFamily,
            color = c.textTertiary,
            maxLines = 1
        )
        Spacer(Modifier.width(4.dp))
        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
            if (trailingMenu) trailing()
        }
    }
}

/**
 * 组内容的展开/收起。
 *
 * 与组头箭头共用 180ms / FastOutSlowInEasing：箭头转完了内容还在动，
 * 或者反过来，都会被读成"点了两下"。
 * **不用 animateContentSize**：长列表里它会触发二次测量，滚动中掉帧。
 */
@Composable
fun GroupContent(expanded: Boolean, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visible = expanded,
        enter = expandVertically(animationSpec = tween(180, easing = FastOutSlowInEasing)),
        exit = shrinkVertically(animationSpec = tween(180, easing = FastOutSlowInEasing))
    ) {
        content()
    }
}

/** 菜单项：宽 200dp 的 DropdownMenu 里统一 44dp 高、18dp 图标。录音列表与书签页共用。 */
@Composable
fun PanelMenuItem(
    label: String,
    icon: ImageVector,
    tint: Color? = null,
    onClick: () -> Unit
) {
    val c = SdrTheme.colors
    DropdownMenuItem(
        text = { Text(label, style = SdrTheme.type.body, color = tint ?: c.textPrimary) },
        leadingIcon = {
            Icon(
                icon,
                contentDescription = null,
                tint = tint ?: c.textSecondary,
                modifier = Modifier.size(18.dp)
            )
        },
        onClick = onClick,
        modifier = Modifier.height(44.dp)
    )
}

/** 一条底部提示（可带一个动作，如「撤销」）。 */
data class SnackMessage(
    val message: String,
    val actionLabel: String? = null,
    val onAction: (() -> Unit)? = null,
    /** 自增序号：同一条文案连续弹两次时，计时器也要重新开始 */
    val seq: Int = 0
)

/**
 * 底部提示的状态。
 *
 * 做成独立状态而不是 `var message`：动作（撤销）要携带闭包，
 * 而"5 秒后自动消失"必须由 host 统一计时——散在各处的 `delay` 会互相打架。
 */
class SnackbarState {
    var current by mutableStateOf<SnackMessage?>(null)
        private set

    private var seq = 0

    fun show(message: String, actionLabel: String? = null, onAction: (() -> Unit)? = null) {
        seq++
        current = SnackMessage(message, actionLabel, onAction, seq)
    }

    fun dismiss() {
        current = null
    }

    /** 只关掉"这一条"：老的计时器不能把后弹的那条提前关掉。 */
    internal fun dismissIf(s: Int) {
        if (current?.seq == s) current = null
    }
}

@Composable
fun rememberSnackbarState(): SnackbarState = remember { SnackbarState() }

/**
 * 提示条本体（5 秒自动消失）。
 *
 * 摆放位置由调用方决定：文件列表放进自己的 Dialog 里（否则会被弹窗盖住），
 * 书签页放在面板底部（它本来就在主界面里）。
 */
@Composable
fun ActionSnackbarHost(state: SnackbarState, modifier: Modifier = Modifier) {
    val msg = state.current ?: return
    val c = SdrTheme.colors
    val t = SdrTheme.type
    LaunchedEffect(msg.seq) {
        delay(5_000)
        state.dismissIf(msg.seq)
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(c.bgSurfaceRaised)
            .padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            msg.message,
            style = t.caption,
            color = c.textSecondary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f)
                .padding(vertical = 12.dp)
        )
        val action = msg.onAction
        if (msg.actionLabel != null && action != null) {
            TextButton(onClick = {
                action()
                state.dismiss()
            }) { Text(msg.actionLabel, style = t.label, color = c.accentPrimary) }
        } else {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clickable { state.dismiss() },
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Default.Close,
                    contentDescription = "关闭提示",
                    tint = c.textTertiary,
                    modifier = Modifier.size(14.dp)
                )
            }
        }
    }
}

/**
 * 可折叠分区。
 *
 * 折叠头必须自己承担"我现在是什么状态"的信息：用户不展开也要能判断里面的参数有没有被改过，
 * 否则每次都要展开确认一遍。所以 [summary] 是必填的，不是装饰。
 *
 * 状态点只在两种情况下出现（[alert] 优先）：偏离默认（warning）/ 处于增强状态（accent）。
 * 都不满足时不画点——常态下多一个点就等于没点。
 */
@Composable
fun CollapsibleSection(
    title: String,
    summary: String,
    alert: Boolean = false,
    active: Boolean = false,
    defaultExpanded: Boolean = false,
    content: @Composable () -> Unit
) {
    val c = SdrTheme.colors
    var expanded by rememberSaveable { mutableStateOf(defaultExpanded) }
    // drawBehind 里不能读 CompositionLocal，颜色先取出来
    val lineColor = c.borderDefault

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .clickable { expanded = !expanded }
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                title,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = c.textPrimary,
                maxLines = 1
            )
            Spacer(Modifier.weight(1f))
            if (alert || active) {
                Box(
                    Modifier
                        .size(6.dp)
                        .background(if (alert) c.warning else c.accentPrimary, CircleShape)
                )
                Spacer(Modifier.width(6.dp))
            }
            Text(
                summary,
                fontSize = 12.sp,
                fontFamily = NumericFontFamily,
                color = c.textHint,
                maxLines = 1,
                // 必须显式 Ellipsis：默认 Clip 不产生 "…"，摘要被切断时"完整显示"的
                // 验收判据会**假通过**——看不见截断，就等于没测到截断。
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.width(8.dp))
            Icon(
                Icons.Default.ExpandMore,
                contentDescription = if (expanded) "收起 $title" else "展开 $title",
                tint = c.textHint,
                modifier = Modifier
                    .size(16.dp)
                    .rotate(if (expanded) 180f else 0f)
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut()
        ) {
            // 左侧 1dp 竖线用 drawBehind 画：用 fillMaxHeight + IntrinsicSize 会让
            // AnimatedVisibility 内部的测量变成 intrinsic 传递，滑块在展开动画里会跳一下。
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .drawBehind {
                        val x = 12.dp.toPx()
                        drawLine(
                            color = lineColor,
                            start = Offset(x, 0f),
                            end = Offset(x, size.height),
                            strokeWidth = 1.dp.toPx()
                        )
                    }
            ) {
                Column(
                    modifier = Modifier.padding(start = 25.dp, end = 12.dp, top = 6.dp, bottom = 4.dp)
                ) {
                    content()
                }
            }
        }
    }
}

/**
 * 带标题、读数与说明的滑块。
 *
 * 三档层级（这是用户最直接的抱怨"标题和说明一样大、颜色也一样"的根因）：
 * 标题 controlLabel 13sp/Medium/textPrimary → 滑块本体 → 说明 hint 11sp/textHint。
 * 读数用等宽数字 + 固定宽度，拖动时数字位数不变就不会把标题挤得左右抖。
 *
 * [step] > 0 时在这里做量化：滑块只能停在 step 的整数倍上，
 * 这样"带宽调到 12.5k"、"增益调到偶数 dB"是靠手势本身做到的，不靠用户的手抖运气。
 */
/**
 * 当前通道是否可编辑。
 *
 * 锁定态下必须把滑块**真正禁用**：只靠控制器丢弃写入是错的——
 * 滑块内部有自己的 local 状态，拖动时它照走，`value` 没变所以 `remember(value)` 也不重置，
 * 松手后拇指就停在拖到的位置，解锁后与真实数值对不上。
 */
val LocalChannelEditable = staticCompositionLocalOf { true }

@Composable
fun ValueSlider(
    title: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    label: String,
    hint: String? = null,
    step: Float = 0f,
    enabled: Boolean = true,
    disabledHint: String? = null,
    /**
     * 在轨道上标出参考位置的一小段竖线（如静噪的当前电平）。
     *
     * 只画在未填充的灰轨上：落在蓝轨或滑块底下时不画，视觉上就是被它们压住。
     * 超出 [range] 时不画——那说明这个读数与滑杆不是同一量纲。
     */
    marker: Float? = null,
    onChange: (Float) -> Unit
) {
    val c = SdrTheme.colors
    var local by remember(value) { mutableFloatStateOf(value) }
    val channelEditable = LocalChannelEditable.current
    val on = enabled && channelEditable

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 20.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                title,
                style = SdrTheme.type.controlLabel,
                color = if (on) c.textPrimary else c.textDisabled,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                label,
                style = SdrTheme.type.controlValue,
                color = if (on) c.textPrimary else c.textDisabled,
                textAlign = TextAlign.End,
                maxLines = 1,
                // Ellipsis 不是为了"让某个字号刚好通过"，而是让**任何**溢出都以 "…" 显形：
                // 默认 Clip 会把读数无声切断，截图与走查都看不出来。
                overflow = TextOverflow.Ellipsis,
                // 必须是非 weight 子项（按内容先测量），标题才吃剩余宽度；
                // 加 weight 会让读数与标题平分宽度，长读数照样被压。
                modifier = Modifier.widthIn(min = 72.dp)
            )
        }
        // 命中区必须是 48dp：外层给 height(40dp) 会把子项的 maxHeight 夹到 40，
        // Material3 的 minimumInteractiveComponentSize 一起被夹住，可点区域就只剩 40dp。
        // 轨道视觉仍居中（Slider 自己画得很细），多的 8dp 全给手指。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
            contentAlignment = Alignment.Center
        ) {
            Slider(
                value = local,
                onValueChange = {
                    val v = if (step > 0f) {
                        // 按**绝对栅格**取整，而不是相对 range.start。
                        // 视窗起点若不是步进的整数倍，相对取整会让每个落点都带着同样的偏移，
                        // 于是扫描停在 87.35/87.45 这种频率上，永远对不齐频道中心。
                        val q = round(it / step) * step
                        q.coerceIn(range.start, range.endInclusive)
                    } else {
                        it
                    }
                    local = v
                    onChange(v)
                },
                valueRange = range,
                // 外部禁用（含"通道已锁定"）时真的禁用，不让拇指动
                enabled = on,
                // 松手时对齐到权威值：被拒绝或被父层夹取时自动回弹，
                // 不会出现"滑块位置与数值对不上"
                onValueChangeFinished = { local = value },
                colors = SliderDefaults.colors(
                    thumbColor = c.accentPrimary,
                    activeTrackColor = c.accentPrimary,
                    inactiveTrackColor = c.borderDefault
                )
            )
            if (marker != null && on) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .drawBehind { drawMarker(marker, local, range, c.danger) }
                )
            }
        }
        // 不要因为"锁定"替换提示文案：字符串长短变了会改行数、连带改变整块高度，
        // 用户看到的就是"解锁一下，下面控件全跳位置"。锁定只体现在置灰与通道条图标上。
        val tip = if (!enabled && disabledHint != null) disabledHint else hint
        if (tip != null) {
            Text(
                tip,
                style = SdrTheme.type.hint,
                color = if (enabled) c.textHint else c.textDisabled,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 12.dp, top = 4.dp)
            )
        }
    }
}

/**
 * 把参考位置画成轨道上的一小段竖线。
 *
 * 坐标系就是滑杆的整个命中区：Material3 的轨道与游标都按"比例 × 宽度"铺满整宽
 * （实测游标中心与 `比例 × 宽度` 的误差在 1 px 以内），所以直接用比例换横坐标。
 * 轨道在命中区里垂直居中。
 *
 * 落在蓝轨区间（比例小于游标）或贴着游标时不画：这两处本来就该被上层压住，
 * 硬画会盖在滑块上。
 */
private fun DrawScope.drawMarker(
    marker: Float,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    color: Color
) {
    val span = range.endInclusive - range.start
    if (span <= 0f) return
    if (marker < range.start || marker > range.endInclusive) return
    fun xOf(v: Float) = ((v - range.start) / span).coerceIn(0f, 1f) * size.width
    val markX = xOf(marker)
    if (markX < xOf(value) + 4.dp.toPx()) return
    val half = 5.dp.toPx()
    val cy = size.height / 2f
    drawLine(
        color = color,
        start = Offset(markX, cy - half),
        end = Offset(markX, cy + half),
        strokeWidth = 2.dp.toPx(),
        cap = StrokeCap.Round
    )
}

@Composable
fun EmptyHint(text: String) {    Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
        // 这条文案是**引导正文**（"未连接设备。展开右上角菜单 → 连接 HackRF。"），
        // 告诉用户下一步怎么做，属于说明而不是状态词 —— 所以用 hint + textHint。
        // 原来的 textTertiary 在 bgSurfaceRaised 上只有 4.24:1，读不清；空面板上
        // 这是唯一的一行字，读不懂就等于没有引导。
        Text(text, style = SdrTheme.type.hint, color = SdrTheme.colors.textHint)
    }
}

private fun elapsed(ms: Long): String {
    val total = ms / 1000
    return "%02d:%02d:%02d".format(total / 3600, (total % 3600) / 60, total % 60)
}

/**
 * 从路径/URI 里剥出文件名。
 *
 * 自定义目录时 path 是 `content://`，`File(path).name` 会给出乱七八糟的东西，
 * 这里统一处理两种形式。
 */
fun displayName(path: String): String {
    if (path.isEmpty()) return ""
    if (path.startsWith("content://")) {
        val decoded = runCatching { android.net.Uri.decode(path) }.getOrDefault(path)
        return decoded.substringAfterLast('/').substringAfterLast(':').ifEmpty { decoded }
    }
    return File(path).name
}

/** 用 FileProvider 分享录音：Android 上 app 私有目录外部无法直接访问。 */
fun shareFile(ctx: android.content.Context, path: String) {
    if (path.isEmpty()) return
    runCatching {
        // 存到自定义目录时拿到的是 content:// URI，直接分享它；
        // 私有目录里的文件才需要 FileProvider 换 URI
        val uri = if (path.startsWith("content://")) {
            android.net.Uri.parse(path)
        } else {
            androidx.core.content.FileProvider.getUriForFile(
                ctx,
                "${ctx.packageName}.fileprovider",
                File(path)
            )
        }
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = RecordStorage.mimeOf(path)
            putExtra(android.content.Intent.EXTRA_STREAM, uri)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(android.content.Intent.createChooser(intent, "分享录音"))
    }
}

/** 录制选项行：左侧标题+说明，右侧开关。整行可点（与其它 Toggle 行一致）。 */
@Composable
private fun RecOptionRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onChange(!checked) }
    ) {
        Switch(
            checked = checked,
            onCheckedChange = null,
            enabled = enabled,
            colors = SwitchDefaults.colors(checkedTrackColor = c.accentPrimary)
        )
        Spacer(Modifier.width(10.dp))
        Column {
            Text(
                title,
                style = t.controlLabel,
                color = if (enabled) c.textPrimary else c.textDisabled
            )
            Text(
                subtitle,
                style = t.hint,
                color = if (enabled) c.textHint else c.textDisabled
            )
        }
    }
}
