package cn.pokebox.droidsdr.ui.map

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import cn.pokebox.droidsdr.core.AdsbState
import cn.pokebox.droidsdr.core.ChinaCoord
import cn.pokebox.droidsdr.core.LatLon
import cn.pokebox.droidsdr.ui.panel.AmapContainer
import com.amap.api.maps.AMap
import com.amap.api.maps.CameraUpdateFactory
import com.amap.api.maps.model.CameraPosition
import com.amap.api.maps.model.LatLng
import android.graphics.Point

/**
 * 高德底图后端。
 *
 * 只做三件事：托管 MapView、把高德投影包成 [LocalProjector]、把 WGS-84 转成 GCJ-02。
 * 飞机/航迹/距离圈等叠加物由 [MapSurfaceCore] 用 Compose 画，与网格版共用同一份代码。
 */
@Composable
internal fun MapSurface(
    adsb: AdsbState,
    me: LatLon?,
    selectedIcao: String?,
    onPick: (String?) -> Unit,
    modifier: Modifier = Modifier,
    followHeading: Boolean = false,
    imperial: Boolean = false,
    onBearingChange: (Float) -> Unit = {},
    labelExclusions: List<Rect> = emptyList(),
    onHandle: (MapHandle?) -> Unit = {},
    coverage: RadarCoverage? = null
) {
    MapSurfaceCore(
        container = AmapMapContainer,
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
        // 高德底图是 GCJ-02，叠加层的坐标必须先转过去
        xform = { la, lo -> ChinaCoord.wgs84ToGcj02(la, lo).let { LatLon(it.lat, it.lon) } }
    )
}

private val AmapMapContainer: MapContainer = { modifier, initialCenter, initialZoom, onTap, onBearing, onReady ->
    AmapContainer(
        modifier = modifier,
        initialCenter = initialCenter,
        initialZoom = initialZoom,
        onMapTap = onTap,
        onMapReady = { map -> onReady(AmapHandle(map, onBearing)) }
    )
}

/** 把高德 MapView 包成底图无关的 [MapHandle]。 */
private class AmapHandle(
    private val map: AMap,
    private val onBearingChange: (Float) -> Unit
) : MapHandle {

    /** 相机每变一次 +1。Compose 读它建立重绘依赖，拖动/旋转时无需重组。 */
    private var tick by mutableIntStateOf(0)
    override val cameraTick: Int get() = tick

    init {
        // 手势旋转 / 拖动 / 缩放都走这两个回调：不注册的话叠加层不会重绘，
        // 指北针也会冻在初始角度。
        map.setOnCameraChangeListener(object : AMap.OnCameraChangeListener {
            override fun onCameraChange(position: CameraPosition?) {
                tick++
                position?.let { onBearingChange(it.bearing) }
            }

            override fun onCameraChangeFinish(position: CameraPosition?) {
                tick++
                position?.let { onBearingChange(it.bearing) }
            }
        })
    }


    override fun projector(width: Float, height: Float): LocalProjector? {
        if (width < 2f || height < 2f) return null
        val proj = runCatching { map.projection }.getOrNull() ?: return null
        val cx = width / 2f
        val cy = height / 2f

        fun at(x: Float, y: Float): LatLng? = runCatching {
            proj.fromScreenLocation(Point(x.toInt(), y.toInt()))
        }.getOrNull()

        val c = at(cx, cy) ?: return null
        val right = at(cx + 100f, cy) ?: return null
        val down = at(cx, cy + 100f) ?: return null

        val m = solveAffine(
            right.longitude - c.longitude, right.latitude - c.latitude,
            down.longitude - c.longitude, down.latitude - c.latitude
        ) ?: return null

        return LocalProjector(
            lat0 = c.latitude,
            lon0 = c.longitude,
            x0 = cx,
            y0 = cy,
            m11 = m[0], m12 = m[1], m21 = m[2], m22 = m[3]
        )
    }

    override val bearing: Float
        get() = runCatching { map.cameraPosition.bearing }.getOrDefault(0f)

    override val zoom: Float
        get() = runCatching { map.cameraPosition.zoom }.getOrDefault(0f)

    override fun fromScreen(x: Float, y: Float): LatLon? = runCatching {
        map.projection.fromScreenLocation(Point(x.toInt(), y.toInt()))
    }.getOrNull()?.let { LatLon(it.latitude, it.longitude) }

    override fun center(): LatLon? = runCatching {
        map.cameraPosition.target?.let { LatLon(it.latitude, it.longitude) }
    }.getOrNull()

    override fun focusOn(lat: Double, lon: Double, force: Boolean) {
        val g = ChinaCoord.wgs84ToGcj02(lat, lon)
        val target = LatLng(g.lat, g.lon)
        val cam = runCatching { map.cameraPosition }.getOrNull()
        if (!force) {
            val vr = runCatching { map.projection.visibleRegion }.getOrNull()
            if (vr != null && vr.latLngBounds.contains(target)) return
        }
        // 必须显式带上当前 bearing —— newLatLngZoom 会把旋转重置成 0，
        // 用户转过地图后点一下列表，画面会突然弹回北向上
        runCatching {
            map.animateCamera(
                CameraUpdateFactory.newCameraPosition(
                    CameraPosition.Builder()
                        .target(target)
                        .zoom(cam?.zoom ?: 14f)
                        .bearing(cam?.bearing ?: 0f)
                        .tilt(0f)
                        .build()
                )
            )
        }
    }

    override fun rotateTo(bearing: Float) {
        val cam = runCatching { map.cameraPosition }.getOrNull() ?: return
        // zoom<=0 说明拿到的是未初始化的相机，照它下发会把地图缩到最小级别
        if (cam.zoom <= 0f) return
        runCatching {
            map.moveCamera(
                CameraUpdateFactory.newCameraPosition(
                    CameraPosition.Builder(cam).bearing(bearing).build()
                )
            )
        }
    }
}
