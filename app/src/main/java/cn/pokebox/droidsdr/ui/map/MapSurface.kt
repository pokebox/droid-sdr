package cn.pokebox.droidsdr.ui.map

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import cn.pokebox.droidsdr.MapRuntime
import cn.pokebox.droidsdr.core.AdsbState
import cn.pokebox.droidsdr.core.LatLon
import cn.pokebox.droidsdr.core.i18n.tr
import kotlin.math.cos
import kotlin.math.ln

/** ADS-B 飞机地图可选的底图。 */
enum class BasemapMode(val labelKey: String) {
    /** 高德 3D（仅完整版提供） */
    AMAP("高德地图"),
    /** OpenStreetMap 在线瓦片，离线自动回落经纬网格 */
    OSM("OpenStreetMap"),
    /** 纯离线自绘经纬网格 */
    GRID("经纬网格");

    val displayLabel: String get() = tr(labelKey)
}

/** 底图选择持久化：记在应用同一份 SharedPreferences 中，重启后保留。 */
internal object BasemapPrefs {
    private const val FILE = "sdrpp_native"
    private const val KEY = "map_basemap"

    fun load(ctx: Context, available: List<BasemapMode>): BasemapMode {
        val saved = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY, null)
        return available.firstOrNull { it.name == saved } ?: MapRuntime.defaultBasemap
    }

    fun save(ctx: Context, mode: BasemapMode) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putString(KEY, mode.name).apply()
    }
}

/**
 * 地图底图分发：按 [basemap] 选择高德 3D（完整版）、OpenStreetMap 在线瓦片或离线经纬网格。
 *
 * 叠加层（飞机、航迹、距离圈等）由 [MapSurfaceCore] 统一绘制，三种底图只影响底图本身。
 */
@Composable
internal fun MapSurface(
    adsb: AdsbState,
    me: LatLon?,
    selectedIcao: String?,
    onPick: (String?) -> Unit,
    basemap: BasemapMode,
    modifier: Modifier = Modifier,
    followHeading: Boolean = false,
    imperial: Boolean = false,
    onBearingChange: (Float) -> Unit = {},
    labelExclusions: List<Rect> = emptyList(),
    onHandle: (MapHandle?) -> Unit = {},
    coverage: RadarCoverage? = null,
    initialCamera: MapCamera? = null
) {
    if (basemap == BasemapMode.AMAP && MapRuntime.supportsAmap) {
        MapRuntime.AmapSurface(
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
    } else {
        CustomMapSurface(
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
            initialCamera = initialCamera,
            // 状态异常（例如完整版存档选了 AMAP 但当前不是完整版）时回退到 OSM
            osmEnabled = basemap != BasemapMode.GRID
        )
    }
}

/**
 * 由视口纵向地理跨度（km）反推 Web Mercator 缩放级别（与高德 zoom 同一套墨卡托尺度）。
 *
 * 以 256px 瓦片、赤道每像素 156543.03392 m 为基准，按纬度余弦与屏幕像素高度换算；
 * 调用方再夹到底图支持的缩放范围（高德 3~20，网格由 spanKm 的 2~2000 km 夹取）。
 */
internal fun zoomForSpanKm(spanKm: Double, lat: Double, heightPx: Int): Float {
    val h = heightPx.coerceAtLeast(1)
    val mpp = spanKm * 1000.0 / h
    val latRad = Math.toRadians(lat.coerceIn(-85.0, 85.0))
    val equatorMpp = 156543.03392 * cos(latRad).coerceAtLeast(0.01)
    return (ln(equatorMpp / mpp.coerceAtLeast(0.001)) / ln(2.0)).toFloat()
}

/** 两点间大圆距离（km），用于把高德投影的实际屏幕跨度换算成地理跨度。 */
internal fun latLngDistanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val r = 6371.0088
    val p1 = Math.toRadians(lat1)
    val p2 = Math.toRadians(lat2)
    val dp = p2 - p1
    val dl = Math.toRadians(lon2 - lon1)
    val a = kotlin.math.sin(dp / 2).let { it * it } +
        kotlin.math.cos(p1) * kotlin.math.cos(p2) * kotlin.math.sin(dl / 2).let { it * it }
    return 2 * r * kotlin.math.asin(kotlin.math.sqrt(a.coerceIn(0.0, 1.0)))
}
