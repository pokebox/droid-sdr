package cn.pokebox.droidsdr.ui.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import cn.pokebox.droidsdr.core.ChannelGroup
import cn.pokebox.droidsdr.core.SdrController
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import cn.pokebox.droidsdr.core.i18n.tr

/**
 * 通道分组面板。
 *
 * 解决的问题：不同频段要开不同的通道组合（FM 收音机一组、对讲机一组），
 * 逐条改频率、来回横跳太慢。这里把"整套通道"存成命名分组，点一下就整组换掉。
 */
@Composable
fun ChannelGroupDialog(
    state: SdrController.ChannelGroupsState,
    /** 当前通道概况（"5 通道 · 88.1–107.9 MHz"），告诉用户"保存当前"会存下什么。 */
    currentSummary: String,
    /** 没连设备 / ADS-B 模式下不能存也不能切。 */
    enabled: Boolean,
    /** 当前画面内通道的概况；null = 画面内一条都没有，不能建临时组。 */
    visibleSummary: String?,
    onSave: (name: String) -> Unit,
    onUpdate: (id: String) -> Unit,
    onApply: (id: String) -> Unit,
    onDelete: (id: String) -> Unit,
    /** 只保留画面内的通道，画面外的先移出。 */
    onCreateTemp: () -> Unit,
    /** 放弃临时组，按建组前的快照还原。 */
    onDiscardTemp: () -> Unit,
    /** 临时组另存为新分组。 */
    onSaveTempAs: (name: String) -> Unit,
    /** 临时组覆盖到已有分组。 */
    onSaveTempTo: (id: String) -> Unit,
    onDismiss: () -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    var name by remember { mutableStateOf("") }
    val temp = state.temp

    Dialog(onDismissRequest = onDismiss) {
        Surface(
            color = c.bgSurface,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.widthIn(max = 460.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(tr("通道分组"), style = t.title, color = c.textPrimary)
                Spacer(Modifier.height(4.dp))
                Text(
                    text = if (temp != null) {
                        tr("当前：临时分组 · {summary}（未保存）", "summary" to temp.group.summary())
                    } else {
                        tr("当前：{summary}", "summary" to currentSummary)
                    },
                    style = t.caption,
                    color = if (temp != null) c.accentPrimary else c.textHint
                )

                if (temp != null) {
                    Spacer(Modifier.height(8.dp))
                    TempGroupCard(
                        temp = temp,
                        groups = state.groups,
                        enabled = enabled,
                        onDiscard = onDiscardTemp,
                        onSaveTo = onSaveTempTo
                    )
                }

                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { if (it.length <= 16) name = it },
                        singleLine = true,
                        label = { Text(tr("分组名"), style = t.caption) },
                        placeholder = {
                            Text(if (temp != null) tr("给这组临时通道起个名") else tr("如 FM组 / 对讲机组"), style = t.caption)
                        },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        textStyle = t.body,
                        enabled = enabled,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    TextButton(
                        enabled = enabled && name.isNotBlank(),
                        onClick = {
                            if (temp != null) onSaveTempAs(name.trim()) else onSave(name.trim())
                            name = ""
                        }
                    ) { Text(if (temp != null) tr("另存为") else tr("保存当前"), fontSize = 13.sp) }
                }

                // 没有临时组时，这里给出"从画面里快速拼一组"的入口
                if (temp == null) {
                    Spacer(Modifier.height(2.dp))
                    TextButton(
                        enabled = enabled && visibleSummary != null,
                        onClick = onCreateTemp
                    ) {
                        Text(
                            if (visibleSummary == null) tr("画面内没有通道")
                            else tr("从可视范围建临时组 · {summary}", "summary" to visibleSummary),
                            fontSize = 13.sp
                        )
                    }
                    Text(
                        tr("只保留频谱当前显示范围内的通道，画面外的通道先移出；建完可以另存为分组或覆盖已有分组。"),
                        style = t.caption,
                        color = c.textHint,
                        fontSize = 10.sp
                    )
                }

                HorizontalDivider(
                    color = c.borderSubtle,
                    modifier = Modifier.padding(vertical = 10.dp)
                )

                if (state.groups.isEmpty()) {
                    Text(
                        tr("还没有分组。调好一组通道（频段、解调、静噪都设好）后，\n") +
                            tr("在上面起个名字点「保存当前」。"),
                        style = t.caption,
                        color = c.textHint,
                        modifier = Modifier.padding(vertical = 12.dp)
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        state.groups.forEach { g ->
                            GroupRow(
                                group = g,
                                active = g.id == state.activeId,
                                enabled = enabled,
                                onApply = { onApply(g.id) },
                                onUpdate = { onUpdate(g.id) },
                                onDelete = { onDelete(g.id) }
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) { Text(tr("关闭")) }
                }
            }
        }
    }
}

/**
 * 临时分组状态条。
 *
 * 要点是让用户随时知道"现在这组通道还没存"，以及两条出口：起名另存 / 覆盖已有组。
 * 放弃会按建组前的快照整组还原，所以这里写清楚，避免用户以为通道被删了就回不来。
 */
@Composable
private fun TempGroupCard(
    temp: SdrController.TempGroup,
    groups: List<ChannelGroup>,
    enabled: Boolean,
    onDiscard: () -> Unit,
    onSaveTo: (String) -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.accentPrimary.copy(alpha = 0.10f), RoundedCornerShape(8.dp))
            .padding(start = 10.dp, end = 6.dp, top = 6.dp, bottom = 8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                tr("{n} 条通道 · 画面外的已移出", "n" to temp.group.vfos.size),
                style = t.caption,
                color = c.textSecondary,
                modifier = Modifier.weight(1f)
            )
            TextButton(enabled = enabled, onClick = onDiscard) {
                Text(tr("放弃并还原"), fontSize = 12.sp)
            }
        }
        if (groups.isNotEmpty()) {
            Text(tr("覆盖到已有分组（点一下即覆盖）："), style = t.caption, color = c.textHint, fontSize = 10.sp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                groups.forEach { g ->
                    Box(
                        modifier = Modifier
                            .background(c.bgSurfaceRaised, RoundedCornerShape(6.dp))
                            .clickable(enabled = enabled, onClickLabel = tr("覆盖分组 {name}", "name" to g.name)) { onSaveTo(g.id) }
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                    ) {
                        Text(g.name, style = t.caption, color = c.textSecondary, maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun GroupRow(
    group: ChannelGroup,
    active: Boolean,
    enabled: Boolean,
    onApply: () -> Unit,
    onUpdate: () -> Unit,
    onDelete: () -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .background(
                if (active) c.accentPrimary.copy(alpha = 0.10f) else Color.Transparent,
                RoundedCornerShape(8.dp)
            )
            .clickable(enabled = enabled, onClickLabel = tr("切换到 {name}", "name" to group.name), onClick = onApply)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    group.name,
                    style = t.body,
                    color = if (active) c.accentPrimary else c.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (active) {
                    Spacer(Modifier.width(6.dp))
                    Box(
                        modifier = Modifier
                            .background(c.accentPrimary.copy(alpha = 0.18f), RoundedCornerShape(4.dp))
                            .padding(horizontal = 5.dp, vertical = 1.dp)
                    ) {
                        Text(tr("当前"), style = t.caption, color = c.accentPrimary, fontSize = 9.sp)
                    }
                }
            }
            Text(
                group.summary(),
                style = t.caption,
                color = c.textHint,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        TextButton(enabled = enabled, onClick = onUpdate) { Text(tr("更新"), fontSize = 12.sp) }
        IconButton(
            enabled = enabled,
            onClick = onDelete,
            modifier = Modifier.size(32.dp)
        ) {
            Icon(
                Icons.Default.Delete,
                contentDescription = tr("删除分组 {name}", "name" to group.name),
                tint = if (enabled) c.textSecondary else c.textDisabled,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}
