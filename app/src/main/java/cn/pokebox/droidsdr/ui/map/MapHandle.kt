package cn.pokebox.droidsdr.ui.map

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import cn.pokebox.droidsdr.core.LatLon

/**
 * 底图内核给叠加层暴露的最小能力集。
 *
 * 叠加层（飞机、航迹、距离圈、气泡）全部用 Compose Canvas 画，**不依赖任何地图 SDK**；
 * 它只需要知道"某个经纬度现在在屏幕哪里"，以及地图当前的方位角/缩放。把这个交集
 * 抽成接口后，换底图（高德 / 网格 / 以后别的）只需要再实现一个 [MapContainer]。
 *
 * 坐标约定：接口里的经纬度都是**本底图坐标系**。ADS-B 报文是 WGS-84，高德用的是
 * GCJ-02，转换由各底图自己的 [coords] 负责（见 `MapSurface` 的 `xform` 参数），
 * 叠加层不关心差别。
 */
/**
 * 与后端无关的相机快照：用于切换底图（高德 / OSM / 经纬网格）时保持位置与缩放比例。
 *
 * 坐标统一为 WGS-84；spanKm 是当前视口的纵向地理跨度（公里），bearing 为屏幕上方对应的方位角。
 */
internal data class MapCamera(
    val lat: Double,
    val lon: Double,
    val spanKm: Double,
    val bearing: Float
)

internal interface MapHandle {
    /**
     * 当前投影：把底图坐标系的经纬度映射成屏幕像素。
     *
     * 拿不到时返回 null（地图还在初始化、或动画中的某一帧），叠加层会沿用上一帧。
     */
    fun projector(width: Float, height: Float): LocalProjector?

    /**
     * 相机每变化一次 +1。叠加层与指北针在绘制阶段读它建立重绘依赖 ——
     * 底图拖动/旋转时只重绘，不重组整页。
     */
    val cameraTick: Int

    /** 相机方位角（0 = 正北，顺时针）。底图不支持旋转时恒为 0。 */
    val bearing: Float

    /** 缩放级别，只用来决定"是否显示航司徽章"这类细节，无单位的相对值。 */
    val zoom: Float

    /** 屏幕点 → 底图坐标系经纬度，用于点选飞机。 */
    fun fromScreen(x: Float, y: Float): LatLon?

    /** 当前视口中心，用于"跟随"与初始落点。 */
    fun center(): LatLon?

    /** 把地图转到指定方位角（0 = 正北）。底图不支持旋转时忽略。 */
    fun rotateTo(bearing: Float) = Unit

    /**
     * 把视野移到某个目标（入参是 **WGS-84**，坐标转换由各底图自己做）。
     * [force] = false 时若目标已在视野内就不动，避免点一下列表画面乱跳。
     */
    fun focusOn(lat: Double, lon: Double, force: Boolean = false) = Unit

    /** 取当前相机快照（WGS-84 中心、纵向跨度 km、方位角），供切换底图时保持视角。 */
    fun cameraSnapshot(): MapCamera? = null
}

/**
 * 底图宿主：负责显示地图、处理平移/缩放手势，并在就绪后交出一个 [MapHandle]。
 *
 * 每个地图后端实现一个，签名保持一致，叠加层与页面都不需要知道具体是谁。
 */
internal typealias MapContainer = @Composable (
    modifier: Modifier,
    initialCenter: LatLon?,
    initialZoom: Float,
    initialCamera: MapCamera?,
    onTap: (x: Float, y: Float) -> Unit,
    onBearing: (Float) -> Unit,
    onReady: (MapHandle) -> Unit
) -> Unit
