package cn.pokebox.droidsdr.ui.panel

import android.content.pm.PackageManager
import android.Manifest
import androidx.core.content.ContextCompat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.material.icons.filled.Mic
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.ExpandMore
import cn.pokebox.droidsdr.core.TxFile
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.pokebox.droidsdr.core.AudioEncoders
import cn.pokebox.droidsdr.core.BandPlan
import cn.pokebox.droidsdr.core.Bookmark
import cn.pokebox.droidsdr.core.ConnectionState
import cn.pokebox.droidsdr.core.DemodMode
import cn.pokebox.droidsdr.core.DeempMode
import cn.pokebox.droidsdr.core.FreqFormat
import cn.pokebox.droidsdr.core.RecordStorage
import cn.pokebox.droidsdr.core.SdrController
import cn.pokebox.droidsdr.core.STEP_STEPS_HZ
import cn.pokebox.droidsdr.core.SdrUiState
import cn.pokebox.droidsdr.core.stepLabel
import cn.pokebox.droidsdr.core.VfoState
import cn.pokebox.droidsdr.core.normalizeDb
import cn.pokebox.droidsdr.core.vfoColor
import cn.pokebox.droidsdr.ui.theme.NumericFontFamily
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.ln
import kotlin.math.round
import kotlin.math.roundToInt

/**
 * 大字号频率读数 + 步进 + 直接输入。
 *
 * 与 SDR++ 一样，读数是最显眼的元素：调台时眼睛盯着的是频率，不是频谱。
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
    val vfo = state.selectedVfo
    val hz = vfo?.freqHz ?: state.view.centerHz
    val parts = FreqFormat.forDisplay(hz)

    // 粒度属于通道，不是全局：多通道时一路广播(100k)、一路对讲(12.5k) 是常态
    val stepHz = vfo?.stepHz ?: 1_000L
    var editing by remember { mutableStateOf(false) }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = parts.major,
                    color = if (vfo != null) vfoColor(vfo.slot) else c.textPrimary,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1
                )
                Text(
                    text = "." + parts.minor,
                    color = if (vfo != null) vfoColor(vfo.slot) else c.textPrimary,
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
                if (vfo != null) {
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = vfo.mode.label,
                        color = c.textSecondary,
                        style = t.caption,
                        modifier = Modifier.padding(bottom = 4.dp)
                    )
                }
            }
            Text(
                text = buildString {
                    append("带宽 ").append(vfo?.let { FreqFormat.bandwidth(it.bandwidthHz) } ?: "—")
                    append(" · 跨度 ").append(FreqFormat.bandwidth(state.view.spanHz.toInt()))
                    append(" · ").append(FreqFormat.sampleRate(state.sampleRateHz))
                },
                color = c.textTertiary,
                style = t.caption,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        // 步进选择（写入当前通道）
        StepSelector(stepHz) { vfo?.let { v -> controller.setVfoStep(v.id, it) } }
        Spacer(Modifier.width(6.dp))
        StepButton("−") { vfo?.let { controller.stepVfo(it.id, -stepHz) } }
        Spacer(Modifier.width(4.dp))
        StepButton("+") { vfo?.let { controller.stepVfo(it.id, stepHz) } }
        Spacer(Modifier.width(4.dp))
        Box(
            modifier = Modifier
                .size(36.dp)
                .clickable { editing = true },
            contentAlignment = Alignment.Center
        ) {
            Icon(Icons.Default.Edit, contentDescription = "输入频率", tint = c.textSecondary, modifier = Modifier.size(18.dp))
        }
        trailing?.invoke()
    }

    if (editing) {
        var text by remember { mutableStateOf(String.format(java.util.Locale.US, "%.6f", hz / 1e6)) }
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
                        isError = !controller.parseAndGoto(text) &&
                            text.isNotBlank() && text.toDoubleOrNull() == null
                    )
                    Text(
                        "直接回车按 MHz 解释；带单位（如 145.5 MHz、433920 kHz）按单位换算。",
                        style = t.hint,
                        color = c.textHint,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (controller.parseAndGoto(text)) editing = false
                }) { Text("跳转") }
            },
            dismissButton = { TextButton(onClick = { editing = false }) { Text("取消") } }
        )
    }
}

@Composable
private fun StepButton(label: String, onClick: () -> Unit) {
    val c = SdrTheme.colors
    Box(
        modifier = Modifier
            .size(36.dp)
            .background(c.bgSurfaceRaised, RoundedCornerShape(6.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(label, color = c.textPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun StepSelector(stepHz: Long, onSelect: (Long) -> Unit) {
    val c = SdrTheme.colors
    var open by remember { mutableStateOf(false) }
    Box {
        Box(
            modifier = Modifier
                .height(36.dp)
                .background(c.bgSurfaceRaised, RoundedCornerShape(6.dp))
                .clickable { open = true }
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(stepLabel(stepHz), color = c.textSecondary, fontSize = 11.sp)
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
    modifier: Modifier = Modifier
) {
    val c = SdrTheme.colors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        state.vfos.forEach { v ->
            VfoChip(
                vfo = v,
                selected = v.id == state.selectedVfoId,
                onClick = { controller.selectVfo(v.id) },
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
    }
}

@Composable
private fun VfoChip(
    vfo: VfoState,
    selected: Boolean,
    onClick: () -> Unit,
    onRemove: () -> Unit
) {
    val c = SdrTheme.colors
    val color = vfoColor(vfo.slot)
    Row(
        modifier = Modifier
            .height(32.dp)
            .background(if (selected) c.bgSelected else c.bgSurface, RoundedCornerShape(6.dp))
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = if (selected) color else c.borderSubtle,
                shape = RoundedCornerShape(6.dp)
            )
            .clickable(onClick = onClick)
            .padding(start = 8.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = "${vfo.slot + 1}",
            color = color,
            fontSize = 11.sp,
            fontWeight = FontWeight.Bold
        )
        if (vfo.recording) {
            // 录制中：红点常亮。多通道各自独立，没在录的通道不显示。
            Spacer(Modifier.width(4.dp))
            Box(
                Modifier
                    .size(6.dp)
                    .background(c.danger, CircleShape)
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
        if (selected && vfo.levelDb > -80f) {
            Spacer(Modifier.width(4.dp))
            LevelDot(vfo.levelDb)
        }
        Box(
            modifier = Modifier
                .size(24.dp)
                .clickable(enabled = selected) { onRemove() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Default.Close,
                contentDescription = "删除",
                tint = if (selected) c.textTertiary else Color.Transparent,
                modifier = Modifier.size(13.dp)
            )
        }
    }
}

/** 录音时的小电平点：比数字快，一眼能看出"这一路有没有在响"。 */
@Composable
private fun LevelDot(db: Float) {
    val c = SdrTheme.colors
    val v = normalizeDb(db, -70f, -10f)
    Box(
        modifier = Modifier
            .size(6.dp)
            .background(
                when {
                    v > 0.85f -> c.danger
                    v > 0.4f -> c.success
                    else -> c.textTertiary
                },
                RoundedCornerShape(3.dp)
            )
    )
}

/**
 * 当前 VFO 的解调面板。
 *
 * 参数集合与 SDR++ radio 模块严格对应：模式、带宽、静噪、音量、去加重。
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
        EmptyHint("未连接设备。展开右上角菜单 → 连接 HackRF。")
        return
    }

    Column(modifier = modifier.verticalScroll(rememberScrollState())) {
        // 发射放最上面：按住说话是最"即时"的动作，用户不看别的参数也要先能按到它。
        // 只在对讲类模式（NFM/WFM/AM/DSB）下出现——USB/LSB/CW/RAW 没有对应的调制器，
        // 显示一个必然失败的按钮比不显示更糟。
        if (supportsTx(vfo.mode)) {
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
                    Text(
                        BandPlan.nameFor(vfo.freqHz)?.let { "当前 $it 频段" } ?: "当前频段无推荐",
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
                    "USB/LSB/CW/RAW 只能接收，不支持发射",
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
                hint = "${FreqFormat.bandwidth(minBw)} – ${FreqFormat.bandwidth(maxBw)} · 该模式的可调范围",
                onChange = { controller.setVfoBandwidth(vfo.id, it.roundToInt()) }
            )
            // 带宽到顶时通道滤波器会把邻台一起放进来（WFM 250k 时通道 ±122.5k，
            // 而电台间隔只有 100k）。这时听到"两种声音"不是模式的问题，是带宽的问题。
            if (maxBw > minBw && vfo.bandwidthHz >= maxBw * 95 / 100) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "已接近该模式上限：邻台会一起被解调进来（听到叠加的声音就把带宽调小）",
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
            // 两条电平：通道电平看"解调出多强"（静音时也在动），输出电平看"实际多响"
            Spacer(Modifier.height(8.dp))
            LevelBar(label = "通道电平", db = vfo.rawLevelDb, muted = false)
            Spacer(Modifier.height(6.dp))
            LevelBar(label = "输出电平", db = vfo.levelDb, muted = vfo.muted)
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
                        "只停扬声器；解调与录制照常，可后台静默录音",
                        style = SdrTheme.type.hint,
                        color = SdrTheme.colors.textHint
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
                        if (delayOn) "${delayLabel(vfo.delayMs)} · 只延迟扬声器，录音仍是原速" else "关闭",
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
                    hint = "只延迟扬声器，录音仍是原速",
                    onChange = { controller.setVfoDelay(vfo.id, sliderToDelay(it)) }
                )
            }
        }
        // 静噪默认折叠：它是"信号不好才调"的参数，常开的两个开关 + 两个滑块
        // 会把音量与去加重挤到看不见。折叠头上的摘要已经能看出开没开、门限多少。
        val rfSqOn = vfo.rfSquelchDb > -119f
        val audioSqOn = vfo.squelchDb > -119f
        val squelchSummary = when {
            !rfSqOn && !audioSqOn -> "关"
            rfSqOn && audioSqOn -> "射频 ${FreqFormat.db(vfo.rfSquelchDb)} · 音频 ${FreqFormat.db(vfo.squelchDb)}"
            rfSqOn -> "射频 ${FreqFormat.db(vfo.rfSquelchDb)}"
            else -> "音频 ${FreqFormat.db(vfo.squelchDb)}"
        }
        CollapsibleSection(
            title = "静噪",
            summary = squelchSummary,
            alert = false,
            active = rfSqOn || audioSqOn,
            defaultExpanded = false
        ) {
            // 射频静噪：对讲机那种"信号不够强就不出声"。判断在解调前，
            // 弱信号不会先放出一片噪声再压掉。
            val rfOn = vfo.rfSquelchDb > -119f
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        if (rfOn) {
                            controller.setVfoRfSquelch(vfo.id, -120f)
                        } else {
                            val t = (vfo.rfLevelDb - 6f).coerceIn(-110f, -20f)
                            controller.setVfoRfSquelch(vfo.id, t)
                        }
                    }
            ) {
                Switch(
                    checked = rfOn,
                    onCheckedChange = null,
                    colors = SwitchDefaults.colors(checkedTrackColor = SdrTheme.colors.accentPrimary)
                )
                Spacer(Modifier.width(10.dp))
                Column {
                    Text("射频静噪（信号强度）", color = SdrTheme.colors.textPrimary, style = SdrTheme.type.body)
                    Text(
                        "当前 ${FreqFormat.db(vfo.rfLevelDb)}" +
                            if (rfOn) " · 门限 ${FreqFormat.db(vfo.rfSquelchDb)}" else " · 关闭",
                        style = SdrTheme.type.hint,
                        color = SdrTheme.colors.textHint
                    )
                }
            }
            if (rfOn) {
                ValueSlider(
                    title = "门限",
                    value = vfo.rfSquelchDb,
                    range = -120f..-20f,
                    label = FreqFormat.db(vfo.rfSquelchDb),
                    step = 1f,
                    hint = "解调前按通道功率判定：低于门限直接把信号切断，不出声也没噪声。",
                    onChange = { controller.setVfoRfSquelch(vfo.id, it) }
                )
            }

            Spacer(Modifier.height(10.dp))

            // 音频静噪：解调之后再压，弱信号会先听到一片噪声，适合"能听到就行"的场景
            val on = vfo.squelchDb > -119f
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        controller.setVfoSquelch(vfo.id, if (on) -120f else -70f)
                    }
            ) {
                Switch(
                    checked = on,
                    onCheckedChange = null,
                    colors = SwitchDefaults.colors(checkedTrackColor = SdrTheme.colors.accentPrimary)
                )
                Spacer(Modifier.width(10.dp))
                Column {
                    Text("音频静噪", color = SdrTheme.colors.textPrimary, style = SdrTheme.type.body)
                    Text(
                        if (on) "门限 ${FreqFormat.db(vfo.squelchDb)}" else "关闭",
                        style = SdrTheme.type.hint,
                        color = SdrTheme.colors.textHint
                    )
                }
            }
            if (on) {
                ValueSlider(
                    title = "门限",
                    value = vfo.squelchDb,
                    range = -100f..-20f,
                    label = FreqFormat.db(vfo.squelchDb),
                    step = 1f,
                    hint = "按解调后音频的 RMS 判定，低于门限时静音。",
                    onChange = { controller.setVfoSquelch(vfo.id, it) }
                )
            }
        }
        // ---- WFM 专属：立体声 / 低通 / 高通 / RDS，逐项对应 SDR++ WFM 菜单里的勾选框 ----
        if (vfo.mode == DemodMode.WFM) {
            PanelSection("WFM 解码") {
                ToggleRow(
                    "立体声",
                    if (vfo.stereo) "19 kHz 导频 + 38 kHz 差信号" else "强制单声道（弱信号时更干净）",
                    vfo.stereo
                ) { controller.setVfoStereo(vfo.id, it) }
                ToggleRow(
                    "音频低通",
                    if (vfo.lowPass) "解调器内部 15 kHz，滤掉导频与 RDS 残留" else "关",
                    vfo.lowPass
                ) { controller.setVfoLowPass(vfo.id, it) }
                // 这一项以前是常开的，等于给所有广播强行加了 300 Hz 砖墙高通，
                // 200 Hz 以下被削掉上百 dB —— "声音单薄、没低音"就是这么来的。
                ToggleRow(
                    "300 Hz 高通",
                    if (vfo.highPass) "已开：低音被削（SDR++ 默认关闭）" else "关（听音乐保持关闭）",
                    vfo.highPass
                ) { controller.setVfoHighPass(vfo.id, it) }
                ToggleRow(
                    "RDS 解码",
                    if (vfo.rds) "解析 57 kHz 副载波上的电台名与文本" else "关",
                    vfo.rds
                ) { controller.setVfoRds(vfo.id, it) }

                if (vfo.rds) {
                    val r = vfo.rdsInfo
                    Spacer(Modifier.height(8.dp))
                    when {
                        !r.any -> Text(
                            "等待 RDS 组…（这个电台可能不发 RDS，或者信号还不够强）",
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

@Composable
private fun LevelBar(label: String, db: Float, muted: Boolean) {
    val c = SdrTheme.colors
    // 量程 -80..-6：音量调小后电平会低到 -75 左右，用 -70 起跳就看不到了
    val v = if (muted) 0f else normalizeDb(db, -80f, -6f)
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
                .background(c.bgSunken, RoundedCornerShape(3.dp))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(v)
                    .height(6.dp)
                    .background(if (v > 0.9f) c.danger else c.success, RoundedCornerShape(3.dp))
            )
        }
        Spacer(Modifier.width(8.dp))
        Text(
            if (muted) "静音" else FreqFormat.db(db),
            // 数值是这行的重点：11sp 等宽保持（62dp 列只装得下 11sp 的 59.4dp），
            // 亮度用满 primary 把它和左侧标签分开。
            style = SdrTheme.type.caption,
            color = c.textPrimary,
            modifier = Modifier.width(62.dp)
        )
    }
}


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
 * 模式按钮网格：4 列 × 2 行，与 SDR++ radio 模块的排列一致。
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

@Composable
fun RecordPanel(
    state: SdrUiState,
    controller: SdrController,
    modifier: Modifier = Modifier
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val ctx = LocalContext.current

    Column(modifier = modifier.verticalScroll(rememberScrollState())) {
        RecordLocationSection(state, controller)
        ChannelAudioRecordSection(state, controller)

        PanelSection("IQ 录制") {
            Text(
                "录制的是解调前的基带 IQ（cs16 WAV，双声道 I/Q），" +
                    "中心频率与采样率写在文件名里。这样录下来的信号可以事后用 SDR++ 的 File 源回放，" +
                    "换带宽、换解调模式重新分析。",
                style = t.hint,
                color = c.textHint
            )
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                RecordButton(state.recording.active) { controller.toggleRecording() }
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(
                        when {
                            state.recording.active -> "录制中"
                            state.recording.saving -> "正在保存到所选目录…"
                            else -> "空闲"
                        },
                        color = if (state.recording.active) c.danger else c.textSecondary,
                        style = t.body
                    )
                    if (state.recording.active) {
                        Text(elapsed(state.recording.elapsedMs), color = c.textPrimary, fontSize = 20.sp)
                    }
                }
            }
            if (state.recording.active) {
                Spacer(Modifier.height(8.dp))
                Text(state.recording.fileName, style = t.caption, color = c.textTertiary)
                Spacer(Modifier.height(6.dp))
                Text(
                    "数据量约 ${estimateMbPerMinute(state.sampleRateHz)} MB/分钟。",
                    style = t.hint,
                    color = c.textHint
                )
            }
        }

        TxSection(state, controller)

        if (state.recording.path.isNotEmpty() && !state.recording.active) {
            PanelSection("最近一次录制") {
                if (state.recording.copyFailed) {
                    Text(
                        "没能保存到所选文件夹，文件仍在应用私有目录。",
                        style = t.caption,
                        color = c.warning
                    )
                    Spacer(Modifier.height(4.dp))
                }
                Text(displayName(state.recording.path), style = t.caption, color = c.textSecondary)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { shareFile(ctx, state.recording.path) }) {
                        Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("分享")
                    }
                }
            }
        }

        PanelSection("说明") {
            Text(
                "· 无论存到哪儿都不需要存储权限：自定义目录走系统的目录授权（SAF）。\n" +
                    "· 采样率 2 MS/s 时约 23 MB/分钟；提高到 10 MS/s 会到 115 MB/分钟。\n" +
                    "· 录制与播放并行，录制不影响当前的解调与收听。",
                style = t.hint,
                color = c.textHint
            )
        }
        Spacer(Modifier.height(24.dp))
    }
}

/**
 * 录音保存位置。
 *
 * 通道音频与 IQ 录制共用同一个目录设置。目录由系统的 SAF 选择器指定
 * （`ACTION_OPEN_DOCUMENT_TREE`），选一次授权就持久化，重启不用重选。
 *
 * 这里的"自定义目录"不是把 native 的输出路径掰过去——`content://` 没有文件路径，
 * 所以录制期间照旧写 app 私有目录，停止后再把成品复制进所选目录，详见 `RecordStorage`。
 */
@Composable
private fun RecordLocationSection(state: SdrUiState, controller: SdrController) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val ctx = LocalContext.current
    var showFiles by remember { mutableStateOf(false) }

    // 系统目录选择器：返回一棵树的 URI，之后所有录制都往这里存
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            controller.setRecordTree(uri, RecordStorage.label(ctx, uri))
        }
    }

    PanelSection("保存位置") {
        val custom = !state.recordTreeUri.isNullOrEmpty()
        // 授权可能因重装/系统清理失效，此时写不进去，得先说清楚
        val permOk = remember(state.recordTreeUri) {
            val u = state.recordTreeUri
            if (u.isNullOrEmpty()) true
            else runCatching {
                RecordStorage.hasPermission(ctx, android.net.Uri.parse(u))
            }.getOrDefault(false)
        }
        Text(
            if (custom) state.recordTreeLabel.ifEmpty { "已选文件夹" } else "应用私有目录",
            style = t.body,
            color = if (custom) c.accentPrimary else c.textPrimary
        )
        Spacer(Modifier.height(4.dp))
        Text(
            when {
                !permOk -> "该文件夹的访问授权已失效，录音会先存在应用内，搬运会失败。请重新选择一次。"
                custom -> "录音停止后会复制到该文件夹，随后删除应用内的暂存文件。"
                else -> "默认存在应用私有目录（files/recordings），卸载应用时会被一起删除。"
            },
            style = t.hint,
            color = if (!permOk) c.warning else c.textHint
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { runCatching { picker.launch(null) } }) {
                Text(if (custom) "更换文件夹" else "选择文件夹")
            }
            if (custom) {
                TextButton(onClick = { controller.setRecordTree(null, null) }) {
                    Text("恢复默认")
                }
            }
        }
        // 私有目录在系统文件管理器里看不到，必须有这么个出口
        TextButton(onClick = { showFiles = true }) {
            Text("查看录制文件")
        }
    }

    if (showFiles) {
        RecordingFilesDialog(
            treeUri = state.recordTreeUri?.let { runCatching { android.net.Uri.parse(it) }.getOrNull() },
            onDismiss = { showFiles = false },
            onRemoved = { controller.forgetRecording(it) }
        )
    }
}

/**
 * 通道音频录制。
 *
 * 与下面的 IQ 录制是两条独立的路：IQ 是解调前的基带（每 MB 只够几十毫秒），
 * 这里录的是**该通道解码后的音频**，一分钟只有几 MB。
 */
@Composable
private fun ChannelAudioRecordSection(state: SdrUiState, controller: SdrController) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val ctx = LocalContext.current
    val vfo = state.selectedVfo
    val rec = state.channelRec

    PanelSection("通道音频录制") {
        if (vfo == null) {
            Text("未连接设备", style = t.caption, color = c.textTertiary)
            return@PanelSection
        }
        Text(
            "录制 ${vfo.slot + 1} 号通道解码后的音频。静音时照样录（后台静默录音）。",
            style = t.hint,
            color = c.textHint
        )
        Spacer(Modifier.height(8.dp))

        // 格式
        // 补标题：同一个分区里"采样率"有标题、格式 chips 没有，会让人以为格式是上面说明的一部分。
        Text("音频格式", style = t.controlLabel, color = c.textPrimary)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            AudioEncoders.Format.entries.forEach { f ->
                val available = AudioEncoders.isAvailable(f)
                SmallChip(
                    label = f.label,
                    active = rec.format == f.label,
                    enabled = available && !rec.active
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

        // 采样率（OGG 用 Opus，固定 48k）
        Spacer(Modifier.height(6.dp))
        val isOgg = rec.format == "OGG"
        Text(
            if (isOgg) "采样率：48 kHz（Opus 固定）" else "采样率",
            style = t.controlLabel,
            color = c.textPrimary
        )
        if (!isOgg) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf(48000, 32000, 24000, 16000).forEach { r ->
                    SmallChip(
                        label = "${r / 1000}k" + if (r == 48000) "（原样）" else "",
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

        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            RecordButton(rec.active) { controller.toggleChannelRecording() }
            Spacer(Modifier.width(12.dp))
            Column {
                Text(
                    if (rec.active) "录制中 · ${rec.format}" else "未录制",
                    color = if (rec.active) c.danger else c.textSecondary,
                    style = t.body
                )
                if (rec.active) {
                    Text(elapsed(rec.elapsedMs), color = c.textPrimary, fontSize = 20.sp)
                    Text(rec.fileName, style = t.caption, color = c.textTertiary)
                }
            }
        }
        if (!rec.active && rec.copyFailed) {
            Spacer(Modifier.height(6.dp))
            Text(
                "没能保存到所选文件夹（目录可能已被删除或授权失效）。" +
                    "文件还在应用私有目录，可以用下面的「分享上一个文件」导出，或重新选一个文件夹。",
                style = t.caption,
                color = c.warning
            )
        }
        if (!rec.active && rec.path.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            TextButton(onClick = { shareFile(ctx, rec.path) }) {
                Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("分享上一个文件")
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

@Composable
private fun RecordButton(active: Boolean, onClick: () -> Unit) {
    val c = SdrTheme.colors
    Row(
        modifier = Modifier
            .height(44.dp)
            .background(
                if (active) c.dangerBg else c.bgSurfaceRaised,
                RoundedCornerShape(8.dp)
            )
            .border(1.dp, if (active) c.danger else c.borderDefault, RoundedCornerShape(8.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (active) Icons.Default.Stop else Icons.Default.FiberManualRecord,
            contentDescription = null,
            tint = if (active) c.danger else c.textPrimary,
            modifier = Modifier.size(18.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            if (active) "停止" else "开始录制",
            color = if (active) c.danger else c.textPrimary,
            style = SdrTheme.type.body
        )
    }
}

// ---------------------------------------------------------------- 书签

@Composable
fun BookmarkPanel(
    state: SdrUiState,
    controller: SdrController,
    modifier: Modifier = Modifier
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type

    Column(modifier = modifier.verticalScroll(rememberScrollState())) {
        PanelSection("书签") {
            TextButton(onClick = { controller.addBookmark() }) {
                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("保存当前频率")
            }
            if (state.bookmarks.isEmpty()) {
                Text("还没有书签。", style = t.caption, color = c.textTertiary)
            }
            state.bookmarks.forEach { b: Bookmark ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { controller.recallBookmark(b) }
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(FreqFormat.compact(b.frequencyHz, 4), color = c.textPrimary, style = t.body)
                        Text(b.mode.label, style = t.caption, color = c.textTertiary)
                    }
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clickable { controller.removeBookmark(b.id) },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = "删除",
                            tint = c.textTertiary,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

/**
 * IQ 发射：把录下来的基带原样发回去。
 *
 * HackRF 是半双工的 —— 发射期间接收会被自动停掉，发完恢复（native 侧处理）。
 * 采样率跟随录音文件头，不在这里选：改了速度波形就变形了。
 */
@Composable
private fun TxSection(state: SdrUiState, controller: SdrController) {
    val c = SdrTheme.colors
    val t = SdrTheme.type

    // 不一定刚连接过——进这一页就把已有的录音扫出来
    LaunchedEffect(Unit) { controller.refreshTxFiles() }

    PanelSection("IQ 发射") {
        Text(
            "把录下来的 IQ 原样发回去：采样率、中心频率都取自文件头，波形不改。",
            style = t.hint,
            color = c.textHint
        )

        if (state.tx.files.isEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text("暂无可发射的录音（先在上面录一段）", style = t.caption, color = c.warning)
            return@PanelSection
        }

        Spacer(Modifier.height(8.dp))
        Text("录音文件（${state.tx.files.size}）", style = t.controlLabel, color = c.textPrimary)
        Spacer(Modifier.height(4.dp))
        // 平时只露当前选中的那一条，其余收进弹窗——列表长了也不用滚面板
        val cur = state.tx.files.firstOrNull { it.name == state.tx.selected }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(c.bgSurfaceRaised)
                .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    cur?.name ?: "未选择",
                    style = t.body,
                    color = c.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    cur?.let { metaLine(it) } ?: "",
                    style = t.caption,
                    color = c.textTertiary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(
                onClick = { controller.setTxListOpen(true) },
                modifier = Modifier.size(40.dp)
            ) {
                Icon(Icons.Default.MoreVert, contentDescription = "更多", tint = c.textSecondary)
            }
        }

        Spacer(Modifier.height(10.dp))
        ValueSlider(
            title = "TX 增益",
            value = state.tx.vgaGainDb.toFloat(),
            range = 0f..47f,
            step = 1f,
            label = "${state.tx.vgaGainDb} dB",
            hint = "IQ 发射的功率，只影响发射幅度，不改波形",
            onChange = { controller.setTxGain(it.roundToInt()) }
        )

        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clickable { controller.setTxAmp(!state.tx.amp) }
        ) {
            Switch(
                checked = state.tx.amp,
                onCheckedChange = null,
                colors = SwitchDefaults.colors(checkedTrackColor = c.accentPrimary)
            )
            Spacer(Modifier.width(10.dp))
            Text("RF 功放（AMP）", color = c.textPrimary, style = t.body)
        }

        Spacer(Modifier.height(12.dp))
        // 尺寸对齐录制按钮（44dp 高），整行宽方便点
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .background(
                    if (state.tx.playing) c.dangerBg else c.bgSurfaceRaised,
                    RoundedCornerShape(8.dp)
                )
                .border(
                    1.dp,
                    if (state.tx.playing) c.danger else c.borderDefault,
                    RoundedCornerShape(8.dp)
                )
                .clickable(enabled = state.connection == ConnectionState.Connected) {
                    if (state.tx.playing) controller.stopTx() else controller.startTx()
                },
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = if (state.tx.playing) Icons.Default.Stop else Icons.Default.PlayArrow,
                contentDescription = null,
                tint = if (state.tx.playing) c.danger else c.accentPrimary,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(
                if (state.tx.playing) {
                    "发射中 ${(state.tx.progress * 100).toInt()}%"
                } else {
                    "发射"
                },
                style = t.label,
                color = if (state.tx.playing) c.danger else c.accentPrimary
            )
            if (state.tx.playing) {
                Spacer(Modifier.width(12.dp))
                // 进度条压在按钮里，不用另开一行
                LinearProgressIndicator(
                    progress = { state.tx.progress },
                    modifier = Modifier
                        .weight(1f)
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    color = c.danger,
                    trackColor = c.bgBase,
                )
            }
        }
        if (state.tx.playing) {
            Text("发射期间接收暂停，结束后自动恢复原参数", style = t.hint, color = c.textHint)
        }
        state.tx.error?.let {
            Spacer(Modifier.height(4.dp))
            Text(it, style = t.caption, color = c.warning)
        }
    }

    if (state.tx.listOpen) {
        TxFileListDialog(state, controller)
    }

    // 刚录完：允许改名，默认就是自动生成的那个名字，直接确定也不影响
    state.tx.pendingRename?.let { pending ->
        var text by remember(pending) { mutableStateOf(pending.removeSuffix(".wav")) }
        var err by remember(pending) { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { controller.dismissRename() },
            title = { Text("给这段录音起个名字") },
            text = {
                Column {
                    Text(
                        "留空点确定就保持现在的名字",
                        style = t.hint,
                        color = c.textHint
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it; err = null },
                        singleLine = true,
                        isError = err != null,
                        label = { Text(".wav 会自动补") }
                    )
                    err?.let {
                        Spacer(Modifier.height(4.dp))
                        Text(it, style = t.caption, color = c.danger)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val e = controller.renameTxFile(pending, text.ifBlank { pending })
                    if (e != null) { err = e }
                }) { Text("确定", color = c.accentPrimary) }
            },
            dismissButton = {
                TextButton(onClick = { controller.dismissRename() }) {
                    Text("保持原名", color = c.textSecondary)
                }
            }
        )
    }
}

/**
 * 文件列表弹窗：选、删、长按改名都在这里。
 *
 * 主面板只显示当前选中的一条，列表再长也不会把面板撑开。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TxFileListDialog(state: SdrUiState, controller: SdrController) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    AlertDialog(
        onDismissRequest = { controller.setTxListOpen(false) },
        title = { Text("选择录音（${state.tx.files.size}）") },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "点一行选中，点右侧垃圾桶删除，长按改名",
                    style = t.hint,
                    color = c.textHint
                )
                Spacer(Modifier.height(8.dp))
                state.tx.files.forEach { f ->
                    val on = f.name == state.tx.selected
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (on) c.accentSubtle else Color.Transparent)
                            .combinedClickable(
                                onClick = { controller.selectTxFile(f.name) },
                                onLongClick = { controller.promptRename(f.name) }
                            )
                            .padding(start = 6.dp, end = 2.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(
                            selected = on,
                            onClick = { controller.selectTxFile(f.name) },
                            colors = RadioButtonDefaults.colors(selectedColor = c.accentPrimary)
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                f.name,
                                style = t.body,
                                color = if (on) c.textPrimary else c.textSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                metaLine(f),
                                style = t.caption,
                                color = c.textTertiary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        IconButton(
                            onClick = { controller.deleteTxFile(f.name) },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = "删除 ${f.name}",
                                tint = c.danger,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { controller.setTxListOpen(false) }) {
                Text("关闭", color = c.accentPrimary)
            }
        }
    )
}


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
                "麦克风权限已授予，再按住说话即可发射",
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
            DemodMode.WFM -> "广播 FM · Δf 75 kHz · 含 19k 立体声导频（单麦克风，两声道相同）"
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
            hint = "发送时自动调整语音电平，100% 约满频偏",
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
            hint = "对讲机灯亮却不出声时，先把增益拉满再开 AMP（近距离测试才用）",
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
            hint = "HackRF 晶振误差在 430 MHz 约 ±8 kHz，按住说话前先补这段偏差",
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
                "选小了：信号灯亮但听不见；选大了：占邻道、接收端破音。不确定就从 12.5k 试",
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
                "对讲机开了亚音就必须发同一个频点，否则它一直静音（载波灯照样亮）",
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
            "打开后只发单音，能分清是链路不通还是参数不对",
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

/** 列表第二行：体积 · 录制时间 · 中心频率（改了名就没有频率那段了）。 */
private fun metaLine(f: TxFile): String {
    val sb = StringBuilder(String.format(java.util.Locale.US, "%.1f MB", f.mb))
    if (f.timeMs > 0L) {
        sb.append(" · ")
        sb.append(java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(f.timeMs)))
    }
    f.freqHz?.let {
        sb.append(" · ")
        sb.append(String.format(java.util.Locale.US, "%.3f MHz", it / 1e6))
    }
    return sb.toString()
}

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
    onChange: (Float) -> Unit
) {
    val c = SdrTheme.colors
    var local by remember(value) { mutableFloatStateOf(value) }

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
                color = if (enabled) c.textPrimary else c.textDisabled,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                label,
                style = SdrTheme.type.controlValue,
                color = if (enabled) c.textPrimary else c.textDisabled,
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
                        val q = range.start + round((it - range.start) / step) * step
                        q.coerceIn(range.start, range.endInclusive)
                    } else {
                        it
                    }
                    local = v
                    onChange(v)
                },
                valueRange = range,
                enabled = enabled,
                colors = SliderDefaults.colors(
                    thumbColor = c.accentPrimary,
                    activeTrackColor = c.accentPrimary,
                    inactiveTrackColor = c.borderDefault
                )
            )
        }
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

@Composable
fun EmptyHint(text: String) {
    Box(modifier = Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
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
