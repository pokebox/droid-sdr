package cn.pokebox.droidsdr.ui.map

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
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
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tan

/**
 * 自绘网格底图后端：黑底 + 经纬网格，零第三方依赖。
 *
 * 只负责底图、手势与投影；飞机/航迹/距离圈等叠加物由 [MapSurfaceCore] 统一绘制，
 * 所以这一版和高德版的叠加层、控件、交互完全一致，差别只有底图本身。
 *
 * 坐标：ADS-B 与底图都在 WGS-84，[xform] 传恒等。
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
        container = GridMapContainer,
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
        coverage = coverage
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
private val GridMapContainer: MapContainer = { modifier, initialCenter, _, onTap, onBearing, onReady ->
    val c = SdrTheme.colors
    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()

    // 相机状态。初值优先用定位，没有就用第一个有位置的目标，再没有就落在（0,0）附近
    var centerLat by remember { mutableDoubleStateOf(initialCenter?.lat ?: 22.6) }
    var centerLon by remember { mutableDoubleStateOf(initialCenter?.lon ?: 113.8) }
    var spanKm by remember { mutableDoubleStateOf(60.0) }
    var bearing by remember { mutableFloatStateOf(0f) }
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

    androidx.compose.runtime.LaunchedEffect(Unit) { onReady(handle) }

    Box(
        modifier = modifier
            .onSizeChanged { size = it }
            // 拖动平移、双指缩放；点击交给上层做目标拾取
            .pointerInput(Unit) {
                detectTransformGestures { _, pan, zoom, rotation ->
                    val w = size.width.toFloat()
                    val h = size.height.toFloat()
                    val cx = w / 2f
                    val cy = h / 2f

                    // 平移：直接问投影「手指挪动后，屏幕中心对着哪个经纬度」。
                    // 手写三角函数反解容易把方向搞反（上下颠倒就是这么来的），
                    // 借用 toGeo 后任何 bearing / 缩放都自动正确。
                    val proj = handle.projector(w, h)
                    if (proj != null && (pan.x != 0f || pan.y != 0f)) {
                        val before = proj.toGeo(cx, cy)
                        val after = proj.toGeo(cx - pan.x, cy - pan.y)
                        if (before != null && after != null) {
                            centerLat += after.lat - before.lat
                            centerLon += after.lon - before.lon
                        }
                    }
                    if (zoom != 1f) {
                        spanKm = (spanKm / zoom).coerceIn(SPAN_MIN_KM, SPAN_MAX_KM)
                    }
                    // 双指旋转：和高德版一样，转的是地图方位角，指北针跟着走。
                    // 取负号：gesture 的 rotation 在屏幕坐标系（y 向下）里顺时针为正，
                    // 而 bearing 是"屏幕上方对应的地理方位" —— 地图顺时针转，bearing 变小。
                    if (rotation != 0f) {
                        bearing = (bearing - rotation + 360f) % 360f
                        onBearing(bearing)
                    }
                    tick++
                }
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            tick // 相机变化时重绘
            drawGrid(
                projector = handle.projector(size.width.toFloat(), size.height.toFloat()),
                width = size.width.toFloat(),
                height = size.height.toFloat(),
                lineColor = c.borderSubtle,
                labelStyle = TextStyle(fontSize = 9.sp, color = c.textHint),
                textMeasurer = textMeasurer,
                minLabelGapPx = with(density) { 64.dp.toPx() }
            )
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
