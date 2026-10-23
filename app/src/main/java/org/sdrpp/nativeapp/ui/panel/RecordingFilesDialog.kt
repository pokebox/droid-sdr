package org.sdrpp.nativeapp.ui.panel

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.sdrpp.nativeapp.core.RecordingFile
import org.sdrpp.nativeapp.core.RecordingFiles
import org.sdrpp.nativeapp.core.RecordStorage
import org.sdrpp.nativeapp.ui.theme.SdrTheme

/**
 * 录制文件列表。
 *
 * 存在的理由：默认保存在 app 私有目录，Android 11+ 的文件管理器进不去，
 * 用户在系统里根本看不到自己录的东西。这里给一个出口——看得到、发得出去、
 * 删得掉、也能挪到公共目录。
 *
 * 列表同时覆盖两个位置：私有目录，以及用户选的自定义目录（SAF）。
 */
@Composable
fun RecordingFilesDialog(
    treeUri: Uri?,
    onDismiss: () -> Unit,
    /** 文件被删除或移走，把原位置告诉外面（用来清掉"最近一次录制"里的失效路径）。 */
    onRemoved: (String) -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var files by remember { mutableStateOf<List<RecordingFile>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    /** 正在处理的文件（location），期间禁用整排按钮，避免连点重复搬运 */
    var busyOn by remember { mutableStateOf<String?>(null) }
    var message by remember { mutableStateOf("") }
    var reload by remember { mutableIntStateOf(0) }
    var pendingDelete by remember { mutableStateOf<RecordingFile?>(null) }
    var pendingMove by remember { mutableStateOf<RecordingFile?>(null) }

    // 音频读权限：没有它就只能看到索引里自己录过的文件（目录查询会被系统过滤成空）
    var canReadDir by remember { mutableStateOf(RecordingFiles.hasAudioReadPermission(ctx)) }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        canReadDir = granted
        if (granted) reload++
    }

    LaunchedEffect(reload) {
        loading = true
        files = withContext(Dispatchers.IO) { RecordingFiles.list(ctx, treeUri) }
        loading = false
    }

    val mover = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { dest ->
        val f = pendingMove
        pendingMove = null
        if (dest == null || f == null) return@rememberLauncherForActivityResult
        scope.launch {
            busyOn = f.location
            val ok = withContext(Dispatchers.IO) {
                // 目标目录也要持久化授权，否则这次移动完就再也读不到那个文件了
                RecordStorage.takePermission(ctx, dest)
                RecordingFiles.moveTo(ctx, f, dest)
            }
            busyOn = null
            if (ok != null) {
                message = "已移动到 ${RecordStorage.label(ctx, dest)}"
                onRemoved(f.location)
                reload++
            } else {
                message = "移动失败，原文件未改动"
            }
        }
    }

    val totalBytes = files.sumOf { it.sizeBytes }
    // 目录授权会因重装、系统清理或用户撤销而失效。此时 provider 只返回空列表，
    // 不提示的话用户会以为文件丢了
    val permOk = remember(treeUri) {
        treeUri == null || RecordStorage.hasPermission(ctx, treeUri)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .padding(vertical = 20.dp),
            shape = RoundedCornerShape(14.dp),
            color = c.bgSurface
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("录制文件", style = t.title, color = c.textPrimary)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (files.isEmpty()) "" else "${files.size} 个 · ${RecordingFiles.formatSize(totalBytes)}",
                        style = t.caption,
                        color = c.textTertiary
                    )
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = "关闭",
                            tint = c.textSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
                Text(
                    if (treeUri == null) {
                        "当前保存在应用私有目录，系统文件管理器访问不到。可以分享、删除，或移动到其它文件夹。"
                    } else {
                        "列出应用私有目录与「${RecordStorage.label(ctx, treeUri)}」里由本应用录制的文件；" +
                            "该文件夹里的其它文件不会显示。"
                    },
                    style = t.caption,
                    color = c.textTertiary
                )
                if (treeUri != null && !canReadDir) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "现在只能看到本应用录过的文件。允许读取音频后，" +
                            "你在文件管理器里添加或删除的文件也能如实反映。",
                        style = t.caption,
                        color = c.textTertiary
                    )
                    TextButton(
                        onClick = {
                            runCatching { permLauncher.launch(RecordingFiles.audioReadPermission()) }
                        },
                        contentPadding = PaddingCompact
                    ) { Text("允许读取音频文件") }
                }
                if (!permOk) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "所选文件夹的访问授权已失效（重装应用或系统清理会导致），" +
                            "里面的文件暂时列不出来。到「保存位置」重新选一次即可恢复。",
                        style = t.caption,
                        color = c.warning
                    )
                }
                Spacer(Modifier.height(8.dp))
                HorizontalDivider(color = c.borderSubtle)
                Spacer(Modifier.height(4.dp))

                when {
                    loading -> Text(
                        "读取中…",
                        style = t.body,
                        color = c.textTertiary,
                        modifier = Modifier.padding(vertical = 18.dp)
                    )

                    files.isEmpty() -> Text(
                        "还没有录制文件。",
                        style = t.body,
                        color = c.textTertiary,
                        modifier = Modifier.padding(vertical = 18.dp)
                    )

                    else -> LazyColumn(Modifier.heightIn(max = 380.dp)) {
                        items(files, key = { it.location }) { f ->
                            FileRow(
                                file = f,
                                busy = busyOn != null,
                                onShare = { shareFile(ctx, f.location) },
                                onMove = {
                                    pendingMove = f
                                    runCatching { mover.launch(null) }
                                        .onFailure { message = "打不开目录选择器：${it.message}" }
                                },
                                onDelete = { pendingDelete = f }
                            )
                            HorizontalDivider(color = c.borderSubtle)
                        }
                    }
                }

                if (message.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(message, style = t.caption, color = c.accentPrimary)
                }
                if (busyOn != null) {
                    Spacer(Modifier.height(6.dp))
                    Text("正在处理，请稍候…", style = t.caption, color = c.textTertiary)
                }
            }
        }
    }

    // 删除要二次确认：这类文件删了没有回收站
    pendingDelete?.let { f ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除文件") },
            text = {
                Text(
                    "确定删除 ${f.name} ？（${RecordingFiles.formatSize(f.sizeBytes)}）\n" +
                        "删除后无法恢复。",
                    style = t.body
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    scope.launch {
                        busyOn = f.location
                        val ok = withContext(Dispatchers.IO) { RecordingFiles.delete(ctx, f) }
                        busyOn = null
                        if (ok) {
                            message = "已删除 ${f.name}"
                            onRemoved(f.location)
                            reload++
                        } else {
                            message = "删除失败：${f.name}"
                        }
                    }
                }) { Text("删除", color = c.danger) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun FileRow(
    file: RecordingFile,
    busy: Boolean,
    onShare: () -> Unit,
    onMove: () -> Unit,
    onDelete: () -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val meta = buildString {
        append(RecordingFiles.formatSize(file.sizeBytes))
        val time = RecordingFiles.formatTime(file.modified)
        if (time.isNotEmpty()) append(" · ").append(time)
        append(" · ").append(file.origin)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.bgSurface)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                file.name,
                style = t.body,
                color = c.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(meta, style = t.caption, color = c.textTertiary, fontSize = 11.sp)
        }
        TextButton(onClick = onShare, enabled = !busy, contentPadding = PaddingCompact) {
            Text("分享", fontSize = 12.sp)
        }
        TextButton(onClick = onMove, enabled = !busy, contentPadding = PaddingCompact) {
            Text("移动", fontSize = 12.sp)
        }
        TextButton(onClick = onDelete, enabled = !busy, contentPadding = PaddingCompact) {
            Text("删除", fontSize = 12.sp, color = if (busy) c.textDisabled else c.danger)
        }
    }
}

/** TextButton 默认内边距太宽，一行三个按钮时会把文件名挤没 */
private val PaddingCompact = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp, vertical = 4.dp)
