package cn.pokebox.droidsdr.ui.map

import android.graphics.Matrix
import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateRotation
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.pokebox.droidsdr.core.AdsbState
import cn.pokebox.droidsdr.core.LatLon
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sinh
import kotlin.math.sin
import kotlin.math.tan

/**
 * 免费底图后端：在线 OpenStreetMap 瓦片 + 离线自绘经纬网格，零第三方依赖、无需 Key。
 *
 * 瓦片按当前视野和缩放级别从 [OsmTiles] 取；网络不可用或瓦片未加载时，下方的自绘
 * 经纬网格自动作为兜底底图显示。只负责底图、手势与投影；飞机/航迹/距离圈等叠加物
 * 由 [MapSurfaceCore] 统一绘制，所以这一版和高德版的叠加层、控件、交互完全一致。
 *
 * 坐标：ADS-B 与底图都在 WGS-84，[xform] 传恒等。
 */
@Composable
internal fun CustomMapSurface(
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
    coverage: RadarCoverage? = null,
    /** true：优先显示 OSM 在线瓦片（离线自动回落网格）；false：纯离线经纬网格。 */
    osmEnabled: Boolean = true,
    /** 从高德等其它底图切过来时带入的视角；网格内部 OSM/GRID 互切时由本容器自身状态保持。 */
    initialCamera: MapCamera? = null
) {
    MapSurfaceCore(
        container = customMapContainer(osmEnabled, initialCamera),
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
        // 网格底图与 ADS-B 同为 WGS-84，不需要坐标转换
    )
}

/** 视野高度对应的公里数上限/下限，对应"一屏 2000 km ~ 2 km"。 */
private const val SPAN_MAX_KM = 2000.0
private const val SPAN_MIN_KM = 2.0
private const val KM_PER_DEG = 111.32

/**
 * 网格底图宿主：管理相机（中心/跨度/方位），把经纬度投影到屏幕。
 *
 * 手势自己处理（拖动平移、双指缩放），不消费点击 —— 点选由上层按投影换算，
 * 与高德版走同一条路径（`MapHandle.fromScreen` → 最近目标）。
 */
private fun customMapContainer(osmEnabled: Boolean, initialCamera: MapCamera?): MapContainer =
    { modifier, initialCenter, _, cameraIn, onTap, onBearing, onReady ->
    val c = SdrTheme.colors
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val ctx = LocalContext.current
    // 下拉框切换底图时可能会重组出新的 lambda；用状态读最新值，保证 remember 状态不丢
    val osmOn by rememberUpdatedState(osmEnabled)
    // 手势协程只启动一次，回调必须用 rememberUpdatedState 取最新值：
    // 否则闭包里会一直持有打开地图那一刻的 onTap（以及那一刻的飞机列表），新出现的飞机点不中。
    val latestOnTap by rememberUpdatedState(onTap)
    val latestOnBearing by rememberUpdatedState(onBearing)
    // 瓦片加载完成后 +1，Canvas 读取它建立重绘依赖
    var tileTick by remember { mutableIntStateOf(0) }
    // OSM 署名文字只排版一次：绘制每帧都 measure 一次文本在拖动时是白白的主线程开销
    val osmAttribution = remember(textMeasurer) {
        textMeasurer.measure(
            "© OpenStreetMap contributors",
            TextStyle(fontSize = 8.sp, color = Color(0xCC1A1A1A))
        )
    }

    // 相机状态。切换底图带入的快照优先；否则用定位 / 第一个有位置的目标 / 默认点。
    // spanKm 在这里先夹到本底图支持的范围（2~2000 km）：从高德最大级别切过来时
    // 相当于按网格版支持的最大缩放显示。
    val initCam = cameraIn ?: initialCamera
    var centerLat by remember {
        mutableDoubleStateOf(initCam?.lat ?: initialCenter?.lat ?: 22.6)
    }
    var centerLon by remember {
        mutableDoubleStateOf(initCam?.lon ?: initialCenter?.lon ?: 113.8)
    }
    var spanKm by remember {
        mutableDoubleStateOf((initCam?.spanKm ?: 60.0).coerceIn(SPAN_MIN_KM, SPAN_MAX_KM))
    }
    var bearing by remember { mutableFloatStateOf(initCam?.bearing ?: 0f) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    var tick by remember { mutableStateOf(0) }

    val handle = remember {
        GridHandle(
            centerLat = { centerLat },
            centerLon = { centerLon },
            spanKm = { spanKm },
            bearingOf = { bearing },
            tickOf = { tick },
            onBearingChange = onBearing,
            sizePx = { size },
            setCenter = { la, lo -> centerLat = la; centerLon = lo; tick++ },
            setBearing = { bearing = it; tick++ },
            zoomOut = { spanKm = (spanKm / 1.6).coerceIn(SPAN_MIN_KM, SPAN_MAX_KM); tick++ }
        )
    }

    androidx.compose.runtime.LaunchedEffect(Unit) {
        onReady(handle)
        if (bearing != 0f) onBearing(bearing)
    }

    // 相机/尺寸变化后，按当前视野请求需要的 OSM 瓦片（未联网时自动只显示网格底图）。
    // 拖动/缩放时每帧都会触发 tick，这里等视野停稳 120 ms 再请求：
    // 否则每一帧都会重写 wanted、把加载线程耗在马上过时的瓦片上。
    androidx.compose.runtime.LaunchedEffect(tick, size, osmOn) {
        if (!osmOn) return@LaunchedEffect
        if (size.width < 2 || size.height < 2) return@LaunchedEffect
        kotlinx.coroutines.delay(120)
        val w = size.width.toFloat()
        val h = size.height.toFloat()
        val projector = handle.projector(w, h) ?: return@LaunchedEffect
        val z = osmZoomFor(spanKm, centerLat, h)
        OsmTiles.prefetch(ctx, visibleOsmTiles(projector, w, h, z)) { tileTick++ }
    }

    Box(
        modifier = modifier
            .onSizeChanged { size = it }
            // 单手势循环同时处理「轻点拾取飞机」和「拖动/缩放/旋转」。
            // 不能把 detectTapGestures 与 detectTransformGestures 叠在两个 pointerInput 里：
            // 前者会消费 down 事件，导致后者和点击识别互相抢占，表现为时灵时不灵。
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    var dragging = false
                    var pointerCount = 1
                    val touchSlop = viewConfiguration.touchSlop
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        if (!dragging) {
                            val moved = (pressed.first().position - down.position).getDistance()
                            if (pressed.size > 1 || moved > touchSlop) dragging = true
                        }
                        if (!dragging) continue

                        // 手指数量变化的那一帧（第二指刚落下 / 抬起）不参与变换：
                        // 此时质心定义突然变化，直接算 pan/zoom 会把画面跳一下。
                        if (pressed.size != pointerCount) {
                            pointerCount = pressed.size
                            event.changes.forEach { it.consume() }
                            continue
                        }

                        val zoom = event.calculateZoom()
                        val rotation = event.calculateRotation()
                        val prevCentroid = event.calculateCentroid(useCurrent = false)
                        val curCentroid = event.calculateCentroid(useCurrent = true)
                        val w = size.width.toFloat()
                        val h = size.height.toFloat()
                        val cx = w / 2f
                        val cy = h / 2f

                        // 记录变换前「手指中点」下方的地理点；缩放/旋转/平移后要让这个点
                        // 仍然落在当前两指中点下 —— 双指缩放才是围绕两指之间，而不是屏幕中心。
                        val oldProj = handle.projector(w, h)
                        val validCentroid = prevCentroid.x.isFinite() && prevCentroid.y.isFinite() &&
                            curCentroid.x.isFinite() && curCentroid.y.isFinite()
                        val anchor = if (oldProj != null && validCentroid) {
                            oldProj.toGeo(prevCentroid.x, prevCentroid.y)
                        } else null

                        if (zoom != 1f) {
                            spanKm = (spanKm / zoom).coerceIn(SPAN_MIN_KM, SPAN_MAX_KM)
                        }
                        // 双指旋转：和高德版一样，转的是地图方位角，指北针跟着走。
                        // 取负号：gesture 的 rotation 在屏幕坐标系（y 向下）里顺时针为正，
                        // 而 bearing 是"屏幕上方对应的地理方位" —— 地图顺时针转，bearing 变小。
                        if (rotation != 0f) {
                            bearing = (bearing - rotation + 360f) % 360f
                            latestOnBearing(bearing)
                        }

                        if (anchor != null) {
                            // 用新的跨度/方位角重新投影：锚点当前落在 pA，要把锚点挪到
                            // 当前两指中点 curCentroid，只需把中心反向平移 (pA - curCentroid)
                            val newProj = handle.projector(w, h)
                            if (newProj != null) {
                                val pA = newProj.toScreen(anchor.lat, anchor.lon)
                                val nc = newProj.toGeo(
                                    cx + (pA.x - curCentroid.x),
                                    cy + (pA.y - curCentroid.y)
                                )
                                if (nc != null) {
                                    centerLat = nc.lat
                                    centerLon = nc.lon
                                }
                            }
                        } else if (oldProj != null) {
                            // 兜底：质心不可用时退化为按 pan 平移屏幕中心
                            val pan = event.calculatePan()
                            if (pan.x != 0f || pan.y != 0f) {
                                val before = oldProj.toGeo(cx, cy)
                                val after = oldProj.toGeo(cx - pan.x, cy - pan.y)
                                if (before != null && after != null) {
                                    centerLat += after.lat - before.lat
                                    centerLon += after.lon - before.lon
                                }
                            }
                        }
                        tick++
                        event.changes.forEach { it.consume() }
                    }
                    // 全程未超过滑动阈值、也没有第二根手指：当作轻点，交给上层拾取飞机
                    if (!dragging) {
                        latestOnTap(down.position.x, down.position.y)
                    }
                }
            }
    ) {
        // Canvas 默认不裁剪绘制内容：OSM 瓦片按透视矩阵绘制，会溢出地图区域盖住标题栏与底部列表，
        // 必须显式裁剪到地图视口内。
        Canvas(modifier = Modifier.fillMaxSize().clipToBounds()) {
            tick // 相机变化时重绘
            tileTick // 新瓦片到达时重绘
            val w = this.size.width
            val h = this.size.height
            val projector = handle.projector(w, h)
            // 在线瓦片能画出内容时不再画经纬网格（省掉每帧的网格线 + 文字测量）；
            // 纯离线网格模式或瓦片完全不可用时才用网格兜底。
            val osmDrew = if (osmOn && projector != null && w >= 2f && h >= 2f) {
                val z = osmZoomFor(spanKm, centerLat, h)
                drawOsmTiles(
                    projector = projector,
                    width = w,
                    height = h,
                    z = z,
                    tiles = visibleOsmTiles(projector, w, h, z)
                )
            } else false
            if (!osmDrew) {
                drawGrid(
                    projector = projector,
                    width = w,
                    height = h,
                    lineColor = c.borderSubtle,
                    labelStyle = TextStyle(fontSize = 9.sp, color = c.textHint),
                    textMeasurer = textMeasurer,
                    minLabelGapPx = with(density) { 64.dp.toPx() }
                )
            } else {
                // OSM 使用条款要求：显示 OSM 瓦片时须可见署名
                drawOsmAttribution(osmAttribution)
            }
        }
    }
}

/** 网格版的控制句柄：相机就是几个状态量，投影直接算矩阵。 */
private class GridHandle(
    private val centerLat: () -> Double,
    private val centerLon: () -> Double,
    private val spanKm: () -> Double,
    private val bearingOf: () -> Float,
    private val tickOf: () -> Int,
    private val onBearingChange: (Float) -> Unit,
    private val sizePx: () -> IntSize,
    private val setCenter: (Double, Double) -> Unit,
    private val setBearing: (Float) -> Unit,
    private val zoomOut: () -> Unit
) : MapHandle {

    override fun projector(width: Float, height: Float): LocalProjector? {
        if (width < 2f || height < 2f) return null
        val cosLat = cos(Math.toRadians(centerLat())).coerceAtLeast(0.05)
        // 每度纬度在屏幕上的像素（北向上时）
        val pxPerDegLat = height / (spanKm() / KM_PER_DEG)
        val ax = pxPerDegLat * cosLat   // 每度经度 → 像素（东西向）
        val ay = -pxPerDegLat           // 每度纬度 → 像素（南北向，北为负 y）
        val th = Math.toRadians(bearingOf().toDouble())
        val cosT = cos(th)
        val sinT = sin(th)
        // 屏幕 = R(-bearing) · (ax·dLon, ay·dLat)
        return LocalProjector(
            lat0 = centerLat(),
            lon0 = centerLon(),
            x0 = width / 2f,
            y0 = height / 2f,
            m11 = ax * cosT,
            m12 = ay * sinT,
            m21 = -ax * sinT,
            m22 = ay * cosT
        )
    }

    override val cameraTick: Int get() = tickOf()

    override val bearing: Float get() = bearingOf()

    override val zoom: Float
        // 跨度和高德 zoom 粗略对齐：一屏 60 km ≈ zoom 11，用于"街区级才显示航司徽章"
        get() = (16.0 - ln(2000.0 / spanKm().coerceAtLeast(0.5)) / ln(2.0)).toFloat()

    override fun fromScreen(x: Float, y: Float): LatLon? =
        projector(sizePx().width.toFloat(), sizePx().height.toFloat())?.toGeo(x, y)

    override fun center(): LatLon = LatLon(centerLat(), centerLon())

    override fun rotateTo(bearing: Float) {
        setBearing(bearing)
        // 指北针靠这个回调跟着转：不通知的话网格版旋转后针还是直的
        onBearingChange(bearing)
    }

    override fun focusOn(lat: Double, lon: Double, force: Boolean) {
        setCenter(lat, lon)
    }

    override fun cameraSnapshot(): MapCamera =
        MapCamera(centerLat(), centerLon(), spanKm(), bearingOf())
}

/**
 * 画经纬网格：间隔按"整 1/2/5×10ⁿ 度"取，保证缩放时标签不会挤成一团。
 *
 * [minLabelGapPx] 控制标签密度：间隔太密时自动升到下一档。
 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawGrid(
    projector: LocalProjector?,
    width: Float,
    height: Float,
    lineColor: Color,
    labelStyle: TextStyle,
    textMeasurer: TextMeasurer,
    minLabelGapPx: Float
) {
    if (projector == null) return

    // 屏幕上 [minLabelGapPx] 对应的经度跨度，用来挑一个不会让标签挤在一起的间隔
    val degPer100px = abs(100.0 / projector.lonPxPerDeg().coerceAtLeast(1e-9f))
    val step = niceStep(degPer100px * (minLabelGapPx / 100.0))

    // 可见范围取**四个角**的并集：地图旋转后，只有对角两角的范围盖不住整屏
    val corners = listOf(
        projector.toGeo(0f, 0f),
        projector.toGeo(width, 0f),
        projector.toGeo(0f, height),
        projector.toGeo(width, height)
    ).filterNotNull()
    if (corners.isEmpty()) return
    val latMin = corners.minOf { it.lat }
    val latMax = corners.maxOf { it.lat }
    val lonMin = corners.minOf { it.lon }
    val lonMax = corners.maxOf { it.lon }

    val latLo = latMin - step
    val latHi = latMax + step
    val lonLo = lonMin - step
    val lonHi = lonMax + step

    val inset = 14f
    val clip = Rect(inset, inset, width - inset, height - inset)

    var lon = Math.floor(lonMin / step) * step
    while (lon <= lonMax + step) {
        val a = projector.toScreen(latLo, lon)
        val b = projector.toScreen(latHi, lon)
        drawLine(lineColor, a, b, 0.8f)
        drawLabelAlong(a, b, clip, formatLon(lon), labelStyle, textMeasurer)
        lon += step
    }

    var lat = Math.floor(latMin / step) * step
    while (lat <= latMax + step) {
        val a = projector.toScreen(lat, lonLo)
        val b = projector.toScreen(lat, lonHi)
        drawLine(lineColor, a, b, 0.8f)
        drawLabelAlong(a, b, clip, formatLat(lat), labelStyle, textMeasurer)
        lat += step
    }
}

/**
 * 把刻度标签画在网格线上，并**顺着线的方向旋转**。
 *
 * 为什么不再用"顶部固定 y + 水平文字"：地图一旦旋转 90°，经线变成水平、
 * 纬线变成竖直，所有标签都堆到同一条边上，顺序全乱。让标签跟着线走，
 * 任何角度下都只有"贴着线的一条"文字，方向与线一致。
 */
private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawLabelAlong(
    a: Offset,
    b: Offset,
    clip: Rect,
    text: String,
    style: TextStyle,
    textMeasurer: TextMeasurer
) {
    val seg = clipSegment(a, b, clip) ?: return
    val (p0, p1) = seg
    val laid = textMeasurer.measure(text, style)

    // 文字沿线的方向排：角度取线的方向，超过 ±90° 时翻 180°，避免读起来是倒的
    var deg = Math.toDegrees(kotlin.math.atan2((p1.y - p0.y).toDouble(), (p1.x - p0.x).toDouble())).toFloat()
    if (deg > 90f) deg -= 180f
    if (deg < -90f) deg += 180f

    // 沿线段找落点：文字是**沿着线**排的，所以只要中心离线段起点超过半个字宽，
    // 整段文字就落在可视区内，不会被屏幕边缘切掉。
    val segLen = kotlin.math.hypot((p1.x - p0.x).toDouble(), (p1.y - p0.y).toDouble()).toFloat()
    val along = laid.size.width / 2f + 10f
    val t = if (segLen > 1f) (along / segLen).coerceIn(0.02f, 0.5f) else 0.12f
    val center = Offset(p0.x + (p1.x - p0.x) * t, p0.y + (p1.y - p0.y) * t)

    withTransform({ rotate(degrees = deg, pivot = center) }) {
        drawText(
            laid,
            topLeft = Offset(center.x - laid.size.width / 2f, center.y - laid.size.height / 2f)
        )
    }
}

/**
 * 线段与矩形的相交段（Liang–Barsky）。完全在外返回 null。
 *
 * 网格线是按"超出屏幕一格"的端点画的，标签只需要落在可见的那一段上。
 */
private fun clipSegment(a: Offset, b: Offset, r: Rect): Pair<Offset, Offset>? {
    var t0 = 0f
    var t1 = 1f
    val dx = b.x - a.x
    val dy = b.y - a.y

    fun edge(p: Float, q: Float): Boolean {
        if (p == 0f) return q >= 0f
        val t = q / p
        if (p < 0f) {
            if (t > t1) return false
            if (t > t0) t0 = t
        } else {
            if (t < t0) return false
            if (t < t1) t1 = t
        }
        return true
    }

    if (!edge(-dx, a.x - r.left)) return null
    if (!edge(dx, r.right - a.x)) return null
    if (!edge(-dy, a.y - r.top)) return null
    if (!edge(dy, r.bottom - a.y)) return null
    if (t0 > t1) return null

    return Offset(a.x + dx * t0, a.y + dy * t0) to Offset(a.x + dx * t1, a.y + dy * t1)
}

/** 取 1/2/5×10ⁿ 里第一个不小于 [v] 的值。 */
private fun niceStep(v: Double): Double {
    if (v <= 0) return 1.0
    val exp = Math.floor(Math.log10(v))
    val base = 10.0.pow(exp)
    val n = v / base
    return when {
        n <= 1 -> base
        n <= 2 -> 2 * base
        n <= 5 -> 5 * base
        else -> 10 * base
    }
}

private fun formatLat(lat: Double): String =
    "%.2f°%s".format(abs(lat), if (lat >= 0) "N" else "S")

private fun formatLon(lon: Double): String =
    "%.2f°%s".format(abs(lon), if (lon >= 0) "E" else "W")

// ---- OpenStreetMap 栅格底图 -------------------------------------------------

private const val OSM_TILE_PX = 256f
private const val OSM_MIN_ZOOM = 2
private const val OSM_MAX_ZOOM = 19
private const val OSM_MAX_LAT = 85.05112878

/** 按当前屏幕跨度选择最接近的 OSM 瓦片级别（Web Mercator 256px 瓦片）。 */
private fun osmZoomFor(spanKm: Double, centerLat: Double, heightPx: Float): Int {
    if (heightPx < 2f) return 12
    val metersPerPx = spanKm * 1000.0 / heightPx
    val latRad = Math.toRadians(centerLat.coerceIn(-OSM_MAX_LAT, OSM_MAX_LAT))
    val worldMeters = 40075016.686 * cos(latRad).coerceAtLeast(0.01)
    val z = ln(worldMeters / (OSM_TILE_PX * metersPerPx.coerceAtLeast(0.01))) / ln(2.0)
    return Math.round(z).toInt().coerceIn(OSM_MIN_ZOOM, OSM_MAX_ZOOM)
}

/** 当前视野（含旋转后四角）覆盖到的瓦片集合；超出防护上限时返回空，退回网格。 */
private fun visibleOsmTiles(
    projector: LocalProjector,
    width: Float,
    height: Float,
    z: Int
): List<OsmTile> {
    val corners = listOf(
        projector.toGeo(0f, 0f),
        projector.toGeo(width, 0f),
        projector.toGeo(0f, height),
        projector.toGeo(width, height)
    ).filterNotNull()
    if (corners.isEmpty()) return emptyList()
    val latMin = corners.minOf { it.lat }.coerceIn(-OSM_MAX_LAT, OSM_MAX_LAT)
    val latMax = corners.maxOf { it.lat }.coerceIn(-OSM_MAX_LAT, OSM_MAX_LAT)
    val lonMin = corners.minOf { it.lon }
    val lonMax = corners.maxOf { it.lon }
    val n = 1 shl z

    fun tileX(lon: Double): Int = floor((lon + 180.0) / 360.0 * n).toInt()
    fun tileY(lat: Double): Int {
        val rad = Math.toRadians(lat)
        val y = (1.0 - ln(tan(rad) + 1.0 / cos(rad)) / PI) / 2.0 * n
        return floor(y).toInt()
    }

    val x0 = tileX(lonMin) - 1
    val x1 = tileX(lonMax) + 1
    val y0 = (tileY(latMax) - 1).coerceIn(0, n - 1)
    val y1 = (tileY(latMin) + 1).coerceIn(0, n - 1)
    if (y0 > y1) return emptyList()
    // 极端视野（旋转 + 低级别）下限制单次请求量，避免一次性打爆瓦片服务器
    if ((x1 - x0 + 1).toLong() * (y1 - y0 + 1).toLong() > 4096L) return emptyList()

    val out = ArrayList<OsmTile>((x1 - x0 + 1) * (y1 - y0 + 1))
    for (ty in y0..y1) {
        for (tx in x0..x1) {
            // 经度方向环绕，纬度方向已夹在有效范围
            out.add(OsmTile(z, Math.floorMod(tx, n), ty))
        }
    }
    return out
}

private fun osmTileLat(y: Int, z: Int): Double {
    val n = PI - 2.0 * PI * y / (1 shl z)
    return Math.toDegrees(atan(sinh(n)))
}

private fun osmTileLon(x: Int, z: Int): Double =
    x.toDouble() / (1 shl z) * 360.0 - 180.0

/**
 * 把已缓存的瓦片贴到画布上。
 *
 * 不用固定轴对齐：地图支持旋转，且底图是 Web Mercator、叠加层按经纬度线性投影。
 * 每张瓦片的四个角先用 [LocalProjector] 映射到屏幕，再用 [Matrix.setPolyToPoly]
 * 做透视/仿射变换绘制 —— 与飞机、航迹、距离圈严丝合缝。
 *
 * 性能要点：拖动/缩放时每帧都走这里，所以只做与当前视野相关的有界工作 ——
 * 不再遍历整个内存缓存（缓存满 512 张时那会变成每帧几百次矩阵变换 + 位图缩放，
 * 直接把主线程卡死）。缺失瓦片只用父级祖先（z-1 / z-2）做 O(1) 查表兜底。
 */
private fun DrawScope.drawOsmTiles(
    projector: LocalProjector,
    width: Float,
    height: Float,
    z: Int,
    tiles: List<OsmTile>
): Boolean {
    if (tiles.isEmpty()) return false

    var missing: ArrayList<OsmTile>? = null
    for (t in tiles) {
        if (OsmTiles.peek(t) == null) {
            if (missing == null) missing = ArrayList(tiles.size)
            missing.add(t)
        }
    }

    val scratch = TileDrawScratch()
    var drew = false
    val viewW = size.width
    val viewH = size.height

    if (missing != null && OsmTiles.hasCachedTiles()) {
        drawMissingTilePlaceholders(projector, missing)
        drew = true
    }

    drawIntoCanvas { canvas ->
        val native = canvas.nativeCanvas
        // 缺失区域先用父级祖先铺底（放大/跨级时父级瓦片在缓存里即可无缝衔接）；
        // 先画 z-2 再画 z-1，后者覆盖前者，同层去重后最多几十张。
        val miss = missing
        if (miss != null) {
            for (dz in intArrayOf(2, 1)) {
                val az = z - dz
                if (az < OSM_MIN_ZOOM) continue
                val seen = HashSet<Long>(miss.size / dz + 2)
                for (t in miss) {
                    val ax = t.x shr dz
                    val ay = t.y shr dz
                    if (!seen.add(tileId(az, ax, ay))) continue
                    val bmp = OsmTiles.peek(az, ax, ay) ?: continue
                    if (drawOneOsmTile(
                            native, projector, viewW, viewH,
                            az, ax, ay, bmp, scratch
                        )
                    ) drew = true
                }
            }
        }
        for (t in tiles) {
            val bmp = OsmTiles.peek(t) ?: continue
            if (drawOneOsmTile(
                    native, projector, viewW, viewH,
                    t.z, t.x, t.y, bmp, scratch
                )
            ) drew = true
        }
    }
    return drew
}

/** 每帧复用的一组绘制临时对象，避免在绘制路径里反复分配。 */
private class TileDrawScratch {
    val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    val src = floatArrayOf(
        0f, 0f, OSM_TILE_PX, 0f, OSM_TILE_PX, OSM_TILE_PX, 0f, OSM_TILE_PX
    )
    val dst = FloatArray(8)
    val matrix = Matrix()
}

/** OSM 标准瓦片的地图纸底色，用于瓦片尚未加载时的占位，避免露出深色背景。 */
private val OsmPaperColor = Color(0xFFF2EFE9)

/** 合并成一个 Path 一次画完所有缺失瓦片的纸色占位。 */
private fun DrawScope.drawMissingTilePlaceholders(projector: LocalProjector, tiles: List<OsmTile>) {
    val margin = 24f
    val path = Path()
    var any = false
    for (t in tiles) {
        val nwLat = osmTileLat(t.y, t.z)
        val seLat = osmTileLat(t.y + 1, t.z)
        val nwLon = osmTileLon(t.x, t.z)
        val seLon = osmTileLon(t.x + 1, t.z)
        val c0 = projector.toScreen(nwLat, nwLon)
        val c1 = projector.toScreen(nwLat, seLon)
        val c2 = projector.toScreen(seLat, seLon)
        val c3 = projector.toScreen(seLat, nwLon)
        val minX = minOf(c0.x, c1.x, c2.x, c3.x)
        val maxX = maxOf(c0.x, c1.x, c2.x, c3.x)
        val minY = minOf(c0.y, c1.y, c2.y, c3.y)
        val maxY = maxOf(c0.y, c1.y, c2.y, c3.y)
        if (maxX < -margin || minX > size.width + margin ||
            maxY < -margin || minY > size.height + margin
        ) continue
        path.moveTo(c0.x, c0.y)
        path.lineTo(c1.x, c1.y)
        path.lineTo(c2.x, c2.y)
        path.lineTo(c3.x, c3.y)
        path.close()
        any = true
    }
    if (any) drawPath(path, color = OsmPaperColor)
}

private fun drawOneOsmTile(
    native: android.graphics.Canvas,
    projector: LocalProjector,
    viewW: Float,
    viewH: Float,
    z: Int,
    x: Int,
    y: Int,
    bmp: android.graphics.Bitmap,
    scratch: TileDrawScratch
): Boolean {
    val nwLat = osmTileLat(y, z)
    val seLat = osmTileLat(y + 1, z)
    val nwLon = osmTileLon(x, z)
    val seLon = osmTileLon(x + 1, z)
    val c0 = projector.toScreen(nwLat, nwLon)
    val c1 = projector.toScreen(nwLat, seLon)
    val c2 = projector.toScreen(seLat, seLon)
    val c3 = projector.toScreen(seLat, nwLon)
    val margin = 24f
    val minX = minOf(c0.x, c1.x, c2.x, c3.x)
    val maxX = maxOf(c0.x, c1.x, c2.x, c3.x)
    val minY = minOf(c0.y, c1.y, c2.y, c3.y)
    val maxY = maxOf(c0.y, c1.y, c2.y, c3.y)
    if (maxX < -margin || minX > viewW + margin ||
        maxY < -margin || minY > viewH + margin
    ) return false
    val dst = scratch.dst
    dst[0] = c0.x; dst[1] = c0.y
    dst[2] = c1.x; dst[3] = c1.y
    dst[4] = c2.x; dst[5] = c2.y
    dst[6] = c3.x; dst[7] = c3.y
    if (!scratch.matrix.setPolyToPoly(scratch.src, 0, dst, 0, 4)) return false
    native.drawBitmap(bmp, scratch.matrix, scratch.paint)
    return true
}

/** 左下角常驻署名：OSM 瓦片使用条款要求可见的 “© OpenStreetMap contributors”。 */
private fun DrawScope.drawOsmAttribution(laid: TextLayoutResult) {
    val padH = 4.dp.toPx()
    val padV = 2.dp.toPx()
    val left = 6.dp.toPx()
    val top = size.height - 6.dp.toPx() - laid.size.height - padV * 2f
    drawRoundRect(
        color = Color(0xCCFFFFFF),
        topLeft = Offset(left, top),
        size = Size(laid.size.width + padH * 2f, laid.size.height + padV * 2f),
        cornerRadius = CornerRadius(3.dp.toPx())
    )
    drawText(laid, topLeft = Offset(left + padH, top + padV))
}
