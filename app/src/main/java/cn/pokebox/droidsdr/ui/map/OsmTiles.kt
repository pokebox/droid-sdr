package cn.pokebox.droidsdr.ui.map

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.LruCache
import cn.pokebox.droidsdr.BuildConfig
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** 一张 OSM 栅格瓦片的坐标（Web Mercator / XYZ 方案）。 */
internal data class OsmTile(val z: Int, val x: Int, val y: Int) {
    val key: String get() = "$z/$x/$y"
}

/**
 * OpenStreetMap 标准瓦片的轻量加载器：零第三方依赖，无需 API Key。
 *
 * 缓存分两层：
 *  - 内存 LRU（512 张，RGB_565 约 64 MB）：进程存活期间一直保留，覆盖多级缩放的往返；
 *  - 磁盘缓存（`cacheDir/osm_tiles`）：放在应用缓存目录，随系统「清除缓存」一并清理；
 *    保留 30 天（读取会刷新访问时间），总量超过 256 MB 时从最旧的开始淘汰。
 *
 * 遵循 OSM 瓦片使用政策：带可识别的 User-Agent、内存与磁盘双重缓存、
 * 失败后 30 秒内不重复请求。用户可在侧栏菜单「地图缓存」中查看占用并手动清除。
 */
internal object OsmTiles {
    private const val TAG = "OsmTiles"
    private const val RETRY_COOLDOWN_MS = 30_000L
    private const val MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000
    private const val MAX_DISK_BYTES = 256L * 1024 * 1024
    private const val USER_AGENT =
        "droidSDR/${BuildConfig.VERSION_NAME} (Android; +https://github.com/pokebox/droid-sdr)"

    // LruCache 按条目数计（sizeOf 恒为 1）。宽屏平板一屏可见 150+ 张瓦片，
    // 容量要能同时装下相邻两三级缩放，来回缩放时才不会因淘汰而重新变黑。
    // RGB_565 单张约 128 KB，512 张上限约 64 MB。
    private val mem = object : LruCache<String, Bitmap>(512) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1
    }
    private val decodeOpts = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.RGB_565
    }
    private val inflight: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val failedAt = ConcurrentHashMap<String, Long>()
    private val executor = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "osm-tiles").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    /** 每次手动清空缓存 +1；在途任务发现代数变化后不再回写文件或内存。 */
    @Volatile private var generation = 0
    @Volatile private var pruned = false
    /** 最近一次 prefetch 期望的瓦片集合：快速缩放/拖动时，队列里已过时的瓦片直接跳过不加载。 */
    @Volatile private var wanted: Set<String> = emptySet()

    // 放在 cacheDir：用户可在系统设置里「清除缓存」一并清掉地图瓦片，
    // 菜单里的「清除地图缓存」也清同一目录。
    private fun cacheRoot(ctx: Context): File = File(ctx.cacheDir, "osm_tiles")

    /** 取已缓存的瓦片；未命中返回 null（由 [prefetch] 负责发起加载）。 */
    fun peek(tile: OsmTile): Bitmap? = mem.get(tile.key)

    /** 内存里是否已有任意瓦片（用于决定是否启用地图纸底色占位）。 */
    fun hasCachedTiles(): Boolean = mem.size() > 0

    /** 当前内存缓存里所有瓦片的坐标快照，按缩放级别升序（供缩放过渡时跨级别兜底绘制）。 */
    fun cachedTiles(): List<OsmTile> {
        val keys = mem.snapshot().keys
        if (keys.isEmpty()) return emptyList()
        val out = ArrayList<OsmTile>(keys.size)
        for (k in keys) {
            val p = k.split('/')
            if (p.size != 3) continue
            val z = p[0].toIntOrNull() ?: continue
            val x = p[1].toIntOrNull() ?: continue
            val y = p[2].toIntOrNull() ?: continue
            out.add(OsmTile(z, x, y))
        }
        out.sortBy { it.z }
        return out
    }

    /**
     * 请求一批可见瓦片。已缓存/加载中/刚失败的会跳过；
     * 每张新瓦片加载成功后都在主线程回调一次 [onLoaded]，用于触发重绘。
     */
    fun prefetch(ctx: Context, tiles: List<OsmTile>, onLoaded: () -> Unit) {
        val app = ctx.applicationContext
        if (!pruned) {
            pruned = true
            val gen = generation
            executor.execute { runCatching { prune(app, gen) } }
        }
        val now = System.currentTimeMillis()
        val gen = generation
        wanted = tiles.mapTo(HashSet()) { it.key }
        for (t in tiles) {
            val k = t.key
            if (mem.get(k) != null) continue
            val failed = failedAt[k]
            if (failed != null && now - failed < RETRY_COOLDOWN_MS) continue
            if (!inflight.add(k)) continue
            executor.execute {
                if (k !in wanted) {
                    inflight.remove(k)
                    return@execute
                }
                val bmp = runCatching { load(app, t, gen) }
                    .onFailure { Log.w(TAG, "load ${t.key} failed", it) }
                    .getOrNull()
                inflight.remove(k)
                if (gen != generation) return@execute
                if (bmp != null) {
                    mem.put(k, bmp)
                    failedAt.remove(k)
                    main.post(onLoaded)
                } else {
                    failedAt[k] = System.currentTimeMillis()
                }
            }
        }
    }

    /** 缓存占用：字节数与瓦片文件数（供菜单显示）。 */
    fun cacheStats(ctx: Context): Pair<Long, Int> {
        val root = cacheRoot(ctx)
        if (!root.exists()) return 0L to 0
        var bytes = 0L
        var count = 0
        root.walkTopDown().forEach { f ->
            if (f.isFile) {
                bytes += f.length()
                if (f.name.endsWith(".png")) count++
            }
        }
        return bytes to count
    }

    /** 手动清除全部地图缓存（内存 + 磁盘）。 */
    fun clearCache(ctx: Context) {
        generation++
        mem.evictAll()
        failedAt.clear()
        val root = cacheRoot(ctx)
        if (root.exists()) root.deleteRecursively()
    }

    private fun prune(ctx: Context, gen: Int) {
        val root = cacheRoot(ctx)
        if (!root.exists()) return
        val files = root.walkTopDown().filter { it.isFile }.toList()
        val now = System.currentTimeMillis()
        for (f in files) {
            if (now - f.lastModified() > MAX_AGE_MS) f.delete()
        }
        val alive = files.filter { it.exists() }.sortedBy { it.lastModified() }
        var total = alive.sumOf { it.length() }
        for (f in alive) {
            if (gen != generation) return
            if (total <= MAX_DISK_BYTES) break
            total -= f.length()
            f.delete()
        }
    }

    private fun load(ctx: Context, t: OsmTile, gen: Int): Bitmap? {
        val dir = File(File(cacheRoot(ctx), t.z.toString()), t.x.toString())
        val file = File(dir, "${t.y}.png")
        if (file.exists()) {
            val cached = BitmapFactory.decodeFile(file.absolutePath, decodeOpts)
            if (cached != null) {
                // 刷新访问时间：常用的瓦片不会因为 30 天到期被清掉
                file.setLastModified(System.currentTimeMillis())
                return cached
            }
            file.delete()
        }

        val conn = (URL("https://tile.openstreetmap.org/${t.z}/${t.x}/${t.y}.png")
            .openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 12_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "image/png,image/*;q=0.8")
        }
        return try {
            val code = conn.responseCode
            if (code != 200) {
                Log.w(TAG, "HTTP $code for ${t.key}")
                return null
            }
            val bytes = conn.inputStream.use { it.readBytes() }
            if (bytes.isEmpty()) return null
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) ?: return null
            if (gen == generation) {
                runCatching {
                    dir.mkdirs()
                    val tmp = File(dir, "${t.y}.png.tmp")
                    tmp.writeBytes(bytes)
                    if (!tmp.renameTo(file)) {
                        file.delete()
                        if (!tmp.renameTo(file)) tmp.delete()
                    }
                }
            }
            bmp
        } catch (e: Exception) {
            Log.w(TAG, "fetch ${t.key} failed", e)
            null
        } finally {
            conn.disconnect()
        }
    }
}
