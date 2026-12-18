package cn.pokebox.droidsdr

import android.app.Application
import android.content.Context
import cn.pokebox.droidsdr.ui.map.OsmTiles

/**
 * 地图后端的运行时能力。本文件属于 `src/grid` 源码集（免费 OSM 瓦片 + 离线网格，
 * 无第三方地图 SDK）。
 */
internal object MapRuntime {
    /** 是否提供可管理的磁盘地图瓦片缓存（仅 -PosmMap 的 OpenStreetMap 版开启）。 */
    val hasTileCache: Boolean = BuildConfig.OSM_MAP_ENABLED

    fun init(app: Application) {
        // OSM 瓦片按需加载，无需 SDK 初始化
    }

    fun tileCacheStats(ctx: Context): Pair<Long, Int> =
        if (BuildConfig.OSM_MAP_ENABLED) OsmTiles.cacheStats(ctx) else 0L to 0

    fun clearTileCache(ctx: Context) {
        if (BuildConfig.OSM_MAP_ENABLED) OsmTiles.clearCache(ctx)
    }
}
