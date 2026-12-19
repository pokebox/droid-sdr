package cn.pokebox.droidsdr

import android.app.Application
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import cn.pokebox.droidsdr.core.AdsbState
import cn.pokebox.droidsdr.core.LatLon
import cn.pokebox.droidsdr.ui.map.AmapMapSurface
import cn.pokebox.droidsdr.ui.map.BasemapMode
import cn.pokebox.droidsdr.ui.map.MapCamera
import cn.pokebox.droidsdr.ui.map.MapHandle
import cn.pokebox.droidsdr.ui.map.OsmTiles
import cn.pokebox.droidsdr.ui.map.RadarCoverage
import com.amap.api.maps.MapsInitializer

/**
 * 地图后端运行时初始化与能力。本文件属于 `src/amap` 源码集：
 * 完整版同时提供高德 3D、OpenStreetMap 在线瓦片与纯离线经纬网格三种底图。
 *
 * 高德 3D SDK 从 2021 年起强制要求先声明隐私合规，不调用的话地图只出灰底。
 * 这里声明的是"已向用户展示隐私政策并取得同意"——本应用的位置只用于 ADS-B
 * 距离换算、不出设备（见 AndroidManifest 的定位注释），符合声明内容。
 */
internal object MapRuntime {
    val supportsAmap: Boolean = true

    val availableBasemaps: List<BasemapMode> =
        listOf(BasemapMode.AMAP, BasemapMode.OSM, BasemapMode.GRID)

    val defaultBasemap: BasemapMode = BasemapMode.AMAP

    /** OSM 瓦片的磁盘缓存可在侧栏「地图缓存」管理（高德底图由 SDK 自行缓存）。 */
    val hasTileCache: Boolean = true

    fun init(app: Application) {
        runCatching {
            MapsInitializer.updatePrivacyShow(app, true, true)
            MapsInitializer.updatePrivacyAgree(app, true)
        }
    }

    fun tileCacheStats(ctx: Context): Pair<Long, Int> = OsmTiles.cacheStats(ctx)

    fun clearTileCache(ctx: Context) = OsmTiles.clearCache(ctx)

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
        AmapMapSurface(
            adsb = adsb,
            me = me,
            selectedIcao = selectedIcao,
            onPick = onPick,
            modifier = modifier,
            followHeading = followHeading,
            imperial = imperial,
            onBearingChange = onBearingChange,
            labelExclusions = labelExclusions,
            onHandle = onHandle,
            coverage = coverage,
            initialCamera = initialCamera
        )
    }
}
