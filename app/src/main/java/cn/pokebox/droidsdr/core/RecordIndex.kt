package cn.pokebox.droidsdr.core

import android.content.Context
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 一条"已发布到自定义目录"的记录。 */
data class PublishedEntry(
    val name: String,
    /** 文件在 SAF 树里的 `content://` URI */
    val uri: String,
    /** 它属于哪棵树（用户换目录后，旧树的条目不再显示） */
    val tree: String,
    val sizeBytes: Long,
    val modified: Long
)

/**
 * 已发布录制的本地索引。
 *
 * **为什么需要它**：Android 11+ 的 scoped storage 里，`/sdcard` 上目录的属主是 MediaProvider
 * （`u0_a265` + `media_rw` 组），普通 app 既不是属主也不在该组，
 * 于是 `DocumentsProvider` 的 children 查询会按**调用者可见性**过滤成空——
 * 表现为"文件明明写进去了，列表却什么都没有"（实测 `rows=0`，而 `ls` 能看到文件）。
 *
 * 绕开的办法是记账：发布成功时把 URI 与元数据写进这个索引，列表直接读索引，
 * 逐条用 `queryDocument` 校验是否还在（不在就顺手清掉）。这样：
 *  - 不申请任何存储权限（SAF 授权本来就够读写单个文档）
 *  - 行为可预测：只显示本应用录制的文件，不会因为目录里混了别的东西就多出来
 *  - 用户在系统里删了文件，下次打开列表会自动剔除
 */
object RecordIndex {

    private const val TAG = "RecordIndex"
    private const val FILE = "published-recordings.json"

    private val lock = Any()

    private fun file(ctx: Context): File = File(ctx.filesDir, FILE)

    fun load(ctx: Context): List<PublishedEntry> = synchronized(lock) {
        val f = file(ctx)
        if (!f.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val name = o.optString("name")
                val uri = o.optString("uri")
                if (name.isEmpty() || uri.isEmpty()) return@mapNotNull null
                PublishedEntry(
                    name = name,
                    uri = uri,
                    tree = o.optString("tree"),
                    sizeBytes = o.optLong("size"),
                    modified = o.optLong("modified")
                )
            }
        }.getOrElse {
            Log.w(TAG, "load failed: ${it.message}")
            emptyList()
        }
    }

    private fun save(ctx: Context, list: List<PublishedEntry>) = synchronized(lock) {
        runCatching {
            val arr = JSONArray()
            list.forEach { e ->
                arr.put(
                    JSONObject()
                        .put("name", e.name)
                        .put("uri", e.uri)
                        .put("tree", e.tree)
                        .put("size", e.sizeBytes)
                        .put("modified", e.modified)
                )
            }
            file(ctx).writeText(arr.toString())
        }.onFailure { Log.w(TAG, "save failed: ${it.message}") }
    }

    fun add(ctx: Context, entry: PublishedEntry) {
        val list = load(ctx).filterNot { it.uri == entry.uri } + entry
        save(ctx, list)
    }

    fun remove(ctx: Context, uriOrPath: String) {
        val list = load(ctx)
        val kept = list.filterNot { it.uri == uriOrPath || it.name == uriOrPath }
        if (kept.size != list.size) save(ctx, kept)
    }

    fun removeAll(ctx: Context, uris: Collection<String>) {
        if (uris.isEmpty()) return
        val set = uris.toSet()
        val list = load(ctx)
        val kept = list.filterNot { it.uri in set }
        if (kept.size != list.size) save(ctx, kept)
    }

    /** 发布成功后登记一条。 */
    fun record(ctx: Context, treeUri: Uri, doc: Uri, name: String, sizeBytes: Long) {
        add(
            ctx,
            PublishedEntry(
                name = name,
                uri = doc.toString(),
                tree = treeUri.toString(),
                sizeBytes = sizeBytes,
                modified = System.currentTimeMillis()
            )
        )
    }
}
