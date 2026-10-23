package cn.pokebox.droidsdr.core

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
)

/**
 * 录制文件的枚举与增删移。
 *
 * 私有目录（`files/recordings`）在 Android 11+ 用文件管理器根本进不去，
 * 所以录制页必须自带一个入口：看得到、能把文件发出去、能删掉、能挪到别处。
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
     */
    private val NAME_RE = Regex(
        """^(?:ch\d+_(?:wav|ogg)_\d+k_\d{8}_\d{6}(?:_\d+)?\.(?:wav|ogg)""" +
            """|iq_\d+k_\d+k_\d{8}_\d{6}\.wav)$"""
    )

    fun isRecordingName(name: String): Boolean = NAME_RE.matches(name)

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
        return files.filter { it.isFile && it.length() > 0 && isRecordingName(it.name) }.map { f ->
            RecordingFile(
                name = f.name,
                sizeBytes = f.length(),
                modified = f.lastModified(),
                location = f.absolutePath,
                external = false,
                mime = RecordStorage.mimeOf(f.name),
                origin = "应用目录"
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

    /** 删除。返回是否真的删掉了。 */
    fun delete(ctx: Context, f: RecordingFile): Boolean {
        val ok = runCatching {
            if (f.external) {
                DocumentsContract.deleteDocument(ctx.contentResolver, Uri.parse(f.location))
            } else {
                File(f.location).delete()
            }
        }.getOrElse {
            Log.w(TAG, "delete failed: ${f.name}: ${it.message}")
            false
        }
        if (ok) RecordIndex.remove(ctx, f.location)
        return ok
    }

    /**
     * 移动到指定目录：复制 → 校验字节数 → 删源。
     *
     * 顺序不能反。复制失败时源文件原样保留，最坏情况是"没移动成功"，
     * 不会出现"删了但没拷过去"。
     */
    fun moveTo(ctx: Context, f: RecordingFile, destTree: Uri): Uri? {
        val resolver = ctx.contentResolver
        val doc = RecordStorage.copyInto(ctx, destTree, f.name, f.sizeBytes) {
            if (f.external) resolver.openInputStream(Uri.parse(f.location))
            else File(f.location).inputStream()
        } ?: return null

        val removed = delete(ctx, f)
        if (!removed) {
            // 目标已经写好了，源却删不掉（有些 provider 只读）——别留两份，把目标撤回
            runCatching { DocumentsContract.deleteDocument(resolver, doc) }
            return null
        }
        RecordIndex.record(ctx, destTree, doc, f.name, f.sizeBytes)
        return doc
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
}
