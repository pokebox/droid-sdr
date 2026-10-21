package org.sdrpp.nativeapp.ui.plugin

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.sdrpp.nativeapp.core.UiNode
import org.sdrpp.nativeapp.core.formatValue
import org.sdrpp.nativeapp.ui.theme.SdrTheme
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 把插件下发的控件树渲染成原生表单。
 *
 * 设计约束：
 * - 所有控件都能被 TalkBack 逐个聚焦（滑杆不合并进自绘画布）；
 * - 标签单行截断，值右对齐——参数名可能很长（英文比中文长 30–50%），换行会把行高撑乱；
 * - [UiNode.pending] 为真时整行降低透明度并显示细进度环，表示"已下发但模块尚未回填"。
 */
@Composable
fun DynamicForm(
    nodes: List<UiNode>,
    onValueChange: (id: String, value: Any) -> Unit,
    onAction: (id: String) -> Unit,
    modifier: Modifier = Modifier
) {
    val expanded = remember { mutableStateMapOf<String, Boolean>() }

    Column(modifier = modifier.fillMaxWidth()) {
        nodes.forEach { node ->
            when (node) {
                is UiNode.Group -> {
                    val isExpanded = expanded.getOrPut(node.id) { node.initiallyExpanded }
                    GroupCard(
                        title = node.title,
                        expanded = isExpanded,
                        onToggle = { expanded[node.id] = !isExpanded }
                    ) {
                        AnimatedVisibility(visible = isExpanded) {
                            Column {
                                node.children.forEach { child ->
                                    FormRow(child, onValueChange, onAction)
                                }
                            }
                        }
                    }
                }
                else -> FormRow(node, onValueChange, onAction)
            }
        }
    }
}

@Composable
private fun FormRow(
    node: UiNode,
    onValueChange: (String, Any) -> Unit,
    onAction: (String) -> Unit
) {
    when (node) {
        is UiNode.Slider -> SliderRow(node, onValueChange)
        is UiNode.IntSlider -> IntSliderRow(node, onValueChange)
        is UiNode.Combo -> ComboRow(node, onValueChange)
        is UiNode.Checkbox -> CheckboxRow(node, onValueChange)
        is UiNode.TextInput -> TextInputRow(node, onValueChange)
        is UiNode.Button -> ButtonRow(node, onAction)
        is UiNode.Text -> TextRow(node)
        is UiNode.Table -> TableBlock(node)
        is UiNode.Group -> Unit  // 顶层已处理
    }
}

@Composable
private fun SliderRow(
    node: UiNode.Slider,
    onValueChange: (String, Any) -> Unit
) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type

    // 拖动过程中用本地值，松手才回传，避免每一像素都触发一次 JNI。
    // R1 编辑保护：编辑期间忽略模块回填，否则回填值会在拖动途中把把手拽回去（表现为打滑）。
    var local by remember(node.id) { mutableStateOf(node.value) }
    var editing by remember(node.id) { mutableStateOf(false) }
    LaunchedEffect(node.value, editing) {
        if (!editing) {
            // R4 死区过滤：变化小于半个 step 不更新，避免把手每帧抖动
            val deadband = if (node.step > 0f) node.step / 2f else abs(node.value) * 1e-4f
            if (abs(node.value - local) > deadband) local = node.value
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = d.sliderRowHeight)
            .padding(horizontal = d.spaceLg)
            .alpha(if (node.enabled) 1f else 0.4f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = d.spaceSm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = node.label,
                style = t.body,
                color = c.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (node.pending) {
                CircularProgressIndicator(
                    modifier = Modifier.size(12.dp),
                    strokeWidth = 1.5.dp,
                    color = c.accentPrimary
                )
                Spacer(Modifier.width(d.spaceXs))
            }
            Text(
                text = formatValue(local, node.format) + if (node.pending) " …" else "",
                style = t.freqSmall,
                color = if (node.pending) c.textTertiary else c.accentPrimary
            )
        }
        Slider(
            value = local,
            onValueChange = {
                editing = true
                local = it
            },
            onValueChangeFinished = {
                editing = false
                onValueChange(node.id, local)
            },
            valueRange = node.min..node.max,
            steps = if (node.step > 0f) {
                (((node.max - node.min) / node.step).roundToInt() - 1).coerceAtLeast(0)
            } else 0,
            enabled = node.enabled,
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
private fun IntSliderRow(
    node: UiNode.IntSlider,
    onValueChange: (String, Any) -> Unit
) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type

    var local by remember(node.id) { mutableStateOf(node.value.toFloat()) }
    var editing by remember(node.id) { mutableStateOf(false) }
    LaunchedEffect(node.value, editing) {
        // 整数滑杆的 step 恒为 1，死区取半个档位即可
        if (!editing && abs(node.value - local) > 0.5f) local = node.value.toFloat()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = d.sliderRowHeight)
            .padding(horizontal = d.spaceLg)
            .alpha(if (node.enabled) 1f else 0.4f)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = d.spaceSm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = node.label,
                style = t.body,
                color = c.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = "${local.roundToInt()}${node.unit}",
                style = t.freqSmall,
                color = c.accentPrimary
            )
        }
        Slider(
            value = local,
            onValueChange = {
                editing = true
                local = it
            },
            onValueChangeFinished = {
                editing = false
                onValueChange(node.id, local.roundToInt())
            },
            valueRange = node.min.toFloat()..node.max.toFloat(),
            steps = (node.max - node.min - 1).coerceAtLeast(0),
            enabled = node.enabled,
            colors = SliderDefaults.colors(
                thumbColor = c.accentPrimary,
                activeTrackColor = c.accentPrimary,
                inactiveTrackColor = c.borderDefault
            ),
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ComboRow(
    node: UiNode.Combo,
    onValueChange: (String, Any) -> Unit
) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type
    var open by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = d.formRowHeight)
            .padding(horizontal = d.spaceLg)
            .alpha(if (node.enabled) 1f else 0.4f),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = node.label,
            style = t.body,
            color = c.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Spacer(Modifier.width(d.spaceMd))

        ExposedDropdownMenuBox(
            expanded = open,
            onExpandedChange = { if (node.enabled) open = it },
            modifier = Modifier.width(172.dp)
        ) {
            OutlinedTextField(
                value = node.items.getOrElse(node.selectedIndex) { "—" },
                onValueChange = {},
                readOnly = true,
                singleLine = true,
                textStyle = t.body,
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = open) },
                colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
                shape = RoundedCornerShape(d.radiusSm),
                modifier = Modifier
                    .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                    .fillMaxWidth()
            )
            ExposedDropdownMenu(
                expanded = open,
                onDismissRequest = { open = false }
            ) {
                node.items.forEachIndexed { index, item ->
                    DropdownMenuItem(
                        text = {
                            Text(
                                item,
                                style = t.body,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        onClick = {
                            open = false
                            onValueChange(node.id, index)
                        },
                        contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding
                    )
                }
            }
        }
    }
}

@Composable
private fun CheckboxRow(
    node: UiNode.Checkbox,
    onValueChange: (String, Any) -> Unit
) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = d.formRowHeight)
            .clickable(enabled = node.enabled) { onValueChange(node.id, !node.checked) }
            .padding(horizontal = d.spaceLg)
            .alpha(if (node.enabled) 1f else 0.4f),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = node.label,
            style = t.body,
            color = c.textPrimary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Switch(
            checked = node.checked,
            onCheckedChange = { onValueChange(node.id, it) },
            enabled = node.enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = c.textOnAccent,
                checkedTrackColor = c.accentPrimary,
                uncheckedThumbColor = c.textSecondary,
                uncheckedTrackColor = c.bgOverlay
            )
        )
    }
}

@Composable
private fun TextInputRow(
    node: UiNode.TextInput,
    onValueChange: (String, Any) -> Unit
) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type
    var text by remember(node.id, node.text) { mutableStateOf(node.text) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = d.spaceLg, vertical = d.spaceSm)
            .alpha(if (node.enabled) 1f else 0.4f)
    ) {
        Text(node.label, style = t.label, color = c.textSecondary)
        Spacer(Modifier.height(d.spaceXs))
        OutlinedTextField(
            value = text,
            onValueChange = {
                text = it
                onValueChange(node.id, it)
            },
            singleLine = true,
            placeholder = { if (node.placeholder.isNotEmpty()) Text(node.placeholder, style = t.body) },
            textStyle = t.body,
            shape = RoundedCornerShape(d.radiusSm),
            enabled = node.enabled,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

@Composable
private fun ButtonRow(
    node: UiNode.Button,
    onAction: (String) -> Unit
) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = d.spaceLg, vertical = d.spaceXs)
    ) {
        Button(
            onClick = { onAction(node.id) },
            enabled = node.enabled,
            shape = RoundedCornerShape(d.radiusSm),
            colors = ButtonDefaults.buttonColors(
                containerColor = c.bgOverlay,
                contentColor = c.textPrimary
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(d.buttonHeight)
        ) {
            Text(node.label, style = t.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun TextRow(node: UiNode.Text) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val color = when (node.emphasis) {
        UiNode.Emphasis.Normal -> c.textPrimary
        UiNode.Emphasis.Secondary -> c.textSecondary
        UiNode.Emphasis.Success -> c.success
        UiNode.Emphasis.Warning -> c.warning
        UiNode.Emphasis.Danger -> c.danger
    }
    val style = if (node.emphasis == UiNode.Emphasis.Secondary) t.label else t.body

    Text(
        text = node.text,
        style = style,
        color = color,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = d.spaceLg, vertical = d.spaceXs)
    )
}

@Composable
private fun TableBlock(node: UiNode.Table) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = d.spaceLg, vertical = d.spaceXs)
    ) {
        Row(modifier = Modifier.fillMaxWidth().padding(bottom = d.spaceXs)) {
            node.headers.forEach { h ->
                Text(
                    h,
                    style = t.label,
                    color = c.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        node.rows.forEach { row ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(d.tableRowHeight),
                verticalAlignment = Alignment.CenterVertically
            ) {
                row.forEachIndexed { i, cell ->
                    Text(
                        cell,
                        style = if (i == 0) t.body else t.freqSmall,
                        color = if (i == 0) c.textPrimary else c.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

@Composable
private fun GroupCard(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit
) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = d.spaceLg, vertical = d.spaceXs)
            .background(c.bgSurface, RoundedCornerShape(d.radiusMd))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle)
                .padding(horizontal = d.spaceMd, vertical = d.spaceMd),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = title,
                style = t.sectionHeader,
                color = c.textSecondary,
                modifier = Modifier.weight(1f)
            )
            Icon(
                imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                contentDescription = null,
                tint = c.textTertiary,
                modifier = Modifier.size(d.iconMd)
            )
        }
        content()
        Spacer(Modifier.height(d.spaceXs))
    }
}
