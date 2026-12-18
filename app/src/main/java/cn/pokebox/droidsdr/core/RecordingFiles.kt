package cn.pokebox.droidsdr.core

import cn.pokebox.droidsdr.core.i18n.tr

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 录制类型。
 *
 * 只有一个判据：文件名前缀。`iq_` 是解调前的基带，`ch` 是通道音频。
 * 之所以用名字而不是"再记一份元数据"：文件被用户改名、搬走、甚至从索引里掉出去之后，
 * 名字仍然是唯一还在的信息；列表分组、色条、默认过滤器全靠它。
 */
enum class Kind { IQ, AUDIO }

/**
 * 一条录制文件。
 *
 * 两个来源：app 私有目录（普通文件路径）与自定义目录（SAF 文档 URI）。
 * 对外表现要一致，所以位置统一放在 [location] 里，用 [external] 区分。
 */
data class RecordingFile(
    val name: String,
    val sizeBytes: Long,
    val modified: Long,
    /** 私有文件是绝对路径，自定义目录里是 `content://` 文档 URI */
    val location: String,
    val external: Boolean,
    val mime: String,
    /** 目录/来源的短名，列表里用来区分"这条存在哪儿" */
    val origin: String
) {
    val kind: Kind get() = RecordingFiles.kindOf(name)
}

/** 移动结果。 */
sealed interface MoveOutcome {
    /**
     * 主文件到位。
     *
     * [sidecarLost] = 同名 `.json` 没跟过去：文件本身能用，但录制频率丢了，
     * 拿去发射会被拒（`startTx` 查不到频率）。这不是失败，只是降级，必须让用户看见。
     */
    data class Moved(val uri: Uri, val sidecarLost: Boolean) : MoveOutcome

    /** 目标目录已有同名文件。中止，什么都没动。 */
    data object Duplicate : MoveOutcome

    data object Failed : MoveOutcome
}

/** 改名结果。两个成功分支都带上新名字，调用方不用再算一遍"扩展名沿用谁"。 */
sealed interface RenameOutcome {
    data class Ok(val name: String) : RenameOutcome

    /** 主文件改名成功，参数文件没跟上（发射时会查不到录制频率）。 */
    data class SidecarLost(val name: String) : RenameOutcome

    data class Error(val message: String) : RenameOutcome
}

/**
 * 一条已进回收站的记录（删除可撤销）。
 *
 * 私有目录里的文件先改名搬进 `.trash/`，5 秒后才真删；撤销就是把名字改回来。
 * `content://` 的文件改不了名，所以那边没有回收站，只能二次确认。
 */
data class TrashEntry(
    val originalPath: String,
    val trashedPath: String,
    val originalSidecar: String? = null,
    val trashedSidecar: String? = null
)

/**
 * 录制文件的枚举与增删移。
 *
 * 私有目录（`files/recordings`）在 Android 11+ 用文件管理器根本进不去，
 * 所以录制页必须自带一个入口：看得到、能把文件发出去、能删掉、能挪到别处。
 *
 * **每个 IQ 文件旁边都有一个同名 `.json`（sidecar）存录制频率。** 所以这里的
 * 增删移一律按"wav + json"成组处理：只搬 wav 会让发射按"没有频率"失败，
 * 只删 wav 会留下孤儿 json，下一次同名录制时把旧频率喂给发射。
 */
object RecordingFiles {

    private const val TAG = "RecordingFiles"

    /**
     * 本应用产出的文件名。
     *
     * **只认这些**，不列目录里的其它文件：自定义目录可能选在用户自己的文件夹上
     * （比如装着工程文件的目录），把那里面的东西一并列出来还带删除按钮，
     * 迟早会误删。宁可少列，不可误伤。
     *
     * 形如：
     *  - `ch1_wav_48k_20261023_150804.wav` / `ch2_ogg_48k_20261023_150804_1.ogg`
     *  - `iq_101851k_20000k_20261022_233210.wav`
     *  - `iq_101851k_20000k_20261022_233210_2.wav`（重名时自动加序号）
     *
     * 两类都允许尾部 `_N`：目标目录已有同名文件时，"改成新名字"就是加这个序号。
     * 序号必须留在模式内，否则改完名的文件会从列表里消失——用户会以为文件没了。
     */
    private val NAME_RE = Regex(
        // 只认**前缀**，不认完整命名格式。
        //
        // 原先要求整串匹配 `iq_{频率}k_{采样率}k_{日期}_{时间}.wav`，结果是：
        // 用户在列表里改个名（`iq_433500k_4000k_解锁Honda.wav`），文件立刻从列表消失
        // —— 数据还在磁盘上，但界面上"找不到了"，看起来就像被删了。
        // 前缀（`iq_` / `ch{N}_`）已经足够区分"本应用产出的文件"，后面的名字随便改。
        """^(?:ch\d+_.*\.(?:wav|ogg)|iq_.*\.wav)$""",
        RegexOption.IGNORE_CASE
    )

    fun isRecordingName(name: String): Boolean = NAME_RE.matches(name)

    /** 文件名的类型前缀决定一切；不匹配任何模式的名字按音频处理（不会出现在列表里）。 */
    fun kindOf(name: String): Kind = if (name.startsWith("iq_")) Kind.IQ else Kind.AUDIO

    /**
     * 从文件名反解录制频率：`iq_103400k_16000k_20261028_120000.wav` → 103400000。
     *
     * 这是 sidecar 之外**第二道来源**。自定义目录里的文件经常没有 .json：
     * 早期版本的 IQ 录制只把主体文件 publish 过去，参数留在私有目录，
     * 结果文件到了 SAF 目录就"查不到频率"，用户重命名也救不回来。
     * 名字里既然有频率，就该拿它兜底。
     */
    fun freqFromName(name: String): Long? =
        Regex("""^iq_(\d+)k_""").find(name)
            ?.groupValues?.getOrNull(1)?.toLongOrNull()?.times(1000L)

    /** 同名参数文件：去掉扩展名 + `.json`。 */
    fun sidecarName(name: String): String {
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        return "$base.json"
    }

    /** 名字是否还是列表认得的（改名、加序号之后用来复核）。 */
    fun isValidName(name: String): Boolean = isRecordingName(name) && name.isNotBlank()

    /**
     * 有没有读音频权限。
     *
     * 这个权限决定了能不能**列目录**：Android 11+ 的 scoped storage 下，
     * 没有它时 `DocumentsProvider` 的 children 查询会把目录过滤成空
     * （能写进去、读不出来）。有了它，用户在系统里往目录里加/删文件，列表都能如实反映。
     */
    fun hasAudioReadPermission(ctx: Context): Boolean {
        val perm = if (android.os.Build.VERSION.SDK_INT >= 33) {
            android.Manifest.permission.READ_MEDIA_AUDIO
        } else {
            android.Manifest.permission.READ_EXTERNAL_STORAGE
        }
        return androidx.core.content.ContextCompat.checkSelfPermission(ctx, perm) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    /** 该向系统申请哪个权限（API 33 之后是细分的音频权限）。 */
    fun audioReadPermission(): String =
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            android.Manifest.permission.READ_MEDIA_AUDIO
        } else {
            android.Manifest.permission.READ_EXTERNAL_STORAGE
        }

    /**
     * 列出所有录制文件：私有目录扫描 + 自定义目录 + 发布索引。
     *
     * 三条来源合并去重：
     *  - **私有目录**：直接扫盘；
     *  - **自定义目录**：拿到音频读权限时真的去查目录（这样用户在文件管理器里
     *    新增或删除文件，列表立刻如实反映）；
     *  - **发布索引**：本应用录过、但现在可能已被移到别的目录的文件——
     *    目录查询只看得到当前那棵树，移走的只能靠索引。
     */
    fun list(ctx: Context, treeUri: Uri?): List<RecordingFile> {
        purgeStaleTrash(ctx)
        val out = ArrayList<RecordingFile>()
        out += listPrivate(ctx)
        if (treeUri != null && hasAudioReadPermission(ctx)) {
            out += listDir(ctx, treeUri)
        }
        out += listPublished(ctx)
        // 同一条文件可能既在目录里又在索引里，按位置去重
        return out.distinctBy { it.location }.sortedByDescending { it.modified }
    }

    fun listPrivate(ctx: Context): List<RecordingFile> {
        val dir = RecordStorage.defaultDir(ctx)
        val files = runCatching { dir.listFiles() }.getOrNull() ?: return emptyList()
        // isFile 顺带把 `.trash/` 这个子目录排除掉：进了回收站的文件不该还在列表里
        return files.filter { it.isFile && it.length() > 0 && isRecordingName(it.name) }.map { f ->
            RecordingFile(
                name = f.name,
                sizeBytes = f.length(),
                modified = f.lastModified(),
                location = f.absolutePath,
                external = false,
                mime = RecordStorage.mimeOf(f.name),
                origin = tr("应用目录")
            )
        }
    }

    /**
     * 直接查目录现状（需要音频读权限）。
     *
     * **为什么不查 SAF**：实测在 Android 16 上，即使有了 `READ_MEDIA_AUDIO`，
     * `DocumentsProvider` 的 children 查询对这个目录仍然返回 0 行
     * （`queryDocument` 自身正常）。所以改用 MediaStore 发现文件——
     * 它索引了所有音频，能如实反映用户在文件管理器里的增删。
     *
     * 查到文件名后再拼出对应的 SAF 文档 URI，后续分享/删除/移动仍走同一条路。
     */
    private fun listDir(ctx: Context, treeUri: Uri): List<RecordingFile> {
        val dir = treeToPath(treeUri) ?: return emptyList()
        val resolver = ctx.contentResolver
        val label = RecordStorage.label(ctx, treeUri)
        val treeDocId = DocumentsContract.getTreeDocumentId(treeUri)

        val cols = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.SIZE,
            MediaStore.Audio.Media.DATE_MODIFIED,
            MediaStore.Audio.Media.MIME_TYPE
        )
        val out = ArrayList<RecordingFile>()
        runCatching {
            // LIKE 里的 % 和 _ 在文件名里可能出现，这里只用目录前缀，配合转义
            val pattern = dir.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "/%"
            resolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                cols,
                "${MediaStore.Audio.Media.DATA} LIKE ? ESCAPE '\\'",
                arrayOf(pattern),
                "${MediaStore.Audio.Media.DATE_MODIFIED} DESC"
            )?.use { c ->
                val iName = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val iSize = c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val iMod = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED)
                val iMime = c.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)
                while (c.moveToNext()) {
                    val name = c.getString(iName).orEmpty()
                    if (!isRecordingName(name)) continue
                    val size = if (c.isNull(iSize)) -1L else c.getLong(iSize)
                    if (size == 0L) continue
                    val sec = if (c.isNull(iMod)) 0L else c.getLong(iMod)
                    val mime = c.getString(iMime).orEmpty()
                    // document id 就是"父目录 id + / + 文件名"，据此还原 SAF URI
                    val docUri = runCatching {
                        DocumentsContract.buildDocumentUriUsingTree(
                            treeUri,
                            "$treeDocId/$name"
                        )
                    }.getOrNull() ?: continue
                    out += RecordingFile(
                        name = name,
                        sizeBytes = if (size < 0L) 0L else size,
                        modified = if (sec > 0L) sec * 1000L else 0L,
                        location = docUri.toString(),
                        external = true,
                        mime = mime.ifEmpty { RecordStorage.mimeOf(name) },
                        origin = label
                    )
                }
            }
        }.onFailure { Log.w(TAG, "listDir failed: ${it.message}") }
        return out
    }

    /** 树 URI → 绝对路径（`primary:Recordings/SDR` → `/storage/emulated/0/Recordings/SDR`）。 */
    private fun treeToPath(treeUri: Uri): String? = runCatching {
        val docId = DocumentsContract.getTreeDocumentId(treeUri)
        val volume = docId.substringBefore(':', "")
        val rel = docId.substringAfter(':', "")
        val base = if (volume == "primary") {
            android.os.Environment.getExternalStorageDirectory().absolutePath
        } else {
            "/storage/$volume"
        }
        if (rel.isEmpty()) base else "$base/$rel"
    }.getOrNull()

    /**
     * 自定义目录里的文件：读发布索引，逐条校验是否还活着。
     *
     * 校验方式是 `queryDocument` 取一条——文件被用户在系统里删掉时返回空，
     * 顺手从索引里剔除，列表就不会一直挂着一个点开报错的条目。
     *
     * 每条按**它自己所属的树**判断授权与目录名：文件被移动到别的目录后，
     * 它仍然该出现在列表里，只是来源变了。
     */
    private fun listPublished(ctx: Context): List<RecordingFile> {
        val resolver = ctx.contentResolver
        val labelCache = HashMap<String, String>()
        val alive = ArrayList<RecordingFile>()
        val dead = ArrayList<String>()

        for (e in RecordIndex.load(ctx)) {
            val tree = runCatching { Uri.parse(e.tree) }.getOrNull()
            if (tree == null || !RecordStorage.hasPermission(ctx, tree)) continue
            val exists = runCatching {
                resolver.query(
                    Uri.parse(e.uri),
                    arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                    null, null, null
                )?.use { it.moveToFirst() } ?: false
            }.getOrDefault(false)
            if (!exists) {
                dead += e.uri
                continue
            }
            alive += RecordingFile(
                name = e.name,
                sizeBytes = e.sizeBytes,
                modified = e.modified,
                location = e.uri,
                external = true,
                mime = RecordStorage.mimeOf(e.name),
                origin = labelCache.getOrPut(e.tree) { RecordStorage.label(ctx, tree) }
            )
        }
        if (dead.isNotEmpty()) {
            Log.i(TAG, "drop ${dead.size} missing entries")
            RecordIndex.removeAll(ctx, dead)
        }
        return alive
    }

    // ---------------------------------------------------------------- 位置抽象

    /** 一条文件（或它的 sidecar）落在哪儿：私有路径 or SAF 文档。 */
    private sealed interface Loc {
        data class Path(val file: File) : Loc
        data class Doc(val uri: Uri) : Loc
    }

    private fun locOf(f: RecordingFile): Loc =
        if (f.external) Loc.Doc(Uri.parse(f.location)) else Loc.Path(File(f.location))

    /** 同名参数文件的位置；私有目录与 SAF 目录都支持。 */
    private fun sidecarOf(f: RecordingFile): Loc? = when (val loc = locOf(f)) {
        is Loc.Path -> loc.file.parentFile?.let { Loc.Path(File(it, sidecarName(f.name))) }
        is Loc.Doc -> sibling(loc.uri, sidecarName(f.name))?.let { Loc.Doc(it) }
    }

    /** 同一目录下的兄弟文档 URI（SAF 里没有"取父目录列表"的廉价办法，只能按 docId 拼）。 */
    private fun sibling(fileUri: Uri, name: String): Uri? = runCatching {
        val docId = DocumentsContract.getDocumentId(fileUri)
        val parent = docId.substringBeforeLast('/', "")
        val newId = if (parent.isEmpty()) name else "$parent/$name"
        if (DocumentsContract.isTreeUri(fileUri)) {
            DocumentsContract.buildDocumentUriUsingTree(fileUri, newId)
        } else {
            DocumentsContract.buildDocumentUri(fileUri.authority ?: return null, newId)
        }
    }.getOrNull()

    private fun exists(ctx: Context, loc: Loc): Boolean = when (loc) {
        is Loc.Path -> loc.file.exists()
        is Loc.Doc -> runCatching {
            ctx.contentResolver.query(
                loc.uri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null, null, null
            )?.use { it.moveToFirst() } ?: false
        }.getOrDefault(false)
    }

    private fun readText(ctx: Context, loc: Loc): String? = runCatching {
        when (loc) {
            is Loc.Path -> loc.file.readText()
            is Loc.Doc -> ctx.contentResolver.openInputStream(loc.uri)
                ?.use { it.readBytes().toString(Charsets.UTF_8) }
        }
    }.getOrNull()

    private fun openStream(ctx: Context, loc: Loc): java.io.InputStream? = runCatching {
        when (loc) {
            is Loc.Path -> loc.file.inputStream()
            is Loc.Doc -> ctx.contentResolver.openInputStream(loc.uri)
        }
    }.getOrNull()

    private fun sizeOf(ctx: Context, loc: Loc): Long = when (loc) {
        is Loc.Path -> loc.file.length()
        is Loc.Doc -> runCatching {
            ctx.contentResolver.openAssetFileDescriptor(loc.uri, "r")?.use { it.length }
        }.getOrNull() ?: -1L
    }

    private fun deleteLoc(ctx: Context, loc: Loc): Boolean = runCatching {
        when (loc) {
            is Loc.Path -> loc.file.delete()
            is Loc.Doc -> DocumentsContract.deleteDocument(ctx.contentResolver, loc.uri)
        }
    }.getOrElse {
        Log.w(TAG, "delete failed: ${it.message}")
        false
    }

    private fun displayNameOf(ctx: Context, uri: Uri): String? = runCatching {
        ctx.contentResolver.query(
            uri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null
        )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()

    // ---------------------------------------------------------------- 参数文件

    fun hasSidecar(ctx: Context, f: RecordingFile): Boolean =
        sidecarOf(f)?.let { exists(ctx, it) } == true

    /** 读 sidecar 里的录制频率；没有（或读不出来）返回 null。 */
    fun sidecarFreq(ctx: Context, f: RecordingFile): Long? {
        val loc = sidecarOf(f) ?: return null
        val text = readText(ctx, loc) ?: return null
        return runCatching { JSONObject(text).optLong("freqHz", 0L).takeIf { it > 0L } }.getOrNull()
    }

    /** 把 sidecar 整个读出来（详情页展示用），读不到返回 null。 */
    fun sidecarJson(ctx: Context, f: RecordingFile): String? =
        sidecarOf(f)?.let { readText(ctx, it) }

    // ---------------------------------------------------------------- 增删移

    /**
     * 目标目录里是否已有同名文件。
     *
     * **必须先查**：`RecordStorage.copyInto` 走 `DocumentsContract.createDocument`，
     * 同名时 SAF 会静默改名成 `name (1).wav`。那个名字不再匹配 [NAME_RE]，
     * 结果是"移动成功、文件从列表里消失"——比移动失败糟糕得多。
     */
    fun existsIn(ctx: Context, destTree: Uri, name: String): Boolean {
        val dir = treeToPath(destTree)
        if (dir != null) {
            val hit = runCatching {
                ctx.contentResolver.query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    arrayOf(MediaStore.Audio.Media._ID),
                    "${MediaStore.Audio.Media.DATA} = ?",
                    arrayOf("$dir/$name"),
                    null
                )?.use { it.moveToFirst() } ?: false
            }.getOrDefault(false)
            if (hit) return true
        }
        // MediaStore 可能还没索引到刚写进去的文件，索引兜底（只覆盖本应用写过的）
        return RecordIndex.load(ctx).any { it.name == name && it.tree == destTree.toString() }
    }

    /**
     * 文件是否已经在这棵树里。
     *
     * 用来挡"移动到它已经在的文件夹"：那种情况下 [existsIn] 会命中它自己，
     * 弹出"目标已有同名文件 → 改成新名字"，看起来像一次改名，用户会以为文件被复制了。
     */
    fun isInTree(ctx: Context, f: RecordingFile, tree: Uri): Boolean {
        if (!f.external) return false
        return runCatching {
            val fileTree = DocumentsContract.getTreeDocumentId(Uri.parse(f.location))
            val destTree = DocumentsContract.getTreeDocumentId(tree)
            fileTree == destTree
        }.getOrDefault(false)
    }

    /**
     * 目标目录里第一个没被占用的名字（`x.wav` → `x_2.wav` → `x_3.wav`…）。
     *
     * 只在"目标已有同名文件"时用。序号加在扩展名之前，且**留在 [NAME_RE] 允许的形状里**
     * （两类都接受尾部 `_N`），这样搬过去的文件照样出现在列表里。
     */
    fun uniqueNameIn(ctx: Context, destTree: Uri, name: String): String {
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        for (n in 2..99) {
            val cand = "${base}_$n$ext"
            if (!existsIn(ctx, destTree, cand)) return cand
        }
        return name
    }

    /**
     * 移动到指定目录：复制 → 校验 → 删源，wav 与 sidecar 成组。
     *
     * 顺序不能反。复制失败时源文件原样保留，最坏情况是"没移动成功"，
     * 不会出现"删了但没拷过去"。sidecar 搬不过去只降级（[MoveOutcome.Moved.sidecarLost]），
     * 不能因此判移动失败——主文件已经在目标目录了，判失败会让用户以为两边都没有。
     *
     * @param asName 落地时改名（解决同名冲突用）；null = 保持原名
     */
    fun moveTo(
        ctx: Context,
        f: RecordingFile,
        destTree: Uri,
        asName: String? = null
    ): MoveOutcome {
        val targetName = asName ?: f.name
        if (existsIn(ctx, destTree, targetName)) return MoveOutcome.Duplicate
        val src = locOf(f)
        val doc = RecordStorage.copyInto(ctx, destTree, targetName, f.sizeBytes) {
            openStream(ctx, src)
        } ?: return MoveOutcome.Failed

        // SAF 同名会静默改名为 "name (1).wav"，写完立刻核对一次真实名字，不对就撤回
        if (displayNameOf(ctx, doc) != targetName) {
            Log.w(TAG, "target renamed by provider, abort: $targetName")
            runCatching { DocumentsContract.deleteDocument(ctx.contentResolver, doc) }
            return MoveOutcome.Duplicate
        }

        // sidecar 先复制：删源之前必须已经有一份在目标目录
        val sidecar = sidecarOf(f)?.takeIf { exists(ctx, it) }
        var sidecarLost = false
        if (sidecar != null) {
            val copied = RecordStorage.copyInto(
                ctx, destTree, sidecarName(targetName), sizeOf(ctx, sidecar)
            ) { openStream(ctx, sidecar) }
            if (copied == null) {
                sidecarLost = true
                Log.w(TAG, "sidecar copy failed: ${sidecarName(targetName)}")
            }
        }

        if (!deleteLoc(ctx, src)) {
            // 目标已经写好了，源却删不掉（有些 provider 只读）——别留两份，把目标撤回
            runCatching { DocumentsContract.deleteDocument(ctx.contentResolver, doc) }
            return MoveOutcome.Failed
        }
        if (sidecar != null) deleteLoc(ctx, sidecar)
        RecordIndex.remove(ctx, f.location)
        RecordIndex.record(ctx, destTree, doc, targetName, f.sizeBytes)
        return MoveOutcome.Moved(doc, sidecarLost)
    }

    /** 删除（wav + sidecar 成组）。返回主文件是否真的删掉了。 */
    fun delete(ctx: Context, f: RecordingFile): Boolean {
        val ok = deleteLoc(ctx, locOf(f))
        // 主文件删掉了才删 sidecar：反过来一旦主文件删失败，参数就白丢了
        sidecarOf(f)?.let { if (ok) deleteLoc(ctx, it) }
        if (ok) RecordIndex.remove(ctx, f.location)
        return ok
    }

    /**
     * 改名（wav + sidecar 成组）。[input] 可以带也可以不带扩展名，扩展名沿用原文件。
     *
     * 改名后的名字**不再匹配 [NAME_RE]** 时（用户起了中文名）文件仍在原处、仍可分享，
     * 只是不再出现在列表里——与桌面版行为一致，这里不额外限制。
     */
    fun rename(ctx: Context, f: RecordingFile, input: String): RenameOutcome {
        val ext = f.name.substringAfterLast('.', "")
        val base = input.trim()
            .removeSuffix(".wav").removeSuffix(".WAV")
            .removeSuffix(".ogg").removeSuffix(".OGG")
        if (base.isEmpty()) return RenameOutcome.Error(tr("名字不能为空"))
        if (base.any { it in "\\/:*?\"<>|" }) return RenameOutcome.Error(tr("名字里不能有 \\ / : * ? \" < > |"))
        // 保住类型前缀：`iq_` / `ch{N}_` 是"这是本应用录的哪一类"的唯一凭据。
        // 用户把 `iq_433500k_4000k_解锁Honda.wav` 改成 `解锁Honda.wav` 之后，
        // 文件还在磁盘上，但列表认不出来 —— 界面上就是"文件不见了"。
        val prefix = when {
            f.name.startsWith("iq_", ignoreCase = true) -> "iq_"
            f.name.startsWith("ch", ignoreCase = true) -> f.name.substringBefore('_') + "_"
            else -> ""
        }
        val typedBase =
            if (prefix.isNotEmpty() && !base.startsWith(prefix, ignoreCase = true)) prefix + base
            else base
        val newName = if (ext.isEmpty()) typedBase else "$typedBase.$ext"
        if (newName == f.name) return RenameOutcome.Ok(f.name)

        return when (val loc = locOf(f)) {
            is Loc.Path -> renamePrivate(ctx, f, loc.file, newName)
            is Loc.Doc -> renameDocument(ctx, f, loc.uri, newName)
        }
    }

    private fun renamePrivate(
        ctx: Context,
        f: RecordingFile,
        src: File,
        newName: String
    ): RenameOutcome {
        val target = File(src.parentFile, newName)
        if (target.exists()) return RenameOutcome.Error(tr("已经有同名录音了"))
        if (!src.renameTo(target)) return RenameOutcome.Error(tr("重命名失败"))
        val sidecar = sidecarOf(f) as? Loc.Path
        if (sidecar != null && sidecar.file.exists()) {
            val moved = sidecar.file.renameTo(File(target.parentFile, sidecarName(newName)))
            if (!moved) {
                // 改不动就用新名重写一份（内容照旧），别让参数彻底丢掉
                val text = readText(ctx, sidecar)
                val rewritten = text != null && runCatching {
                    File(target.parentFile, sidecarName(newName)).writeText(text)
                }.isSuccess
                if (!rewritten) return RenameOutcome.SidecarLost(newName)
            }
            sidecar.file.delete()
        }
        return RenameOutcome.Ok(newName)
    }

    private fun renameDocument(
        ctx: Context,
        f: RecordingFile,
        uri: Uri,
        newName: String
    ): RenameOutcome {
        val resolver = ctx.contentResolver
        val renamed = runCatching { DocumentsContract.renameDocument(resolver, uri, newName) }
            .getOrNull() ?: return RenameOutcome.Error(tr("这个目录不支持改名"))
        val sidecar = sidecarOf(f) as? Loc.Doc
        if (sidecar != null && exists(ctx, sidecar)) {
            val ok = runCatching {
                DocumentsContract.renameDocument(resolver, sidecar.uri, sidecarName(newName))
            }.isSuccess
            if (!ok) {
                // 退一步：把内容抄进新名字的文件（复制 ⇒ 删旧），拿不到树就认降级
                val copied = rewriteSiblingSidecar(ctx, f, renamed, newName)
                return if (copied) RenameOutcome.Ok(newName) else RenameOutcome.SidecarLost(newName)
            }
        }
        return RenameOutcome.Ok(newName)
    }

    /** 在 [renamed] 所在目录里新建一份 sidecar（内容抄原 sidecar），用于"改不了名就重写"。 */
    private fun rewriteSiblingSidecar(ctx: Context, f: RecordingFile, renamed: Uri, newName: String): Boolean {
        val old = sidecarOf(f) ?: return false
        val text = readText(ctx, old) ?: return false
        val tree = RecordIndex.load(ctx).firstOrNull { it.uri == f.location }
            ?.let { runCatching { Uri.parse(it.tree) }.getOrNull() }
        if (tree != null) {
            val doc = RecordStorage.copyInto(
                ctx, tree, sidecarName(newName), text.toByteArray().size.toLong()
            ) { text.toByteArray().inputStream() }
            if (doc != null) {
                deleteLoc(ctx, old)
                return true
            }
        }
        // 没有树授权时退到"兄弟文档直接写"：能 openOutputStream 就写
        return runCatching {
            val uri = sibling(renamed, sidecarName(newName)) ?: return false
            val created = ctx.contentResolver.openOutputStream(uri)
            created?.use { it.write(text.toByteArray()) }
            created != null
        }.getOrDefault(false)
    }

    // ---------------------------------------------------------------- 回收站（删除可撤销）

    private fun trashDir(ctx: Context): File = File(RecordStorage.defaultDir(ctx), ".trash").apply { mkdirs() }

    /**
     * 私有文件进回收站：wav 与 sidecar 一起改名搬进 `.trash/`。
     *
     * 只支持私有目录——`content://` 那侧改名要先 `renameDocument`，很多 provider 直接拒，
     * 而且回滚不可靠。那边退回"二次确认后真删"。
     */
    fun trash(ctx: Context, f: RecordingFile): TrashEntry? {
        if (f.external) return null
        val src = File(f.location)
        if (!src.exists()) return null
        val tag = java.util.UUID.randomUUID().toString().take(8)
        val dir = trashDir(ctx)
        val dst = File(dir, "${tag}_${src.name}")
        if (!src.renameTo(dst)) return null
        var origJson: String? = null
        var trashJson: String? = null
        val sidecar = sidecarOf(f) as? Loc.Path
        if (sidecar != null && sidecar.file.exists()) {
            val jd = File(dir, "${tag}_${sidecar.file.name}")
            if (sidecar.file.renameTo(jd)) {
                origJson = sidecar.file.absolutePath
                trashJson = jd.absolutePath
            }
        }
        return TrashEntry(src.absolutePath, dst.absolutePath, origJson, trashJson)
    }

    /** 撤销删除：把文件名字改回去。原位置已有同名文件时不覆盖（返回 false）。 */
    fun restore(ctx: Context, e: TrashEntry): Boolean {
        val trashed = File(e.trashedPath)
        val original = File(e.originalPath)
        if (!trashed.exists() || original.exists()) return false
        if (!trashed.renameTo(original)) return false
        val tj = e.trashedSidecar?.let { File(it) }
        val oj = e.originalSidecar?.let { File(it) }
        if (tj != null && oj != null && tj.exists()) tj.renameTo(oj)
        return true
    }

    /** 真删（撤销窗口过后调用）。 */
    fun purge(ctx: Context, e: TrashEntry) {
        runCatching { File(e.trashedPath).delete() }
        e.trashedSidecar?.let { runCatching { File(it).delete() } }
    }

    /**
     * 清掉陈旧的回收站内容。
     *
     * 撤销窗口只有 5 秒，但进程可能在窗口里被杀（切后台、系统回收）——
     * 那些文件会一直占着空间。列表每次加载顺手扫一遍，超过一小时的直接删。
     */
    fun purgeStaleTrash(ctx: Context, maxAgeMs: Long = 60L * 60L * 1000L) {
        runCatching {
            val dir = File(RecordStorage.defaultDir(ctx), ".trash")
            val now = System.currentTimeMillis()
            dir.listFiles()?.forEach { f ->
                if (now - f.lastModified() > maxAgeMs) f.delete()
            }
        }
    }

    // ---------------------------------------------------------------- 时长 / 体积

    /**
     * 从 WAV 头读时长。IQ 与通道音频都是 RIFF/WAVE，`fmt ` 里的 byteRate
     * 加上 `data` 块长度就够算，不用解码。
     *
     * 只读文件头 4 KB：IQ 文件动辄几个 GB，不可能为了一个"1:23"去读整份。
     * 读不出来（OGG、被截断、provider 不支持 seek）返回 null，列表就不显示时长。
     */
    fun wavDurationMs(ctx: Context, f: RecordingFile): Long? {
        val head = readHead(ctx, locOf(f), 4096) ?: return null
        return wavDurationMsOf(head, f.sizeBytes)
    }

    private fun readHead(ctx: Context, loc: Loc, limit: Int): ByteArray? = runCatching {
        val input = when (loc) {
            is Loc.Path -> loc.file.inputStream()
            is Loc.Doc -> ctx.contentResolver.openInputStream(loc.uri)
        } ?: return null
        input.use { stream ->
            val buf = ByteArray(limit)
            var read = 0
            while (read < limit) {
                val n = stream.read(buf, read, limit - read)
                if (n <= 0) break
                read += n
            }
            buf.copyOf(read)
        }
    }.getOrNull()

    /**
     * WAV 头解析（纯函数，可在 JVM 单测里断言）。
     *
     * @param head 文件头若干字节
     * @param fileSize 整份文件大小（`data` 块长度写成 0 或 0xFFFFFFFF 时用它兜底）
     */
    fun wavDurationMsOf(head: ByteArray, fileSize: Long): Long? {
        if (head.size < 12) return null
        if (!(head[0] == 'R'.code.toByte() && head[1] == 'I'.code.toByte() &&
                head[2] == 'F'.code.toByte() && head[3] == 'F'.code.toByte())
        ) return null
        var pos = 12
        var byteRate = -1L
        var dataBytes = -1L
        while (pos + 8 <= head.size) {
            val id = String(head, pos, 4, Charsets.US_ASCII)
            val size = le32(head, pos + 4)
            if (id == "fmt " && pos + 8 + 16 <= head.size) {
                // fmt 块：+0 audioFormat / +4 channels / +8 sampleRate / +12 byteRate
                byteRate = le32(head, pos + 8 + 8)
            } else if (id == "data") {
                dataBytes = if (size <= 0L || size > fileSize) fileSize - (pos + 8) else size
                break
            }
            pos += 8 + size.toInt()
            if (size % 2L == 1L) pos++
        }
        if (byteRate <= 0L || dataBytes <= 0L) return null
        return dataBytes * 1000L / byteRate
    }

    private fun le32(b: ByteArray, at: Int): Long {
        if (at + 4 > b.size) return -1L
        return (b[at].toLong() and 0xFF) or
            ((b[at + 1].toLong() and 0xFF) shl 8) or
            ((b[at + 2].toLong() and 0xFF) shl 16) or
            ((b[at + 3].toLong() and 0xFF) shl 24)
    }

    fun formatSize(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format(Locale.US, "%.2f GB", bytes / 1073741824.0)
        bytes >= 1L shl 20 -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1L shl 10 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    fun formatTime(ms: Long): String {
        if (ms <= 0L) return ""
        return SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(ms))
    }

    /** 时长读数：`0:42` / `12:03` / `1:02:03`。 */
    fun formatDuration(ms: Long): String {
        if (ms <= 0L) return ""
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }
}
