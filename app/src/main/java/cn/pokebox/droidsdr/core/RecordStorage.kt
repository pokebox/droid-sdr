package cn.pokebox.droidsdr.core

import cn.pokebox.droidsdr.core.i18n.tr

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import java.io.File

/**
 * 录音保存位置。
 *
 * Android 10 起不能再往任意路径直接写文件，选目录必须走 SAF
 * （`ACTION_OPEN_DOCUMENT_TREE`）。拿到的是 `content://` 的树 URI，
 * **没有任何可以交给 native 的路径**，而 native 侧要真实路径 + 能 seek（WAV 头回填）。
 *
 * 所以做法是"先落本地，收工再搬"：
 * 录制期间照旧写 app 私有目录的暂存文件，停止后把成品复制进用户选的目录，
 * 复制成功才删暂存。音频文件通常几十 MB，这是一瞬间的事。
 *
 * 复制失败（目录被删、权限被回收、空间不足）时**不删暂存**，
 * 文件还在 app 私有目录里，调用方把真实路径告诉用户即可，不会丢录音。
 */
object RecordStorage {

    private const val TAG = "RecordStorage"

    /** 暂存/默认保存目录。与加这个功能之前是同一个位置，升级后旧文件照旧。 */
    fun defaultDir(ctx: Context): File = File(ctx.filesDir, "recordings").apply { mkdirs() }

    /** 系统目录选择器。可持久化授权，选一次以后一直能用。 */
    fun treeIntent(): Intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }

    /** 把授权持久化。不调这个，重启 app 后 URI 就写不动了。 */
    fun takePermission(ctx: Context, uri: Uri): Boolean = runCatching {
        ctx.contentResolver.takePersistableUriPermission(
            uri,
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        )
        true
    }.getOrElse {
        Log.w(TAG, "takePersistableUriPermission failed: ${it.message}")
        false
    }

    /** 换目录或恢复默认时把旧授权还回去，别让系统里的持久授权越攒越多。 */
    fun releasePermission(ctx: Context, uri: Uri) {
        runCatching {
            ctx.contentResolver.releasePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
    }

    /** 授权是否还在（用户可能把文件夹删了，或在系统设置里撤销了）。 */
    fun hasPermission(ctx: Context, uri: Uri): Boolean = runCatching {
        ctx.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
    }.getOrDefault(false)

    /**
     * 目录的显示名：优先问 DocumentsProvider 要，拿不到就用 URI 尾段兜底。
     * 典型返回值是 `Download`、`SDR`、`主存储/Recordings` 之类。
     */
    fun label(ctx: Context, uri: Uri): String {
        val id = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull().orEmpty()
        // documentId 形如 "primary:Recordings" 或 "1A2B-3C4D:MyDir"
        val tail = id.substringAfterLast(':').ifEmpty { id }
        val name = runCatching {
            DocumentsContract.getDocumentId(
                DocumentsContract.buildDocumentUriUsingTree(uri, id)
            )
        }.getOrNull()
        val shown = when {
            !name.isNullOrBlank() -> name.substringAfterLast(':').ifEmpty { name }
            tail.isNotBlank() -> tail
            else -> uri.lastPathSegment.orEmpty()
        }
        return shown.ifBlank { tr("已选文件夹") }
    }

    /**
     * 把成品搬到用户选的目录。
     *
     * @return 新文件的 `content://` URI；失败返回 null（此时 [src] 原样保留）。
     */
    fun publish(ctx: Context, src: File, treeUri: Uri): Uri? {
        if (!src.exists() || src.length() == 0L) return null
        val bytes = src.length()
        val doc = copyInto(ctx, treeUri, src.name, bytes) { src.inputStream() } ?: return null
        src.delete()
        Log.i(TAG, "published ${src.name} -> $doc ($bytes bytes)")
        return doc
    }

    /**
     * 往 SAF 目录里复制一份，**校验字节数**之后才算成功。
     *
     * 录制收尾和"移动文件"都用它：源可以是私有文件，也可以是另一个 `content://` 文档
     * （[open] 由调用方给，这里只管道数据）。
     *
     * @param expectBytes 期望字节数，小于 0 表示不校验
     * @return 新文档的 URI；失败返回 null，并且会删掉写了一半的目标，不留残片
     */
    fun copyInto(
        ctx: Context,
        treeUri: Uri,
        name: String,
        expectBytes: Long,
        open: () -> java.io.InputStream?
    ): Uri? {
        val resolver = ctx.contentResolver
        val treeDoc = runCatching {
            DocumentsContract.buildDocumentUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri)
            )
        }.getOrNull() ?: return null

        val doc = runCatching {
            DocumentsContract.createDocument(resolver, treeDoc, mimeOf(name), name)
        }.getOrNull()
        if (doc == null) {
            Log.w(TAG, "createDocument failed: $name")
            return null
        }

        val ok = runCatching {
            resolver.openOutputStream(doc)?.use { out ->
                open()?.use { input -> input.copyTo(out, 1 shl 16) }
                    ?: error("open source failed")
            } ?: error("openOutputStream returned null")
        }.isSuccess

        if (!ok) {
            // 半截文件比没有更糟：删掉目标，源保持原样
            runCatching { DocumentsContract.deleteDocument(resolver, doc) }
            Log.w(TAG, "copy failed: $name")
            return null
        }

        // 大小对得上才认（有些 provider 写流会静默截断）
        if (expectBytes >= 0) {
            val written = runCatching { resolver.openAssetFileDescriptor(doc, "r")?.use { it.length } }
                .getOrNull() ?: -1L
            if (written >= 0 && written != expectBytes) {
                Log.w(TAG, "size mismatch: $written != $expectBytes")
                runCatching { DocumentsContract.deleteDocument(resolver, doc) }
                return null
            }
        }
        return doc
    }

    /** WAV 给 audio/x-wav，OGG 给 audio/ogg；其余按二进制流，扩展名仍由文件名带出去。 */
    fun mimeOf(fileName: String): String = when {
        fileName.endsWith(".wav", true) -> "audio/x-wav"
        fileName.endsWith(".ogg", true) -> "audio/ogg"
        else -> "application/octet-stream"
    }
}
