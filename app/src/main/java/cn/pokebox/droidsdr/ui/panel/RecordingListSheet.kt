package cn.pokebox.droidsdr.ui.panel

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cn.pokebox.droidsdr.core.Kind
import cn.pokebox.droidsdr.core.MoveOutcome
import cn.pokebox.droidsdr.core.RecordingFile
import cn.pokebox.droidsdr.core.RecordingFiles
import cn.pokebox.droidsdr.core.RecordStorage
import cn.pokebox.droidsdr.core.RenameOutcome
import cn.pokebox.droidsdr.core.TrashEntry
import cn.pokebox.droidsdr.ui.drawer.Chip
import cn.pokebox.droidsdr.ui.theme.NumericFontFamily
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import cn.pokebox.droidsdr.core.i18n.tr

/** 列表的预选过滤器。IQ 域进来就是 IQ、音频域进来就是音频；`全部` 留给以后的总入口。 */
enum class KindFilter { ALL, IQ, AUDIO }

/**
 * 统一的录制文件列表。
 *
 * **一个组件同时服务 IQ 与音频**：两边的文件本来就在同一个目录里、走同一套 SAF 权限、
 * 需要同样的分享/移动/删除/重命名。做成两个列表的唯一结果就是"音频能移动、IQ 不能"，
 * 以及两套各自长一半的功能——这正是这次要收掉的。
 *
 * 与旧列表相比的关键改动：
 *  - 行是 60dp 的完整行，操作收进右侧 ⋮ 菜单（旧版一行三个文字按钮，把文件名挤没了）；
 *  - 按来源分组（应用目录 / 用户选的文件夹），组头可折叠并给出数量与占用；
 *  - 移动/改名前查重（SAF 同名会静默改名，文件会从列表消失）；
 *  - 删除可撤销（私有文件先改名进 `.trash/`，5 秒后真删）。
 *
 * @param initialFilter 打开时的过滤器
 * @param treeUri 当前保存目录（换目录按钮与"外部目录"分组都要它）
 * @param onChanged 有文件被移动/删除/改名时通知外面刷新（录制页的计数与占用要跟着变）
 * @param selectMode true = 作为"选一个 IQ 录音去发射"的选择器，行首加单选、隐藏危险操作
 * @param selectedName 选择器里当前选中的文件名
 */
@Composable
fun RecordingListSheet(
    initialFilter: KindFilter,
    treeUri: Uri?,
    onDismiss: () -> Unit,
    onChanged: () -> Unit,
    selectMode: Boolean = false,
    selectedName: String? = null,
    onSelect: (RecordingFile) -> Unit = {},
    onPickLocation: (Uri) -> Unit = {}
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var filter by rememberSaveable { mutableStateOf(initialFilter) }
    var rows by remember { mutableStateOf<List<Row>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var reload by remember { mutableIntStateOf(0) }
    /** 正在搬运/改名的文件（location）；期间禁用该行，避免连点重复搬运。 */
    var busy by remember { mutableStateOf<String?>(null) }
    /** 刚搬运成功的行，200ms 高亮一次，让人看清"它去哪儿了"。 */
    var highlight by remember { mutableStateOf<String?>(null) }
    /** 高亮的语义：false = 迁出/迁入（accent），true = 撤销插回（success @8%）。 */
    var highlightBack by remember { mutableStateOf(false) }
    // 提示统一走共用 host（和书签页同一套实现）：撤销动作要带闭包，散在各处的 delay 会打架
    val snack = rememberSnackbarState()
    var menuFor by remember { mutableStateOf<String?>(null) }
    var pendingMove by remember { mutableStateOf<RecordingFile?>(null) }
    var duplicate by remember { mutableStateOf<Pair<RecordingFile, Uri>?>(null) }
    var pendingRename by remember { mutableStateOf<RecordingFile?>(null) }
    var detailOf by remember { mutableStateOf<Row?>(null) }
    var pendingDelete by remember { mutableStateOf<RecordingFile?>(null) }
    /** 刚"删除"的文件：进了回收站，撤销窗口内可以还原。 */
    var trash by remember { mutableStateOf<TrashEntry?>(null) }
    var canRead by remember { mutableStateOf(RecordingFiles.hasAudioReadPermission(ctx)) }
    val collapsed = remember { mutableStateMapOf<String, Boolean>() }
    val listState = rememberLazyListState()

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        canRead = granted
        if (granted) reload++
    }

    // 换保存位置：和录制页共用同一条路（RecordStorage.treeIntent 的契约不变）
    val locationPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { dest ->
        if (dest == null) return@rememberLauncherForActivityResult
        RecordStorage.takePermission(ctx, dest)
        onPickLocation(dest)
        reload++
    }

    LaunchedEffect(reload, treeUri) {
        loading = true
        rows = withContext(Dispatchers.IO) {
            RecordingFiles.list(ctx, treeUri).map { f ->
                Row(
                    file = f,
                    freqHz = RecordingFiles.sidecarFreq(ctx, f),
                    durationMs = RecordingFiles.wavDurationMs(ctx, f)
                )
            }
        }
        loading = false
    }

    // 撤销窗口：5 秒内没点撤销就真删（点了撤销会把 trash 置空，这里随之取消）
    LaunchedEffect(trash) {
        val entry = trash ?: return@LaunchedEffect
        delay(5_000)
        withContext(Dispatchers.IO) { RecordingFiles.purge(ctx, entry) }
        trash = null
    }
    LaunchedEffect(highlight, highlightBack) {
        if (highlight == null) return@LaunchedEffect
        delay(200)
        highlight = null
        highlightBack = false
    }

    /**
     * 执行移动。不关 sheet、不重置滚动：搬完这一行应该"原地换了个位置"，
     * 而不是把用户弹回列表顶部再自己找一遍。
     */
    fun moveTo(f: RecordingFile, dest: Uri, asName: String?) {
        if (RecordingFiles.isInTree(ctx, f, dest)) {
            snack.show(tr("文件已在该目录内"))
            return
        }
        scope.launch {
            busy = f.location
            val outcome = withContext(Dispatchers.IO) {
                RecordingFiles.moveTo(ctx, f, dest, asName)
            }
            busy = null
            when (outcome) {
                is MoveOutcome.Moved -> {
                    val label = RecordStorage.label(ctx, dest)
                    snack.show(
                        if (outcome.sidecarLost) {
                            tr("已移动至 {label}（频率信息未迁移，发射前需重录）", "label" to label)
                        } else {
                            tr("已移动到 {label}", "label" to label)
                        }
                    )
                    // 高亮按名字找：搬过去之后 location 变了，用旧 URI 再也对不上这一行
                    highlight = asName ?: f.name
                    reload++
                    onChanged()
                }
                MoveOutcome.Duplicate -> {
                    duplicate = f to dest
                }
                MoveOutcome.Failed -> snack.show(tr("移动失败，原文件未改动"))
            }
        }
    }

    val mover = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { dest ->
        val f = pendingMove
        pendingMove = null
        if (dest == null || f == null) return@rememberLauncherForActivityResult
        scope.launch {
            RecordStorage.takePermission(ctx, dest)
            val dup = withContext(Dispatchers.IO) {
                RecordingFiles.existsIn(ctx, dest, f.name)
            }
            if (dup) duplicate = f to dest else moveTo(f, dest, null)
        }
    }

    val visible = rows.filter {
        when (filter) {
            KindFilter.ALL -> true
            KindFilter.IQ -> it.file.kind == Kind.IQ
            KindFilter.AUDIO -> it.file.kind == Kind.AUDIO
        }
    }
    // groupBy 保留首次出现的顺序；rows 已按修改时间倒序，所以组的顺序也是"最近录过的在前"
    val groups = visible.groupBy { it.file.origin }.map { (name, list) -> Group(name, list) }
    val totalBytes = visible.sumOf { it.file.sizeBytes }
    // 两类各有多少：过滤 chip 上要显示，空态里也要用（告诉用户"另一类还有 N 个"）
    val iqCount = rows.count { it.file.kind == Kind.IQ }
    val audioCount = rows.count { it.file.kind == Kind.AUDIO }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Surface(
                modifier = Modifier
                    // 平板是 1143dp 宽：不设上限的话文件名贴左、⋮ 贴右，
                    // 中间空出 2000 多像素，眼睛要横跨整个屏幕才能对上"哪一行的菜单"。
                    // 640dp 与备注弹层（Material3 ModalBottomSheet 的宽屏上限）一致。
                    .widthIn(max = 640.dp)
                    .fillMaxWidth()
                    .fillMaxHeight(0.92f),
                shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
                color = c.bgBase
            ) {
                Column(Modifier.fillMaxSize()) {
                    // ---- 标题 ----
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .padding(start = 16.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if (selectMode) tr("选择 IQ 录音") else tr("录制文件"),
                            style = t.title,
                            color = c.textPrimary
                        )
                        Spacer(Modifier.weight(1f))
                        IconButton(onClick = onDismiss, modifier = Modifier.size(44.dp)) {
                            Icon(
                                Icons.Default.Close,
                                contentDescription = tr("关闭"),
                                tint = c.textSecondary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }

                    // ---- 过滤器 ----
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        // chip 上带数量：过滤默认按入口预选（音频域进来是「音频」），
                        // 不显示数量的话，IQ 文件被过滤掉时用户只会看到"没有文件"，
                        // 以为录音丢了。带上数字，切过去有没有东西一眼就知道。
                        Chip(tr("全部 {n}", "n" to (iqCount + audioCount)), filter == KindFilter.ALL) {
                            filter = KindFilter.ALL
                        }
                        Chip("IQ $iqCount", filter == KindFilter.IQ) { filter = KindFilter.IQ }
                        Chip(tr("音频 {n}", "n" to audioCount), filter == KindFilter.AUDIO) {
                            filter = KindFilter.AUDIO
                        }
                    }

                    // ---- 摘要条（36dp，贴着列表顶部） ----
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(36.dp)
                            .background(c.bgSurface)
                            .padding(start = 16.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            if (loading) tr("读取中…")
                            else tr("共 {n} 个文件 · {size}", "n" to visible.size, "size" to RecordingFiles.formatSize(totalBytes)),
                            style = t.caption,
                            color = c.textTertiary
                        )
                        Spacer(Modifier.weight(1f))
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clickable { runCatching { locationPicker.launch(null) } },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Default.FolderOpen,
                                contentDescription = tr("更换保存位置"),
                                tint = c.textSecondary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }

                    // ---- 权限横幅 ----
                    if (!canRead) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 6.dp)
                                .height(44.dp)
                                .background(c.dangerBg, RoundedCornerShape(8.dp))
                                .padding(start = 12.dp, end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                tr("分享需音频文件读取权限"),
                                style = BannerText,
                                color = c.textPrimary,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(onClick = {
                                runCatching { permLauncher.launch(RecordingFiles.audioReadPermission()) }
                            }) { Text(tr("授权"), style = t.label, color = c.accentPrimary) }
                        }
                    }

                    // ---- 列表 ----
                    when {
                        loading -> Box(
                            Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            contentAlignment = Alignment.Center
                        ) { Text(tr("读取中…"), style = t.body, color = c.textTertiary) }

                        visible.isEmpty() -> EmptyState(
                            modifier = Modifier.weight(1f),
                            hasAny = rows.isNotEmpty(),
                            otherKindCount = if (filter == KindFilter.AUDIO) iqCount else audioCount,
                            otherKindLabel = if (filter == KindFilter.AUDIO) "IQ" else tr("音频"),
                            onPickLocation = { runCatching { locationPicker.launch(null) } }
                        )

                        else -> LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f)
                        ) {
                            groups.forEach { g ->
                                item(key = "h:${g.name}") {
                                    GroupHeader(
                                        title = g.name,
                                        count = tr("{n} 个 · {size}", "n" to g.rows.size, "size" to RecordingFiles.formatSize(g.bytes)),
                                        expanded = collapsed[g.name] != true,
                                        onToggle = { collapsed[g.name] = collapsed[g.name] != true },
                                        // 目录不能删（只能"更改保存位置"），所以这里没有 ⋮
                                        trailingMenu = false
                                    )
                                }
                                if (collapsed[g.name] != true) {
                                    items(g.rows, key = { it.file.location }) { row ->
                                        FileRow(
                                            // 节奏与组头箭头一致（180ms），轨迹按 LazyList 的原生方式：
                                            //   fadeIn 180 / placement spring(无超调) / fadeOut 120
                                            // fadeOut 显式写 120 而不用默认值：默认偏短，一整组同时消失时是"啪"一下
                                            modifier = Modifier.animateItem(
                                                fadeInSpec = tween(180, easing = FastOutSlowInEasing),
                                                placementSpec = spring(
                                                    stiffness = Spring.StiffnessMediumLow,
                                                    // 必须显式 1.0：默认有超调，行会短暂越过目标位置，
                                                    // 露出下方分隔线，看起来像"闪线"
                                                    dampingRatio = 1.0f
                                                ),
                                                fadeOutSpec = tween(120, easing = FastOutSlowInEasing)
                                            ),
                                            row = row,
                                            dimmed = busy != null && busy != row.file.location,
                                            highlighted = highlight == row.file.name,
                                            highlightBack = highlightBack,
                                            selected = selectMode && row.file.name == selectedName,
                                            selectMode = selectMode,
                                            menuOpen = menuFor == row.file.location,
                                            onOpenMenu = { menuFor = row.file.location },
                                            onCloseMenu = { menuFor = null },
                                            onSelect = {
                                                onSelect(row.file)
                                                onDismiss()
                                            },
                                            onShare = { shareFile(ctx, row.file.location) },
                                            onMove = {
                                                menuFor = null
                                                pendingMove = row.file
                                                runCatching { mover.launch(null) }
                                                    .onFailure { snack.show(tr("无法打开目录选择器：{err}", "err" to it.message)) }
                                            },
                                            onRename = {
                                                menuFor = null
                                                pendingRename = row.file
                                            },
                                            onDetail = {
                                                menuFor = null
                                                detailOf = row
                                            },
                                            onDelete = {
                                                menuFor = null
                                                if (row.file.external) {
                                                    // content:// 改不了名，做不了撤销，只能二次确认
                                                    pendingDelete = row.file
                                                } else {
                                                    scope.launch {
                                                        busy = row.file.location
                                                        val entry = withContext(Dispatchers.IO) {
                                                            RecordingFiles.trash(ctx, row.file)
                                                        }
                                                        busy = null
                                                        if (entry == null) {
                                                            snack.show(tr("删除失败，文件未改动"))
                                                        } else {
                                                            trash = entry
                                                            reload++
                                                            onChanged()
                                                            // 撤销就走回收站那条路：把名字改回去，不重录不重拷
                                                            snack.show(
                                                                tr("已删除 {name}", "name" to row.file.name),
                                                                actionLabel = tr("撤销")
                                                            ) {
                                                                trash = null
                                                                scope.launch {
                                                                    val ok = withContext(Dispatchers.IO) {
                                                                        RecordingFiles.restore(ctx, entry)
                                                                    }
                                                                    if (ok) {
                                                                        snack.show(tr("已恢复"))
                                                                        highlight = row.file.name
                                                                        highlightBack = true
                                                                        reload++
                                                                        onChanged()
                                                                    } else {
                                                                        snack.show(tr("恢复失败，原位置已有同名文件"))
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        )
                                    }
                                }
                                item(key = "gap:${g.name}") { Spacer(Modifier.height(8.dp)) }
                            }
                        }
                    }

                    // ---- 底部提示 / 撤销（与书签页同一个 host 实现；放在 Dialog 里才不会被自己盖住）----
                    ActionSnackbarHost(snack)
                }
            }
        }
    }

    // ---- 同名冲突：给"重命名后移动"而不是覆盖或静默失败 ----
    duplicate?.let { (f, dest) ->
        AlertDialog(
            onDismissRequest = { duplicate = null },
            title = { Text(tr("目标已有同名文件")) },
            text = {
                Text(
                    tr("{label} 里已经有一个 {name}。\n", "label" to RecordStorage.label(ctx, dest), "name" to f.name) +
                        tr("是否以新文件名移动？"),
                    style = SdrTheme.type.body
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    duplicate = null
                    scope.launch {
                        busy = f.location
                        val newName = withContext(Dispatchers.IO) {
                            RecordingFiles.uniqueNameIn(ctx, dest, f.name)
                        }
                        busy = null
                        moveTo(f, dest, newName)
                    }
                }) { Text(tr("重命名后移动"), color = c.accentPrimary) }
            },
            dismissButton = {
                TextButton(onClick = { duplicate = null }) { Text(tr("取消"), color = c.textSecondary) }
            }
        )
    }

    // ---- 改名 ----
    pendingRename?.let { f ->
        var text by remember(f.location) { mutableStateOf(f.name.substringBeforeLast('.')) }
        var err by remember(f.location) { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { pendingRename = null },
            title = { Text(tr("重命名")) },
            text = {
                Column {
                    Text(
                        tr("同名参数文件同步改名，不影响发射"),
                        style = SdrTheme.type.hint,
                        color = c.textHint
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it; err = null },
                        singleLine = true,
                        isError = err != null,
                        label = { Text(tr("文件名（扩展名自动保留）")) }
                    )
                    err?.let {
                        Spacer(Modifier.height(4.dp))
                        Text(it, style = SdrTheme.type.caption, color = c.danger)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        busy = f.location
                        val r = withContext(Dispatchers.IO) { RecordingFiles.rename(ctx, f, text) }
                        busy = null
                        when (r) {
                            is RenameOutcome.Error -> err = r.message
                            is RenameOutcome.Ok -> {
                                pendingRename = null
                                snack.show(tr("已重命名为 {name}", "name" to r.name))
                                reload++
                                onChanged()
                            }
                            is RenameOutcome.SidecarLost -> {
                                pendingRename = null
                                snack.show(tr("已改名，但参数文件没跟上"))
                                reload++
                                onChanged()
                            }
                        }
                    }
                }) { Text(tr("确定"), color = c.accentPrimary) }
            },
            dismissButton = {
                TextButton(onClick = { pendingRename = null }) {
                    Text(tr("取消"), color = c.textSecondary)
                }
            }
        )
    }

    // ---- 详情 ----
    detailOf?.let { row ->
        AlertDialog(
            onDismissRequest = { detailOf = null },
            title = { Text(row.file.name, style = SdrTheme.type.bodyMedium, maxLines = 2) },
            text = {
                Column {
                    DetailLine(tr("路径"), row.file.location)
                    DetailLine(tr("类型"), if (row.file.kind == Kind.IQ) tr("IQ 基带") else tr("通道音频"))
                    DetailLine("MIME", row.file.mime)
                    DetailLine(tr("大小"), RecordingFiles.formatSize(row.file.sizeBytes))
                    DetailLine(
                        tr("修改时间"),
                        RecordingFiles.formatTime(row.file.modified).ifEmpty { tr("未知") }
                    )
                    DetailLine(
                        tr("录制频率"),
                        row.freqHz?.let { String.format(java.util.Locale.US, "%.3f MHz", it / 1e6) }
                            ?: tr("无")
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { detailOf = null }) {
                    Text(tr("关闭"), color = c.accentPrimary)
                }
            }
        )
    }

    // ---- 外部文件删除：不可撤销，二次确认 ----
    pendingDelete?.let { f ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text(tr("删除文件")) },
            text = {
                Text(
                    tr("确定删除 {name}？（{size}）\n", "name" to f.name, "size" to RecordingFiles.formatSize(f.sizeBytes)) +
                        tr("该文件位于其它目录，删除后不可恢复。"),
                    style = SdrTheme.type.body
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    scope.launch {
                        busy = f.location
                        val ok = withContext(Dispatchers.IO) { RecordingFiles.delete(ctx, f) }
                        busy = null
                        snack.show(if (ok) tr("已删除 {name}", "name" to f.name) else tr("删除失败：{name}", "name" to f.name))
                        if (ok) {
                            reload++
                            onChanged()
                        }
                    }
                }) { Text(tr("删除"), color = c.danger) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text(tr("取消"), color = c.textSecondary)
                }
            }
        )
    }
}

/** 一条列表数据：文件本体 + 从 sidecar / WAV 头读出来的两个展示字段。 */
private data class Row(
    val file: RecordingFile,
    /** sidecar 里的录制频率；null = 没有参数文件（改名或外部复制丢失） */
    val freqHz: Long?,
    /** WAV 时长；OGG 或读不出来时为 null */
    val durationMs: Long?
)

private data class Group(val name: String, val rows: List<Row>) {
    val bytes: Long get() = rows.sumOf { it.file.sizeBytes }
}

/** 行 60dp，full-bleed：左侧 3dp 类型色条 + 两行文字 + 右侧 ⋮。 */
@Composable
private fun FileRow(
    modifier: Modifier = Modifier,
    row: Row,
    dimmed: Boolean,
    highlighted: Boolean,
    highlightBack: Boolean,
    selected: Boolean,
    selectMode: Boolean,
    menuOpen: Boolean,
    onOpenMenu: () -> Unit,
    onCloseMenu: () -> Unit,
    onSelect: () -> Unit,
    onShare: () -> Unit,
    onMove: () -> Unit,
    onRename: () -> Unit,
    onDetail: () -> Unit,
    onDelete: () -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val isIq = row.file.kind == Kind.IQ
    val barColor = if (isIq) c.accentPrimary else c.borderDefault
    // 底色永远在，高亮是叠上去的一层薄色（success 只有 8%，必须叠色才准）
    val tint = when {
        highlighted && highlightBack -> c.success.copy(alpha = 0.08f)
        highlighted || selected -> c.accentSubtle
        else -> Color.Transparent
    }

    Column(modifier.fillMaxWidth().background(c.bgSurface).background(tint)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp)
                .clickable(enabled = selectMode, onClick = onSelect),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 类型色条：IQ 用强调色，音频用中性边框色——不看文字也知道这两条不是一类东西
            Box(
                Modifier
                    .width(3.dp)
                    .fillMaxHeight()
                    .background(barColor)
            )
            if (selectMode) {
                RadioButton(
                    selected = selected,
                    onClick = onSelect,
                    modifier = Modifier.padding(start = 4.dp),
                    colors = RadioButtonDefaults.colors(selectedColor = c.accentPrimary)
                )
            } else {
                Spacer(Modifier.width(13.dp))
            }
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 4.dp)
            ) {
                Text(
                    row.file.name,
                    style = t.body,
                    color = if (dimmed) c.textSecondary else c.textPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(2.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TypeTag(if (isIq) "IQ" else tr("音频"), isIq)
                    Text(
                        metaText(row),
                        style = t.caption,
                        fontFamily = NumericFontFamily,
                        color = c.textTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (selectMode) {
                Spacer(Modifier.width(8.dp))
            } else {
                Box {
                    Box(
                        modifier = Modifier
                            .size(width = 40.dp, height = 60.dp)
                            .clickable(enabled = !dimmed, onClick = onOpenMenu),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            Icons.Default.MoreVert,
                            contentDescription = tr("更多操作"),
                            tint = c.textSecondary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                    DropdownMenu(
                        expanded = menuOpen,
                        onDismissRequest = onCloseMenu,
                        modifier = Modifier
                            .width(200.dp)
                            .background(c.bgOverlay)
                    ) {
                        PanelMenuItem(tr("分享"), Icons.Default.Share, null, onShare)
                        if (!selectMode) {
                            PanelMenuItem(tr("移动到…"), Icons.AutoMirrored.Filled.DriveFileMove, null, onMove)
                            PanelMenuItem(tr("重命名"), Icons.Default.Edit, null, onRename)
                        }
                        PanelMenuItem(tr("详情"), Icons.Default.Info, null, onDetail)
                        if (!selectMode) {
                            HorizontalDivider(color = c.borderSubtle)
                            PanelMenuItem(tr("删除"), Icons.Default.Delete, c.danger, onDelete)
                        }
                    }
                }
            }
        }
        // 底边线左右 inset 16dp：整行 full-bleed，但分隔线不该贴到屏幕边缘
        Box(
            Modifier
                .padding(horizontal = 16.dp)
                .fillMaxWidth()
                .height(1.dp)
                .background(c.borderSubtle)
        )
    }
}

@Composable
private fun TypeTag(label: String, iq: Boolean) {
    val c = SdrTheme.colors
    Box(
        modifier = Modifier
            .height(16.dp)
            .background(
                if (iq) c.accentSubtle else c.bgSurfaceRaised,
                RoundedCornerShape(4.dp)
            )
            .padding(horizontal = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            fontSize = 10.sp,
            color = if (iq) c.accentPrimary else c.textSecondary,
            maxLines = 1
        )
    }
}

/** 第二行：频率（有 sidecar 才显示）+ 时长 + 大小。 */
private fun metaText(row: Row): String {
    val sb = StringBuilder(" · ")
    row.freqHz?.let {
        sb.append(String.format(java.util.Locale.US, "%.3f MHz", it / 1e6)).append(" · ")
    }
    val dur = row.durationMs?.let { RecordingFiles.formatDuration(it) }
    if (!dur.isNullOrEmpty()) sb.append(dur).append(" · ")
    sb.append(RecordingFiles.formatSize(row.file.sizeBytes))
    return sb.toString()
}

@Composable
private fun DetailLine(label: String, value: String) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Column(Modifier.padding(vertical = 3.dp)) {
        Text(label, style = t.caption, color = c.textTertiary)
        Text(value, style = t.body, color = c.textPrimary)
    }
}

/** 空态：说清"为什么空"和"下一步做什么"，不是只写"暂无数据"。 */
@Composable
private fun EmptyState(
    modifier: Modifier = Modifier,
    hasAny: Boolean,
    /** 当前过滤器为空时，另一类还有多少个（>0 时直接把数字说出来）。 */
    otherKindCount: Int = 0,
    otherKindLabel: String = "",
    onPickLocation: () -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(24.dp)
        ) {
            Icon(
                Icons.Default.Folder,
                contentDescription = null,
                tint = c.textTertiary,
                modifier = Modifier.size(24.dp)
            )
            Spacer(Modifier.height(8.dp))
            Text(
                if (hasAny) tr("该筛选条件下无文件") else tr("暂无录制文件"),
                style = t.body,
                color = c.textSecondary
            )
            Spacer(Modifier.height(4.dp))
            Text(
                // 能列出另一类有多少个，就别只说"尝试其它筛选条件"——
                // 用户刚被过滤掉的文件吓过一次，这里要把数字直接给出来
                if (hasAny) {
                    if (otherKindCount > 0 && otherKindLabel.isNotEmpty()) {
                        tr("「{label}」中另有 {n} 个", "label" to otherKindLabel, "n" to otherKindCount)
                    } else {
                        tr("尝试其它筛选条件")
                    }
                } else {
                    tr("在「录制」中开始 IQ 或音频录制")
                },
                style = t.hint,
                color = c.textHint
            )
            Spacer(Modifier.height(8.dp))
            TextButton(onClick = onPickLocation) {
                Text(tr("选择保存位置"), style = t.label, color = c.accentPrimary)
            }
        }
    }
}

/** 权限横幅的文字样式：11sp / 16dp 行高（caption 与 hint 之间的那种密度）。 */
private val BannerText = androidx.compose.ui.text.TextStyle(
    fontSize = 11.sp,
    lineHeight = 16.sp,
    fontWeight = FontWeight.Normal
)
