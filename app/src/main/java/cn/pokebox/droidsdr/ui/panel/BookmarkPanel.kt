package cn.pokebox.droidsdr.ui.panel

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.automirrored.filled.Notes
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cn.pokebox.droidsdr.core.Bookmark
import cn.pokebox.droidsdr.core.BookmarkFolder
import cn.pokebox.droidsdr.core.FreqFormat
import cn.pokebox.droidsdr.core.SdrController
import cn.pokebox.droidsdr.core.SdrUiState
import cn.pokebox.droidsdr.ui.theme.NumericFontFamily
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import cn.pokebox.droidsdr.ui.theme.disabledButtonNeedsBorder
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Locale
import cn.pokebox.droidsdr.core.i18n.tr

/** "未分类"在折叠表里的键（它没有 folder id）。 */
private const val UNCATEGORIZED = ""

/**
 * 书签页。
 *
 * 三件事在同一个页面里，按"用户心里那个模型"排：
 *  1. **保存当前频率**（顶部，唯一的创建入口）；
 *  2. **分组列表**：未分类恒第一，然后是用户建的文件夹，组头可折叠；
 *  3. **新建文件夹**（列表最底，往后只会越用越多，所以放在末尾）。
 *
 * 与旧版的差别不只是好看：旧版是一长条平铺 + 一个 × 删除按钮，
 * 既不能备注、也不能分类，删了还不可撤销。这里每一行都能改标题、写备注、换文件夹，
 * 删除/跳转/移动都带 5 秒撤销——这类"一句话就能毁掉的东西"没有撤销是不敢点的。
 *
 * 排序：组内按 id 升序（就是添加顺序），组之间按创建顺序，未分类恒第一。
 * 不按频率/字母排：用户记住的是"我加的顺序"（"刚才那条在哪"），字母序会让它乱跑。
 */
@Composable
fun BookmarkPanel(
    state: SdrUiState,
    controller: SdrController,
    modifier: Modifier = Modifier
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val ctx = LocalContext.current
    val snack = rememberSnackbarState()
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()

    val vfo = state.selectedVfo

    /**
     * 收起的组。存"收起的"而不是"展开的"：默认全部展开（用户刚建的文件夹要能立刻看到内容），
     * 这样初始状态是空集合，也不必为每个新文件夹补一条记录。
     */
    val collapsed = rememberSaveable(
        saver = listSaver<MutableState<List<String>>, String>(
            save = { it.value },
            restore = { mutableStateOf(it) }
        )
    ) { mutableStateOf(listOf<String>()) }

    /** 最近一次被"点击展开"的组 → 新建书签的落点（未分类为首选）。 */
    var activeFolder by rememberSaveable { mutableStateOf(UNCATEGORIZED) }

    /** 刚被"迁入"的行（新建/移动/改名/删文件夹后的落位），200ms accentSubtle 高亮。 */
    var flashIds by remember { mutableStateOf(emptySet<Long>()) }
    /** 撤销插回的行：同一套 200ms 高亮，但用 success @8%——方向不同，颜色也要不同。 */
    var flashBack by remember { mutableStateOf(false) }

    fun flash(ids: Set<Long>, back: Boolean = false) {
        flashIds = ids
        flashBack = back
    }

    var menuFor by remember { mutableStateOf<Long?>(null) }
    var folderMenuFor by remember { mutableStateOf<String?>(null) }
    var noteOf by remember { mutableStateOf<Bookmark?>(null) }
    var renameOf by remember { mutableStateOf<Bookmark?>(null) }
    var moveOf by remember { mutableStateOf<Bookmark?>(null) }
    var showNewFolder by remember { mutableStateOf(false) }
    /** 非 null 时表示"在这个书签的移动弹层里新建"，建完自动移进去。 */
    var newFolderForMove by remember { mutableStateOf<Bookmark?>(null) }
    var renameFolderOf by remember { mutableStateOf<BookmarkFolder?>(null) }
    var deleteFolderOf by remember { mutableStateOf<BookmarkFolder?>(null) }
    var focusReturnId by remember { mutableStateOf<Long?>(null) }

    LaunchedEffect(flashIds, flashBack) {
        if (flashIds.isNotEmpty()) {
            delay(200)
            flashIds = emptySet()
            flashBack = false
        }
    }

    val folders = state.bookmarkFolders
    val knownIds = folders.map { it.id }.toSet()
    // 分组结果按"书签/文件夹真的变了"才重算：电平轮询让整页 5Hz 重组，
    // 每次都对几十条书签做两遍 filter+sortedBy 是白烧的
    val groups = remember(state.bookmarks, state.bookmarkFolders) {
        groupBookmarks(state.bookmarks, state.bookmarkFolders)
    }
    val uncategorized = groups.uncategorized
    val inFolder = groups.byFolder

    fun folderNameOf(id: String?): String =
        if (id == null) tr("未分类") else folders.firstOrNull { it.id == id }?.name ?: tr("未分类")

    fun toggleGroup(key: String, folderId: String?) {
        val isCollapsed = key in collapsed.value
        collapsed.value = if (isCollapsed) collapsed.value - key else collapsed.value + key
        // 只有"展开"才算选中落点：收起一个组不该改变新书签存到哪儿
        if (!isCollapsed) activeFolder = folderId ?: UNCATEGORIZED
    }

    // 两个组共用同一份动作实现（顺便避免每次重组都新建两份闭包）
    val actions = remember(controller, snack) {
        bookmarkActions(
            controller = controller,
            ctx = ctx,
            snack = snack,
            afterMenu = { id ->
                menuFor = null
                focusReturnId = id
            },
            onRestored = { b -> flash(setOf(b.id), back = true) }
        )
    }

    val context = LocalContext.current
    // 导出用 SAF 建文件：不需要存储权限，也不依赖私有目录
    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) { return@rememberLauncherForActivityResult }
        val n = state.bookmarks.size
        runCatching {
            context.contentResolver.openOutputStream(uri)?.use {
                it.write(controller.exportBookmarksJson().toByteArray(Charsets.UTF_8))
            } ?: error(tr("无法写入所选文件"))
        }.onSuccess {
            snack.show(tr("已导出 {n} 条书签", "n" to n))
        }.onFailure {
            snack.show(tr("导出失败：{err}", "err" to (it.message ?: tr("未知错误"))))
        }
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) { return@rememberLauncherForActivityResult }
        val text = runCatching {
            context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        }.getOrNull()
        if (text == null) {
            snack.show(tr("读取失败，请更换文件"))
        } else {
            val (added, skipped) = controller.importBookmarksJson(text)
            snack.show(
                when {
                    added > 0 && skipped > 0 -> tr("已导入 {added} 条，跳过 {skipped} 条", "added" to added, "skipped" to skipped)
                    added > 0 -> tr("已导入 {added} 条", "added" to added)
                    else -> tr("无可导入书签（跳过 {skipped} 条）", "skipped" to skipped)
                }
            )
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize().verticalScroll(scroll)) {
            SaveBookmarkBar(
                enabled = vfo != null,
                onClick = {
                    val target = activeFolder.takeIf { it.isEmpty() || it in knownIds }?.ifEmpty { null }
                    val created = controller.addBookmark(target)
                    if (created == null) {
                        snack.show(tr("没有选中通道，无法保存"))
                    } else {
                        flash(setOf(created.id))
                        // 落点组可能是收起的：保存完要能看见，否则"点了按钮什么也没发生"
                        collapsed.value = collapsed.value - (target ?: UNCATEGORIZED)
                        snack.show(tr("已保存到「{folder}」", "folder" to folderNameOf(target)), actionLabel = tr("加备注")) {
                            noteOf = created
                        }
                    }
                }
            )
            BookmarkIoBar(
                onExport = { exportLauncher.launch("bookmarks.json") },
                onImport = {
                    // 导出的扩展名是 *.json，但有人会改名成 .txt；两个都放开
                    importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                }
            )
            if (vfo == null) {
                // 规范 D.4 规则 3：禁用态不能只靠颜色——必须有一句话说明为什么点不动
                Text(
                    tr("未连接，无法保存"),
                    style = t.caption,
                    color = c.textHint,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)
                )
            }

            if (state.bookmarks.isEmpty() && folders.isEmpty()) {
                Column(Modifier.fillMaxWidth().padding(24.dp)) {
                    Text(tr("暂无书签"), style = t.body, color = c.textSecondary)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        tr("收到目标频率后点「保存当前频率」"),
                        style = t.hint,
                        color = c.textHint
                    )
                }
            }

            // ---- 未分类（固定第一；为空时整组隐藏）----
            if (uncategorized.isNotEmpty()) {
                GroupHeader(
                    title = tr("未分类"),
                    count = "${uncategorized.size}",
                    expanded = UNCATEGORIZED !in collapsed.value,
                    onToggle = { toggleGroup(UNCATEGORIZED, null) },
                    // 这个桶必须永远存在（新建书签的默认落点就是 folderId=null），
                    // 所以不给 ⋮；图标降一档色，与真实文件夹区分开
                    iconTint = c.textTertiary,
                    trailingMenu = false
                )
                GroupContent(expanded = UNCATEGORIZED !in collapsed.value) {
                    BookmarkList(
                        rows = uncategorized,
                        flashIds = flashIds,
                        flashBack = flashBack,
                        menuFor = menuFor,
                        focusReturnId = focusReturnId,
                        onOpenMenu = { menuFor = it },
                        onCloseMenu = { menuFor = null },
                        onFocusHandled = { focusReturnId = null },
                        actions = actions,
                        onNote = { noteOf = it },
                        onRename = { renameOf = it },
                        onMove = { moveOf = it }
                    )
                }
                GroupGap()
            }

            // ---- 用户文件夹（按创建顺序；空组也显示，否则"新建了没反应"）----
            folders.forEach { f ->
                GroupHeader(
                    title = f.name,
                    count = "${inFolder[f.id]?.size ?: 0}",
                    expanded = f.id !in collapsed.value,
                    onToggle = { toggleGroup(f.id, f.id) },
                    trailingMenu = true,
                    trailing = {
                        Box {
                            Box(
                                modifier = Modifier
                                    .size(40.dp)
                                    .clickable { folderMenuFor = f.id },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    Icons.Default.MoreVert,
                                    contentDescription = tr("更多操作，{name}", "name" to f.name),
                                    tint = c.textTertiary,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                            DropdownMenu(
                                expanded = folderMenuFor == f.id,
                                onDismissRequest = { folderMenuFor = null },
                                modifier = Modifier.width(200.dp).background(c.bgOverlay)
                            ) {
                                PanelMenuItem(tr("重命名文件夹"), Icons.Default.Edit) {
                                    folderMenuFor = null
                                    renameFolderOf = f
                                }
                                HorizontalDivider(color = c.borderSubtle)
                                PanelMenuItem(tr("删除文件夹"), Icons.Default.Delete, c.danger) {
                                    folderMenuFor = null
                                    deleteFolderOf = f
                                }
                            }
                        }
                    }
                )
                GroupContent(expanded = f.id !in collapsed.value) {
                    val rows = inFolder[f.id].orEmpty()
                    if (rows.isEmpty()) {
                        Text(
                            tr("该文件夹为空"),
                            style = t.hint,
                            color = c.textHint,
                            modifier = Modifier.padding(start = 34.dp, top = 8.dp, bottom = 12.dp)
                        )
                    } else {
                        BookmarkList(
                            rows = rows,
                            flashIds = flashIds,
                        flashBack = flashBack,
                            menuFor = menuFor,
                            focusReturnId = focusReturnId,
                            onOpenMenu = { menuFor = it },
                            onCloseMenu = { menuFor = null },
                            onFocusHandled = { focusReturnId = null },
                            actions = actions,
                            onNote = { noteOf = it },
                            onRename = { renameOf = it },
                            onMove = { moveOf = it }
                        )
                    }
                }
                GroupGap()
            }

            // ---- 新建文件夹（列表最底部）----
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clickable { showNewFolder = true }
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.CreateNewFolder,
                    contentDescription = null,
                    tint = c.textTertiary,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(8.dp))
                Text(tr("新建文件夹"), style = t.controlLabel, color = c.textSecondary)
            }
            Spacer(Modifier.height(24.dp))
        }

        ActionSnackbarHost(snack, Modifier.align(Alignment.BottomCenter))
    }

    // ---------------------------------------------------------------- 弹层

    noteOf?.let { b ->
        NoteSheet(
            bookmark = b,
            onDismiss = { noteOf = null },
            onSave = { note ->
                controller.updateBookmark(b.id, b.name, note, b.folderId)
                noteOf = null
                flash(setOf(b.id))
            }
        )
    }

    renameOf?.let { b ->
        RenameBookmarkDialog(
            bookmark = b,
            onDismiss = { renameOf = null },
            onConfirm = { name ->
                controller.updateBookmark(b.id, name, b.note, b.folderId)
                renameOf = null
                flash(setOf(b.id))
                focusReturnId = b.id
                snack.show(if (name.isEmpty()) tr("已清空标题") else tr("已重命名为「{name}」", "name" to name))
            }
        )
    }

    moveOf?.let { b ->
        MoveSheet(
            bookmark = b,
            folders = folders,
            counts = folders.associate { it.id to (inFolder[it.id]?.size ?: 0) },
            onDismiss = { moveOf = null },
            onPick = { target ->
                controller.moveBookmark(b.id, target)
                moveOf = null
                flash(setOf(b.id))
                focusReturnId = b.id
                if (target != null) collapsed.value = collapsed.value - target
                snack.show(tr("已移到「{folder}」", "folder" to folderNameOf(target)), actionLabel = tr("撤销")) {
                    controller.moveBookmark(b.id, b.folderId)
                }
            },
            onNewFolder = { newFolderForMove = b }
        )
    }

    if (showNewFolder || newFolderForMove != null) {
        val forMove = newFolderForMove
        NewFolderSheet(
            validate = { controller.folderNameError(it) },
            onDismiss = {
                showNewFolder = false
                newFolderForMove = null
            },
            onCreate = { name ->
                val f = controller.createBookmarkFolder(name)
                if (f == null) {
                    // 校验已挡住，走到这里只可能是并发重名——把错误留在输入框上
                    snack.show(tr("新建失败：已存在同名文件夹"))
                } else {
                    showNewFolder = false
                    newFolderForMove = null
                    collapsed.value = collapsed.value - f.id
                    if (forMove != null) {
                        // 在"移动到文件夹"里新建：就地建完立刻移进去（sheet 不关，勾选跟着变），
                        // 用户接着就能看到"这条已经在新文件夹里了"，不用再点一次
                        controller.moveBookmark(forMove.id, f.id)
                        flash(setOf(forMove.id))
                        moveOf = forMove.copy(folderId = f.id)
                    } else {
                        snack.show(tr("已新建「{name}」", "name" to f.name))
                    }
                }
            }
        )
    }

    renameFolderOf?.let { f ->
        RenameFolderSheet(
            folder = f,
            onDismiss = { renameFolderOf = null },
            onSave = { name ->
                val err = controller.renameBookmarkFolder(f.id, name)
                if (err == null) renameFolderOf = null
                err
            }
        )
    }

    deleteFolderOf?.let { f ->
        val members = inFolder[f.id].orEmpty()
        AlertDialog(
            onDismissRequest = { deleteFolderOf = null },
            title = { Text(tr("删除文件夹")) },
            text = {
                Text(
                    tr("「{name}」内 {n} 个书签移至「未分类」，不删除。", "name" to f.name, "n" to members.size),
                    style = t.body
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteFolderOf = null
                    controller.deleteBookmarkFolder(f.id)
                    // 成员回到未分类：该组自动展开并滚回去，否则"删完什么都没变（只是少了个组）"
                    collapsed.value = collapsed.value - UNCATEGORIZED
                    flash(members.map { it.id }.toSet())
                    scope.launch { scroll.animateScrollTo(0) }
                    snack.show(
                        tr("已删除文件夹，{n} 个书签移至未分类", "n" to members.size),
                        actionLabel = tr("撤销")
                    ) {
                        val re = controller.createBookmarkFolder(f.name)
                        if (re == null) {
                            snack.show(tr("恢复失败：已有同名文件夹"))
                        } else {
                            members.forEach { controller.moveBookmark(it.id, re.id) }
                            collapsed.value = collapsed.value - re.id
                            flash(members.map { it.id }.toSet(), back = true)
                        }
                    }
                }) { Text(tr("删除文件夹"), color = c.danger) }
            },
            dismissButton = {
                TextButton(onClick = { deleteFolderOf = null }) {
                    Text(tr("取消"), color = c.textSecondary)
                }
            }
        )
    }
}

/** 分组结果：未分类 + 各文件夹的成员（都已按 id 升序排好）。 */
private data class BookmarkGroups(
    val uncategorized: List<Bookmark>,
    val byFolder: Map<String, List<Bookmark>>
)

/**
 * 归组。
 *
 * `folderId` 指向已不存在的文件夹时按**未分类**算——绝不能因为一条脏数据让书签消失。
 * 组内按 id 升序（就是添加顺序）：用户记住的是"我加的顺序"，字母序会让条目乱跑。
 */
private fun groupBookmarks(
    bookmarks: List<Bookmark>,
    folders: List<BookmarkFolder>
): BookmarkGroups {
    val known = folders.map { it.id }.toSet()
    return BookmarkGroups(
        uncategorized = bookmarks
            .filter { it.folderId == null || it.folderId !in known }
            .sortedBy { it.id },
        byFolder = folders.associate { f ->
            f.id to bookmarks.filter { it.folderId == f.id }.sortedBy { it.id }
        }
    )
}

/** 行的 200ms 一次性高亮：迁入 vs 撤销插回，方向不同、颜色不同。 */
private enum class Flash { NONE, IN, BACK }

/** 组与组之间 8dp，露出 bgBase。 */
@Composable
private fun GroupGap() {
    Box(
        Modifier
            .fillMaxWidth()
            .height(8.dp)
            .background(SdrTheme.colors.bgBase)
    )
}

/**
 * 一行的动作集合。
 *
 * 抽成函数是因为未分类组与文件夹组要用**完全相同**的一套动作；
 * 复制粘贴两份的后果是改一处漏一处（之前就是这样：文件列表能移能分享，发射列表只能删）。
 */
private fun bookmarkActions(
    controller: SdrController,
    ctx: android.content.Context,
    snack: SnackbarState,
    afterMenu: (Long) -> Unit,
    /** 撤销插回后的高亮回调（面板状态在组合里，这里只能回调出去） */
    onRestored: (Bookmark) -> Unit
): BookmarkActions = BookmarkActions(
    onRecall = { b ->
        if (!controller.recallBookmark(b)) {
            snack.show(tr("未连接设备，无法跳转"))
        } else {
            snack.show(tr("已跳转至 {freq} · {mode}", "freq" to FreqFormat.withUnit(b.frequencyHz), "mode" to b.mode.label), actionLabel = tr("撤销")) {
                if (!controller.undoRecall()) snack.show(tr("已无法撤销"))
            }
        }
    },
    onCopy = { b ->
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("frequency", FreqFormat.withUnit(b.frequencyHz)))
        afterMenu(b.id)
        snack.show(tr("已复制"))
    },
    onDelete = { b ->
        controller.removeBookmark(b.id)
        afterMenu(b.id)
        snack.show(tr("已删除 {name}", "name" to bookmarkLabel(b)), actionLabel = tr("撤销")) {
            controller.restoreBookmark(b)
            // 插回也属于"迁入"：不闪一下的话，用户不知道它回到了哪一行
            onRestored(b)
        }
    }
)

/** 书签行上需要"面板状态"之外的一批动作。 */
private class BookmarkActions(
    val onRecall: (Bookmark) -> Unit,
    val onCopy: (Bookmark) -> Unit,
    val onDelete: (Bookmark) -> Unit
)

/** 一组书签行。 */
@Composable
private fun BookmarkList(
    rows: List<Bookmark>,
    flashIds: Set<Long>,
    flashBack: Boolean,
    menuFor: Long?,
    focusReturnId: Long?,
    onOpenMenu: (Long) -> Unit,
    onCloseMenu: () -> Unit,
    onFocusHandled: () -> Unit,
    actions: BookmarkActions,
    onNote: (Bookmark) -> Unit,
    onRename: (Bookmark) -> Unit,
    onMove: (Bookmark) -> Unit
) {
    Column(Modifier.fillMaxWidth()) {
        rows.forEach { b ->
            BookmarkRow(
                b = b,
                flash = when {
                    b.id !in flashIds -> Flash.NONE
                    flashBack -> Flash.BACK
                    else -> Flash.IN
                },
                menuOpen = menuFor == b.id,
                requestFocus = focusReturnId == b.id,
                onOpenMenu = { onOpenMenu(b.id) },
                onCloseMenu = onCloseMenu,
                onFocusHandled = onFocusHandled,
                onRecall = { actions.onRecall(b) },
                onRename = { onCloseMenu(); onRename(b) },
                onEditNote = { onCloseMenu(); onNote(b) },
                onMove = { onCloseMenu(); onMove(b) },
                onCopy = { onCloseMenu(); actions.onCopy(b) },
                onDelete = { onCloseMenu(); actions.onDelete(b) }
            )
        }
    }
}

/**
 * 一条书签。
 *
 * 两种主行形态：
 *  - **有标题**：标题（body/Medium） + 频率（13/18 Mono，不带单位）；
 *  - **无标题**：频率（body/Medium + 等宽，带 MHz） + 竖线 + 模式。
 *
 * 无标题时频率是主行 —— 书签的第一诉求是"这个频率是什么"，标题只是补充。
 * 有标题时去掉 MHz 后缀：标题已经占了大半行宽，单位是每行都一样的冗余信息。
 *
 * 有备注 → 72dp，无备注 → 56dp。行高跟着内容变，而不是固定 72dp 留一块空白：
 * 备注是少数行的附加信息，让所有行都为它让出高度，翻十行就浪费一屏。
 */
@Composable
private fun BookmarkRow(
    b: Bookmark,
    flash: Flash,
    menuOpen: Boolean,
    requestFocus: Boolean,
    onOpenMenu: () -> Unit,
    onCloseMenu: () -> Unit,
    onFocusHandled: () -> Unit,
    onRecall: () -> Unit,
    onRename: () -> Unit,
    onEditNote: () -> Unit,
    onMove: () -> Unit,
    onCopy: () -> Unit,
    onDelete: () -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val hasNote = b.note.isNotBlank()
    val rowHeight = if (hasNote) 72.dp else 56.dp
    val label = bookmarkLabel(b)
    val requester = remember { FocusRequester() }

    // 操作完把焦点还给 ⋮：键盘/读屏用户不该在对话框关掉后掉回顶部
    LaunchedEffect(requestFocus) {
        if (requestFocus) {
            runCatching { requester.requestFocus() }
            onFocusHandled()
        }
    }

    Column(
        Modifier
            .fillMaxWidth()
            // 两层：底色永远在，高亮是一层薄色盖上去（success 只有 8%，叠色才对）
            .background(c.bgSurface)
            .background(
                when (flash) {
                    Flash.NONE -> Color.Transparent
                    Flash.IN -> c.accentSubtle
                    Flash.BACK -> c.success.copy(alpha = 0.08f)
                }
            )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(rowHeight)
                .clickable(onClick = onRecall),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 16.dp, end = 8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (b.name.isNotEmpty()) {
                        Text(
                            b.name,
                            style = t.bodyMedium,
                            color = c.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            // fill = false：短标题按内容宽，不被拉长；长标题吃掉剩余
                            // 宽度后省略，后面的频率与模式始终贴在同一行右侧
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            FreqFormat.withUnit(b.frequencyHz),
                            style = t.controlValue,
                            color = c.textTertiary,
                            maxLines = 1
                        )
                        Spacer(Modifier.width(6.dp))
                        Box(
                            Modifier
                                .width(1.dp)
                                .height(10.dp)
                                .background(c.borderDefault)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            b.mode.label,
                            style = t.caption.copy(lineHeight = 16.sp, fontWeight = FontWeight.Medium),
                            color = c.textSecondary,
                            maxLines = 1
                        )
                    } else {
                        Text(
                            FreqFormat.withUnit(b.frequencyHz),
                            style = t.bodyMedium,
                            fontFamily = NumericFontFamily,
                            color = c.textPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(Modifier.width(6.dp))
                        Box(
                            Modifier
                                .width(1.dp)
                                .height(10.dp)
                                .background(c.borderDefault)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            b.mode.label,
                            style = t.caption.copy(lineHeight = 16.sp, fontWeight = FontWeight.Medium),
                            color = c.textSecondary,
                            maxLines = 1
                        )
                    }
                }
                if (hasNote) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        // 备注是用户敲的，可能带换行；列表里一行行折会把它撑成长条
                        b.note.replace('\n', ' ').trim(),
                        style = t.caption,
                        // 用户内容，不是系统提示：用 textSecondary 而不是 textHint
                        color = c.textSecondary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Box {
                Box(
                    modifier = Modifier
                        .size(width = 40.dp, height = rowHeight)
                        .focusRequester(requester)
                        .focusable()
                        .clickable(onClick = onOpenMenu),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Default.MoreVert,
                        contentDescription = tr("更多操作，{name}", "name" to label),
                        tint = c.textSecondary,
                        modifier = Modifier.size(16.dp)
                    )
                }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = onCloseMenu,
                    modifier = Modifier.width(200.dp).background(c.bgOverlay)
                ) {
                    PanelMenuItem(tr("重命名"), Icons.Default.Edit, null, onRename)
                    PanelMenuItem(tr("编辑备注"), Icons.AutoMirrored.Filled.Notes, null, onEditNote)
                    PanelMenuItem(tr("移动到文件夹"), Icons.AutoMirrored.Filled.DriveFileMove, null, onMove)
                    PanelMenuItem(tr("复制频率"), Icons.Default.ContentCopy, null, onCopy)
                    HorizontalDivider(color = c.borderSubtle)
                    PanelMenuItem(tr("删除"), Icons.Default.Delete, c.danger, onDelete)
                }
            }
        }
        Box(
            Modifier
                .padding(horizontal = 16.dp)
                .fillMaxWidth()
                .height(1.dp)
                .background(c.borderSubtle)
        )
    }
}

/**
 * 顶部"保存当前频率"。
 *
 * 形态按规范钉死：**accentSubtle 填充 + 无描边 + 44dp + 圆角 10dp**。
 * 不用"1dp accent 描边 + 不填充"——那套语言在抽屉里已经是**过滤 chip 选中态**（A.1），
 * 一个描边按钮会被读成"一个没选中的筛选项"，而不是"按下就创建一个书签"。
 */
@Composable
private fun SaveBookmarkBar(enabled: Boolean, onClick: () -> Unit) {
    val c = SdrTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .height(44.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (enabled) c.accentSubtle else c.bgSurfaceRaised)
            // 亮色皮肤下 bgSurfaceRaised 与页面底几乎同色，禁用时按钮轮廓会整个消失；
            // 那种皮肤必须补 1dp 边框，暗色不补（加了反而脏）。判定见 Color.kt
            .then(
                if (!enabled && c.disabledButtonNeedsBorder()) {
                    Modifier.border(1.dp, c.borderDefault, RoundedCornerShape(10.dp))
                } else {
                    Modifier
                }
            )
            .clickable(enabled = enabled, onClick = onClick),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            Icons.Default.Add,
            contentDescription = null,
            tint = if (enabled) c.accentPrimary else c.textDisabled,
            modifier = Modifier.size(16.dp)
        )
        Spacer(Modifier.width(6.dp))
        Text(
            tr("保存当前频率"),
            fontSize = 13.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.Medium,
            color = if (enabled) c.accentPrimary else c.textDisabled
        )
    }
}

/**
 * 底部弹层骨架。
 *
 * [imeAware] 的用途只有备注编辑：键盘弹起来时 sheet 必须跟着上移，
 * 否则输入框被键盘盖住，用户一边打字一边看不见自己写的东西。
 */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun BottomSheet(
    onDismiss: () -> Unit,
    imeAware: Boolean = false,
    /**
     * 固定在弹层底部的操作区。
     *
     * 有 footer 时正文可滚、footer 不动——否则内容一长（比如备注的输入框 + 计数），
     * 按钮会被顶到屏幕外只剩几个像素，看起来就像"这个弹窗没有确定/取消"。
     */
    footer: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    // 用 Material3 的 ModalBottomSheet，不要自绘 Dialog + fillMaxSize：
    // 自绘时 Dialog 窗口高度会被内容反推，弹层内容一多就整体压缩，
    // 底部按钮只剩 4px（实测 bounds 3164–3168）。系统组件的窗口与底对齐、
    // 高度按内容给到屏高 90%，且自带拖拽关闭与 IME 适配。
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = SdrTheme.colors.bgSurface
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (imeAware) Modifier.imePadding() else Modifier)
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp)
        ) {
            content()
            if (footer != null) {
                Spacer(Modifier.height(8.dp))
                footer()
            }
        }
    }
}

/** 备注编辑：3–5 行可见、上限 120 字、右下角计数。 */
@Composable
private fun NoteSheet(
    bookmark: Bookmark,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    var text by remember(bookmark.id) { mutableStateOf(bookmark.note) }

    BottomSheet(
        onDismiss = onDismiss,
        imeAware = true,
        // 按钮固定在底部：输入框占到 5 行时，正文会把按钮顶出屏幕
        footer = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (text.isNotEmpty()) {
                    TextButton(onClick = { onSave("") }) {
                        Text(tr("清空"), style = t.label, color = c.textSecondary)
                    }
                }
                Spacer(Modifier.weight(1f))
                // 明确的成对出口：只有"保存"时，用户改完想放弃只能点遮罩或按返回，
                // 而遮罩点击与"内容没变"分不清，容易以为已经保存了
                TextButton(onClick = onDismiss) {
                    Text(tr("取消"), style = t.label, color = c.textSecondary)
                }
                Spacer(Modifier.width(4.dp))
                TextButton(
                    enabled = text.isNotBlank(),
                    onClick = { onSave(text.trim()) }
                ) {
                    Text(
                        tr("确定"),
                        style = t.label,
                        color = if (text.isNotBlank()) c.accentPrimary else c.textDisabled
                    )
                }
            }
        }
    ) {
        Text(tr("编辑备注"), style = t.title, color = c.textPrimary)
        Spacer(Modifier.height(4.dp))
        Text(
            FreqFormat.withUnit(bookmark.frequencyHz) + " · " + bookmark.mode.label,
            style = t.caption,
            color = c.textTertiary
        )
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = text,
            onValueChange = { if (it.length <= NOTE_MAX) text = it },
            modifier = Modifier.fillMaxWidth(),
            minLines = 3,
            maxLines = 5,
            placeholder = { Text(tr("例：小区中继，上行 5 MHz"), style = t.caption) }
        )
        Text(
            "${text.length}/$NOTE_MAX",
            style = t.caption,
            fontFamily = NumericFontFamily,
            color = c.textTertiary,
            modifier = Modifier.align(Alignment.End).padding(top = 4.dp)
        )
    }
}

private const val NOTE_MAX = 120

/** 重命名：单行、上限 20 字，空 = 清空标题（回到"频率当主行"）。 */
@Composable
private fun RenameBookmarkDialog(
    bookmark: Bookmark,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    var text by remember(bookmark.id) { mutableStateOf(bookmark.name) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("重命名")) },
        text = {
            Column {
                Text(
                    tr("留空则清除标题，列表以频率为标题"),
                    style = t.hint,
                    color = c.textHint
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = text,
                    // 单行输入还要显式挡换行：粘贴进来的多行文本会带 \n
                    onValueChange = { text = it.replace("\n", "").replace("\r", "").take(NAME_MAX) },
                    singleLine = true,
                    label = { Text(tr("标题（最多 {n} 字）", "n" to NAME_MAX)) }
                )
                Text(
                    "${text.length}/$NAME_MAX",
                    style = t.caption,
                    fontFamily = NumericFontFamily,
                    color = c.textTertiary,
                    modifier = Modifier.align(Alignment.End).padding(top = 4.dp)
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(text.trim()) }) {
                Text(tr("确定"), color = c.accentPrimary)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(tr("取消"), color = c.textSecondary) }
        }
    )
}

private const val NAME_MAX = 20

/** 移动到文件夹：单选，选中即执行。 */
@Composable
private fun MoveSheet(
    bookmark: Bookmark,
    folders: List<BookmarkFolder>,
    counts: Map<String, Int>,
    onDismiss: () -> Unit,
    onPick: (String?) -> Unit,
    onNewFolder: () -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type

    BottomSheet(onDismiss = onDismiss) {
        Text(tr("移动到文件夹"), style = t.title, color = c.textPrimary)
        Spacer(Modifier.height(4.dp))
        Text(bookmarkLabel(bookmark), style = t.caption, color = c.textTertiary)
        Spacer(Modifier.height(8.dp))
        // 文件夹多了要能滚：手机竖屏这里最多露 6 行，超出的靠滚动而不是把 sheet 顶出屏幕
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 288.dp)
                .verticalScroll(rememberScrollState())
        ) {
            MoveRow(
                title = tr("未分类"),
                count = null,
                selected = bookmark.folderId == null,
                onClick = { onPick(null) }
            )
            folders.forEach { f ->
                MoveRow(
                    title = f.name,
                    count = counts[f.id] ?: 0,
                    selected = bookmark.folderId == f.id,
                    onClick = { onPick(f.id) }
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .clickable(onClick = onNewFolder)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Default.CreateNewFolder,
                contentDescription = null,
                tint = c.accentPrimary,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text(tr("新建文件夹…"), style = t.controlLabel, color = c.accentPrimary)
        }
        TextButton(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) {
            Text(tr("取消"), style = t.label, color = c.textSecondary)
        }
    }
}

@Composable
private fun MoveRow(title: String, count: Int?, selected: Boolean, onClick: () -> Unit) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            Icons.Default.Folder,
            contentDescription = null,
            tint = if (selected) c.accentPrimary else c.textTertiary,
            modifier = Modifier.size(16.dp)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            title,
            style = t.body,
            color = if (selected) c.textPrimary else c.textSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        if (count != null) {
            Text(
                "$count",
                style = t.caption,
                fontFamily = NumericFontFamily,
                color = c.textTertiary
            )
            Spacer(Modifier.width(8.dp))
        }
        if (selected) {
            Icon(
                Icons.Default.Check,
                contentDescription = tr("当前所属"),
                tint = c.accentPrimary,
                modifier = Modifier.size(16.dp)
            )
        }
    }
}

/**
 * 新建文件夹。
 *
 * 校验放在**点击时**而不是"按钮禁用"：重名要给出内联原因（`已有同名文件夹`），
 * 一个灰掉的按钮只会让人反复点，猜不到哪里不对。空名才真的禁用。
 */
@Composable
private fun NewFolderSheet(
    validate: (String) -> String?,
    onDismiss: () -> Unit,
    onCreate: (String) -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    var text by remember { mutableStateOf("") }
    var err by remember { mutableStateOf<String?>(null) }

    BottomSheet(onDismiss = onDismiss, imeAware = true) {
        Text(tr("新建文件夹"), style = t.title, color = c.textPrimary)
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = text,
            onValueChange = {
                text = it.replace("\n", "").replace("\r", "").take(FOLDER_NAME_MAX)
                err = null
            },
            singleLine = true,
            isError = err != null,
            label = { Text(tr("文件夹名")) },
            modifier = Modifier.fillMaxWidth()
        )
        err?.let {
            Spacer(Modifier.height(4.dp))
            Text(it, style = t.caption, color = c.danger)
        }
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onDismiss) {
                Text(tr("取消"), style = t.label, color = c.textSecondary)
            }
            val canCreate = text.isNotBlank()
            TextButton(
                enabled = canCreate,
                onClick = {
                    val e = validate(text)
                    if (e != null) err = e else onCreate(text.trim())
                }
            ) {
                Text(
                    tr("创建"),
                    style = t.label,
                    color = if (canCreate) c.accentPrimary else c.textDisabled
                )
            }
        }
    }
}

private const val FOLDER_NAME_MAX = 16

@Composable
private fun RenameFolderSheet(
    folder: BookmarkFolder,
    onDismiss: () -> Unit,
    /** 返回错误文案，null = 成功。失败时留在 sheet 里显示原因。 */
    onSave: (String) -> String?
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    var text by remember(folder.id) { mutableStateOf(folder.name) }
    var err by remember { mutableStateOf<String?>(null) }

    BottomSheet(onDismiss = onDismiss, imeAware = true) {
        Text(tr("重命名文件夹"), style = t.title, color = c.textPrimary)
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = text,
            onValueChange = {
                text = it.replace("\n", "").replace("\r", "").take(FOLDER_NAME_MAX)
                err = null
            },
            singleLine = true,
            isError = err != null,
            label = { Text(tr("文件夹名")) },
            modifier = Modifier.fillMaxWidth()
        )
        err?.let {
            Spacer(Modifier.height(4.dp))
            Text(it, style = t.caption, color = c.danger)
        }
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onDismiss) {
                Text(tr("取消"), style = t.label, color = c.textSecondary)
            }
            val canSave = text.isNotBlank()
            TextButton(
                enabled = canSave,
                onClick = {
                    val e = onSave(text.trim())
                    if (e != null) err = e
                }
            ) {
                Text(
                    tr("保存"),
                    style = t.label,
                    color = if (canSave) c.accentPrimary else c.textDisabled
                )
            }
        }
    }
}

// ---------------------------------------------------------------- 格式化

/** `439.600`：列表与剪贴板用的形态，不带单位。 */
/** 供读屏与提示用的名字：优先标题，没有标题用带单位的频率。 */
private fun bookmarkLabel(b: Bookmark): String =
    if (b.name.isNotEmpty()) b.name else FreqFormat.withUnit(b.frequencyHz)

/** 导入/导出行。两个动作都不是"常用"，所以放成低强调的文字按钮。 */
@Composable
private fun BookmarkIoBar(onExport: () -> Unit, onImport: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 8.dp, top = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TextButton(onClick = onImport) {
            Icon(Icons.Default.FileDownload, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text(tr("导入"), style = SdrTheme.type.caption)
        }
        TextButton(onClick = onExport) {
            Icon(Icons.Default.FileUpload, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text(tr("导出"), style = SdrTheme.type.caption)
        }
    }
}
