package org.sdrpp.nativeapp.ui.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.sdrpp.nativeapp.R
import org.sdrpp.nativeapp.core.DemodMode
import org.sdrpp.nativeapp.core.FreqFormat
import org.sdrpp.nativeapp.core.STEP_STEPS_HZ
import org.sdrpp.nativeapp.core.SdrController
import org.sdrpp.nativeapp.core.SdrUiState
import org.sdrpp.nativeapp.core.stepLabel
import org.sdrpp.nativeapp.ui.theme.SdrTheme
import androidx.compose.ui.res.stringResource
import kotlin.math.roundToLong

/**
 * 调谐条：频率大字 + 步进档位 + 加减按钮。
 *
 * 这是全屏第二重要的区域（第一是频谱），所以放在控制区顶部常驻，
 * 不随 Tab 切换而消失——用户在任何 Tab 下都要能立刻改频率。
 */
@Composable
fun TuningBar(
    state: SdrUiState,
    controller: SdrController,
    modifier: Modifier = Modifier
) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type

    var stepIndex by remember { mutableStateOf(5) }  // 默认 10 kHz
    var editOpen by remember { mutableStateOf(false) }
    val step = STEP_STEPS_HZ[stepIndex.coerceIn(0, STEP_STEPS_HZ.lastIndex)]

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(c.bgSurface)
            .padding(horizontal = d.spaceLg, vertical = d.spaceSm)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // 频率读数：major 与 minor 分级排版，minor 用 0.62 倍字号，噪点少且层级清晰
            Row(
                modifier = Modifier
                    .weight(1f)
                    .clickable { editOpen = true },
                verticalAlignment = Alignment.Bottom
            ) {
                val parts = FreqFormat.forDisplay(state.tuning.vfoHz)
                Text(
                    text = parts.major,
                    style = t.freqDisplay,
                    color = c.textPrimary,
                    maxLines = 1
                )
                Text(
                    text = "." + parts.minor,
                    style = t.freqDisplay.copy(fontSize = t.freqDisplay.fontSize * 0.62f),
                    color = c.textPrimary.copy(alpha = 0.78f),
                    maxLines = 1
                )
                Spacer(Modifier.width(d.spaceSm))
                Text(
                    text = parts.unit,
                    style = t.label,
                    color = c.textSecondary,
                    modifier = Modifier.padding(bottom = d.spaceSm)
                )
            }

            IconButton(onClick = { controller.stepBy(-step) }) {
                Icon(
                    Icons.Default.Remove,
                    contentDescription = stringResource(R.string.spectrum_center),
                    tint = c.textPrimary,
                    modifier = Modifier.size(d.iconLg)
                )
            }
            IconButton(onClick = { controller.stepBy(step) }) {
                Icon(
                    Icons.Default.Add,
                    contentDescription = stringResource(R.string.spectrum_center),
                    tint = c.textPrimary,
                    modifier = Modifier.size(d.iconLg)
                )
            }
        }

        // 步进档位：横向滚动，选中项 12% accent 底
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(d.spaceXs)
        ) {
            STEP_STEPS_HZ.forEachIndexed { i, hz ->
                val selected = i == stepIndex
                Box(
                    modifier = Modifier
                        .height(28.dp)
                        .background(
                            if (selected) c.accentPrimary.copy(alpha = 0.12f) else c.bgSurfaceRaised,
                            RoundedCornerShape(d.radiusXs)
                        )
                        .then(
                            if (selected) Modifier.border(
                                1.dp, c.accentPrimary.copy(alpha = 0.35f),
                                RoundedCornerShape(d.radiusXs)
                            ) else Modifier
                        )
                        .clickable { stepIndex = i }
                        .padding(horizontal = d.spaceSm),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = stepLabel(hz),
                        style = t.caption.copy(fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal),
                        color = if (selected) c.accentPrimary else c.textSecondary
                    )
                }
            }
        }
    }

    if (editOpen) {
        FrequencyInputDialog(
            initial = state.tuning.vfoHz,
            onDismiss = { editOpen = false },
            onConfirm = { text ->
                editOpen = false
                controller.parseAndGoto(text)
            }
        )
    }
}

@Composable
private fun FrequencyInputDialog(
    initial: Long,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var text by remember { mutableStateOf(String.format("%.3f", initial / 1_000_000.0)) }
    val c = SdrTheme.colors
    val t = SdrTheme.type

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.spectrum_center), style = t.title) },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    textStyle = t.freqCompact,
                    supportingText = {
                        Text("MHz", style = t.caption, color = c.textTertiary)
                    }
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(text) }) {
                Text(stringResource(R.string.action_apply), color = c.accentPrimary)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_cancel), color = c.textSecondary)
            }
        },
        containerColor = c.bgOverlay
    )
}

/** 解调模式选择：横向 chips，不做下拉——模式切换是高频操作，两步变一步。 */
@Composable
fun ModeSelector(
    state: SdrUiState,
    controller: SdrController,
    modifier: Modifier = Modifier
) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type

    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = d.spaceLg),
        horizontalArrangement = Arrangement.spacedBy(d.spaceXs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        DemodMode.entries.forEach { mode ->
            val selected = state.demod.mode == mode
            Box(
                modifier = Modifier
                    .height(d.segmentHeight)
                    .background(
                        if (selected) c.accentPrimary.copy(alpha = 0.14f) else c.bgSurfaceRaised,
                        RoundedCornerShape(d.radiusSm)
                    )
                    .then(
                        if (selected) Modifier.border(
                            1.dp, c.accentPrimary.copy(alpha = 0.4f), RoundedCornerShape(d.radiusSm)
                        ) else Modifier
                    )
                    .clickable { controller.setDemodMode(mode) }
                    .padding(horizontal = d.spaceMd),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = mode.shortLabel,
                    style = t.label.copy(
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                    ),
                    color = if (selected) c.accentPrimary else c.textSecondary
                )
            }
        }
    }
}

/** 解调 Tab：模式 + 带宽/静噪/音量 + 开关。 */
@Composable
fun DemodTab(
    state: SdrUiState,
    controller: SdrController,
    modifier: Modifier = Modifier
) {
    val d = SdrTheme.dimen

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
    ) {
        Spacer(Modifier.height(d.spaceSm))
        ModeSelector(state, controller)
        Spacer(Modifier.height(d.spaceSm))

        ParameterSlider(
            label = stringResource(R.string.demod_bandwidth),
            value = state.demod.bandwidthHz.toFloat(),
            min = 100f,
            max = 250_000f,
            valueText = FreqFormat.bandwidth(state.demod.bandwidthHz),
            onValueChange = { controller.setBandwidth(it.roundToLong().toInt()) }
        )
        ParameterSlider(
            label = stringResource(R.string.demod_squelch),
            value = state.demod.squelchDb,
            min = -120f,
            max = 0f,
            valueText = FreqFormat.db(state.demod.squelchDb),
            onValueChange = { controller.setSquelch(it) }
        )
        ParameterSlider(
            label = stringResource(R.string.demod_volume),
            value = state.demod.volume,
            min = 0f,
            max = 1f,
            valueText = FreqFormat.percent(state.demod.volume),
            onValueChange = { controller.setVolume(it) }
        )

        ToggleRow(
            label = stringResource(R.string.demod_agc),
            checked = state.demod.agc,
            onCheckedChange = { controller.setAgc(it) }
        )
        ToggleRow(
            label = stringResource(R.string.demod_snap),
            checked = state.demod.snapToGrid,
            onCheckedChange = { controller.setSnapToGrid(it) }
        )
        Spacer(Modifier.height(d.spaceLg))
    }
}

/** 频点 Tab。列表同时是瀑布手势的键盘/读屏等价路径。 */
@Composable
fun BookmarksTab(
    state: SdrUiState,
    controller: SdrController,
    modifier: Modifier = Modifier
) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = d.spaceLg, vertical = d.spaceSm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = FreqFormat.compact(state.tuning.vfoHz, 3),
                style = t.freqSmall,
                color = c.textSecondary,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = { controller.addBookmark() }) {
                Icon(
                    Icons.Default.BookmarkAdd,
                    contentDescription = null,
                    modifier = Modifier.size(d.iconSm),
                    tint = c.accentPrimary
                )
                Spacer(Modifier.width(d.spaceXs))
                Text(stringResource(R.string.action_bookmark_add), color = c.accentPrimary, style = t.label)
            }
        }

        if (state.bookmarks.isEmpty()) {
            EmptyState(
                title = stringResource(R.string.action_bookmarks),
                body = stringResource(R.string.plugin_no_params)
            )
        } else {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                state.bookmarks.forEach { b ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = d.listRowTwoLine)
                            .clickable { controller.recallBookmark(b) }
                            .padding(horizontal = d.spaceLg),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(FreqFormat.compact(b.frequencyHz, 3), style = t.freqSmall, color = c.textPrimary)
                            Text(b.mode.shortLabel, style = t.caption, color = c.textTertiary)
                        }
                        IconButton(onClick = { controller.removeBookmark(b.id) }) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = null,
                                tint = c.textTertiary,
                                modifier = Modifier.size(d.iconMd)
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 录音 Tab。 */
@Composable
fun RecordingTab(
    state: SdrUiState,
    controller: SdrController,
    modifier: Modifier = Modifier
) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val active = state.recording.active
    val connected = state.connection == org.sdrpp.nativeapp.core.ConnectionState.Connected

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(d.spaceLg),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(d.spaceLg))
        Text(
            text = if (active) formatElapsed(state.recording.elapsedMs) else "--:--:--",
            style = t.freqCompact,
            color = if (active) c.danger else c.textTertiary
        )
        if (state.recording.fileName.isNotEmpty()) {
            Text(
                text = state.recording.fileName,
                style = t.caption,
                color = c.textTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = d.spaceXs)
            )
        }
        Spacer(Modifier.height(d.spaceLg))

        Row(
            modifier = Modifier
                .height(56.dp)
                .width(200.dp)
                .background(
                    if (active) c.dangerBg else c.bgSurfaceRaised,
                    RoundedCornerShape(d.radiusMd)
                )
                .clickable(enabled = connected) { controller.toggleRecording() },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            Icon(
                imageVector = if (active) Icons.Default.Stop else Icons.Default.FiberManualRecord,
                contentDescription = null,
                tint = when {
                    !connected -> c.textDisabled
                    active -> c.danger
                    else -> c.textPrimary
                },
                modifier = Modifier.size(d.iconLg)
            )
            Spacer(Modifier.width(d.spaceSm))
            Text(
                text = when {
                    !connected -> stringResource(R.string.spectrum_no_source)
                    active -> stringResource(R.string.action_stop)
                    else -> stringResource(R.string.action_record)
                },
                style = t.bodyMedium,
                color = if (!connected) c.textDisabled else c.textPrimary
            )
        }

        if (!active && state.recording.fileName.isEmpty()) {
            Spacer(Modifier.height(d.spaceLg))
            Text(
                text = stringResource(R.string.plugin_restart_required),
                style = t.caption,
                color = c.textTertiary,
                textAlign = TextAlign.Center
            )
        }
    }
}

// ---------------------------------------------------------------- 复用件

@Composable
fun ParameterSlider(
    label: String,
    value: Float,
    min: Float,
    max: Float,
    valueText: String,
    step: Float = 0f,
    onValueChange: (Float) -> Unit
) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type
    var local by remember(label) { mutableStateOf(value) }

    // 用普通数组而非 mutableStateOf：这个标志不该参与重组，更不该当 LaunchedEffect 的 key。
    // 之前把它作为 key，松手时它会先于 state 更新触发 effect，
    // 于是用旧 value 把滑杆重置回去——用户看到的就是"松手回弹"。
    val editing = remember(label) { booleanArrayOf(false) }

    LaunchedEffect(value) {
        if (!editing[0] && local != value) local = value
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = d.sliderRowHeight)
            .padding(horizontal = d.spaceLg)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = d.spaceSm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = t.body,
                color = c.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(valueText, style = t.freqSmall, color = c.accentPrimary)
        }
        Slider(
            value = local,
            onValueChange = {
                editing[0] = true
                local = it
            },
            onValueChangeFinished = {
                // 先提交再退出编辑态；反序会读到尚未更新的 value
                onValueChange(local)
                editing[0] = false
            },
            valueRange = min..max,
            steps = if (step > 0f) {
                (((max - min) / step).toInt() - 1).coerceAtLeast(0)
            } else 0,
            colors = SliderDefaults.colors(
                thumbColor = c.accentPrimary,
                activeTrackColor = c.accentPrimary,
                inactiveTrackColor = c.borderDefault
            ),
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
fun ToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = d.formRowHeight)
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = d.spaceLg),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = t.body,
            color = c.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange
        )
    }
}

@Composable
fun EmptyState(title: String, body: String) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type

    Column(
        modifier = Modifier.fillMaxSize().padding(d.spaceXl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(title, style = t.title, color = c.textSecondary)
        Spacer(Modifier.height(d.spaceSm))
        Text(
            body,
            style = t.body,
            color = c.textTertiary,
            textAlign = TextAlign.Center
        )
    }
}

private fun formatElapsed(ms: Long): String {
    val totalSec = ms / 1000
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return String.format(java.util.Locale.US, "%02d:%02d:%02d", h, m, s)
}
