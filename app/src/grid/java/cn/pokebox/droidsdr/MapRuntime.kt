package cn.pokebox.droidsdr

import android.app.Application
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import cn.pokebox.droidsdr.core.AdsbState
import cn.pokebox.droidsdr.core.LatLon
import cn.pokebox.droidsdr.ui.map.BasemapMode
import cn.pokebox.droidsdr.ui.map.MapCamera
import cn.pokebox.droidsdr.ui.map.MapHandle
import cn.pokebox.droidsdr.ui.map.OsmTiles
import cn.pokebox.droidsdr.ui.map.RadarCoverage

/**
 * 地图后端能力。本文件属于 `src/grid` 源码集：开源版，支持
 * OpenStreetMap 在线瓦片与纯离线经纬网格，不带高德 SDK。
 */
internal object MapRuntime {
    val supportsAmap: Boolean = false

    val availableBasemaps: List<BasemapMode> = listOf(BasemapMode.OSM, BasemapMode.GRID)

    val defaultBasemap: BasemapMode = BasemapMode.OSM

    /** OSM 瓦片的磁盘缓存可在侧栏「地图缓存」管理。 */
    val hasTileCache: Boolean = true

    fun init(app: Application) {
        // OSM 瓦片按需加载，无需 SDK 初始化
    }

    fun tileCacheStats(ctx: Context): Pair<Long, Int> = OsmTiles.cacheStats(ctx)

    fun clearTileCache(ctx: Context) = OsmTiles.clearCache(ctx)

    /** 开源版没有高德底图；保留同名入口让主源码集的底图分发逻辑可以统一编译。 */
    @Composable
    fun AmapSurface(
        adsb: AdsbState,
        me: LatLon?,
        selectedIcao: String?,
        onPick: (String?) -> Unit,
        modifier: Modifier,
        followHeading: Boolean,
        imperial: Boolean,
        onBearingChange: (Float) -> Unit,
        labelExclusions: List<Rect>,
        onHandle: (MapHandle?) -> Unit,
        coverage: RadarCoverage?,
        initialCamera: MapCamera?
    ) {
        // 不参与实际绘制：MapSurface 只在 supportsAmap 为 true 时调用这里
    }
}
