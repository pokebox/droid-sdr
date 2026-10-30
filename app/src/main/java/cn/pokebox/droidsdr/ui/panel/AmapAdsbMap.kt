package cn.pokebox.droidsdr.ui.panel

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.amap.api.maps.AMap
import com.amap.api.maps.Projection
import com.amap.api.maps.model.CameraPosition
import com.amap.api.maps.model.LatLng
import cn.pokebox.droidsdr.core.AircraftClass
import cn.pokebox.droidsdr.core.AircraftTypes
import cn.pokebox.droidsdr.core.Airline
import cn.pokebox.droidsdr.core.AdsbState
import cn.pokebox.droidsdr.core.FADE_START_MS
import cn.pokebox.droidsdr.core.Aircraft
import cn.pokebox.droidsdr.core.ChinaCoord
import cn.pokebox.droidsdr.core.LatLon
import cn.pokebox.droidsdr.core.Units
import cn.pokebox.droidsdr.ui.theme.SdrColors
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * 叠加层配色。
 *
 * 不能用主题色 —— 主题是深色底，而地图底图是浅色的：深色主题的 textHint 放在
 * 米白色地图上几乎看不见，accentPrimary 这类亮蓝也会被路网颜色吃掉。
 * 所以这里固定一套"任何底图上都能读"的颜色，全部带白色描边。
 */
private val MapInk = Color(0xFF1565C0)
private val MapHalo = Color(0xE6FFFFFF)
private val MapRing = Color(0x8C000000)
private val MapLabel = Color(0xDD1A1A1A)

/**
 * 地图上的高度色。
 *
 * 不能用 [altitudeColor]（主题给深色界面用的亮绿/亮橙）：底图是浅色，浅绿正好和
 * 绿地、路网糊在一起，远看只剩一团。这里换成同色系的深色版本，配合白色描边才立得住。
 */
private fun mapAltitudeColor(altFt: Int?): Color = when {
    altFt == null -> Color(0xFF54606D)
    altFt < 10_000 -> Color(0xFF1B7F3B)
    altFt < 25_000 -> Color(0xFFB4560A)
    else -> Color(0xFF0D47A1)
}

/** 机型未知的目标：红点。与高度色区分开 —— 那是"知道是什么，只是不知道高度"。 */
private val UnknownDot = Color(0xFFE53935)

/** 距离圆的采样边数。48 边形在手机上仍看不出棱角；采样点同时用来挑标签锚点，
 *  32 边形在只有一小段弧入屏时太稀疏，容易找不到能放牌子的位置。 */
private const val RING_SEGMENTS = 48

/**
 * 局域仿射投影器。
 *
 * 每帧只向 SDK 要三次坐标（屏幕中心、中心以东 100 px、中心以南 100 px），
 * 解出"经纬度增量 → 屏幕增量"的 2×2 矩阵，之后所有点用两次乘法自己算。
 *
 * 为什么不用 `Projection.toScreenLocation` 逐点投影：那是跨 Java 边界的调用，
 * 叠加层一帧要投影 200 多个点（圆环 32×N + 每架飞机 + 每条航迹点），
 * 实测拖动时 90 分位帧耗时 250 ms、输入延迟 74 次 —— UI 线程直接被堵死。
 *
 * **为什么必须是完整矩阵而不是两个独立缩放**：地图可以旋转（bearing）。
 * 早先的实现假设"屏幕向右 = 地理向东、屏幕向下 = 地理向南"，一旦旋转 90°，
 * 向东的采样点落到了屏幕上方，`dLon` 趋近 0，反推出的比例变成天文数字，
 * 于是所有叠加元素乱飞。用矩阵就没有这个假设 —— 采样给的是"屏幕方向在
 * 地理上指向哪"，矩阵自然把旋转、以及经纬度方向缩放不一致都吸收进去。
 *
 * 精度：Web Mercator 在小范围内是线性的，本页视野最多几百公里，
 * 仿射近似的偏差在 1 px 以内。倾斜（tilt）会让它失效，所以在
 * [AmapContainer] 里把倾斜手势关掉了。
 *
 * 坐标：投影器工作在 GCJ-02 空间，调用方负责把 WGS-84 转过来。
 */
internal class LocalProjector(
    private val lat0: Double,
    private val lon0: Double,
    private val x0: Float,
    private val y0: Float,
    /** 矩阵：屏幕 x = x0 + m11·Δlon + m12·Δlat */
    private val m11: Double,
    private val m12: Double,
    /** 矩阵：屏幕 y = y0 + m21·Δlon + m22·Δlat */
    private val m21: Double,
    private val m22: Double
) {
    fun toScreen(lat: Double, lon: Double): Offset {
        val dLon = lon - lon0
        val dLat = lat - lat0
        return Offset(
            (x0 + m11 * dLon + m12 * dLat).toFloat(),
            (y0 + m21 * dLon + m22 * dLat).toFloat()
        )
    }

    /** 每度经度在屏幕上对应多少像素（取向量长度，含旋转）。 */
    fun lonPxPerDeg(): Float = kotlin.math.hypot(m11, m21).toFloat()

    /** 一个经/纬度跨度为 [latSpan]×[lonSpan] 的图形，在屏幕上大致的像素半径。 */
    fun approxRadiusPx(latSpan: Double, lonSpan: Double): Float {
        val ax = m11 * lonSpan
        val ay = m21 * lonSpan
        val bx = m12 * latSpan
        val by = m22 * latSpan
        return ((kotlin.math.hypot(ax, ay) + kotlin.math.hypot(bx, by)) / 2.0).toFloat()
    }
}

/**
 * 从 SDK 的投影反解仿射矩阵。
 *
 * 取中心点作为原点，再取"屏幕右移 100 px"和"屏幕下移 100 px"两处的经纬度 ——
 * 这两个采样描述的是屏幕方向，不是地理方向，所以地图旋转后依然成立。
 *
 *   M · (Δlon, Δlat) = (Δx, Δy)
 *   M · v1 = (100, 0)，M · v2 = (0, 100)
 *   ⇒ M = 100 · [v1 v2]⁻¹
 */
/**
 * 从两个屏幕方向采样解出仿射矩阵。
 *
 * [a1]/[b1] 是"屏幕右移 100 px"对应的经纬度增量，[a2]/[b2] 是"屏幕下移 100 px"
 * 对应的增量。返回的矩阵把经纬度增量映射成屏幕增量：M · (Δlon, Δlat) = (Δx, Δy)。
 * 两个采样共线时无解，返回 null。
 *
 * 退化判断用**两个向量的夹角**而不是 `det` 的绝对值：`det` 的量级随缩放变化很大
 * （zoom 8 约 1e-6，zoom 18 约 1e-10），固定阈值会在高缩放下误判成退化，
 * 一旦返回 null，整层叠加物（中心点、飞机、距离圆）都会消失。
 * 这里把 det 归一化成 sin(夹角)，与缩放无关。
 *
 * 抽成独立函数是为了能单测 —— 地图旋转下这段数学是最容易错的地方。
 */
internal fun solveAffine(
    a1: Double, b1: Double,
    a2: Double, b2: Double
): DoubleArray? {
    val det = a1 * b2 - a2 * b1
    val len1 = kotlin.math.hypot(a1, b1)
    val len2 = kotlin.math.hypot(a2, b2)
    // 任一采样退化成一个点，或两个方向几乎平行（夹角 < ~6°）时无解
    if (len1 < 1e-12 || len2 < 1e-12) return null
    if (abs(det) / (len1 * len2) < 0.1) return null
    return doubleArrayOf(
        100.0 * b2 / det,
        -100.0 * a2 / det,
        -100.0 * b1 / det,
        100.0 * a1 / det
    )
}

private fun makeProjector(proj: Projection, w: Float, h: Float): LocalProjector? {
    if (w < 2f || h < 2f) return null
    val cx = w / 2f
    val cy = h / 2f

    fun at(x: Float, y: Float): LatLng? = runCatching {
        proj.fromScreenLocation(android.graphics.Point(x.toInt(), y.toInt()))
    }.getOrNull()

    val c = at(cx, cy) ?: return null
    val right = at(cx + 100f, cy) ?: return null
    val down = at(cx, cy + 100f) ?: return null

    // v1: 屏幕右移 100px 对应的经纬度增量；v2: 屏幕下移 100px 对应的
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

/**
 * 高德底图 + ADS-B 叠加层。
 *
 * 分工：底图、平移缩放、点击全部交给高德 MapView；飞机、航迹、距离圆用 Compose
 * Canvas 按投影自己画。这样做的取舍：
 *
 * - 不用 SDK 的 Marker/Polyline：几十架飞机 × 每条 40 个航迹点会变成上千个覆盖物，
 *   SDK 每帧都要维护它们的布局，而 Canvas 只按当前视口算一遍就丢。
 * - Canvas 不注册任何手势，触摸事件直接落到下面 MapView —— 不需要在两层之间
 *   做手势仲裁，也就不会出现"拖地图变成点飞机"。
 *
 * 坐标：ADS-B 是 WGS-84，高德是 GCJ-02，所有点进来先过 [ChinaCoord]。
 * 转换结果按数据刷新周期（2.5 s）缓存，不在绘制帧里算 —— 一次转换有 6 个
 * 三角函数，每帧几百次就是卡顿的主因。
 */
@Composable
fun AmapAdsbMap(
    adsb: AdsbState,
    me: LatLon?,
    selectedIcao: String?,
    onPick: (String?) -> Unit,
    modifier: Modifier = Modifier,
    followHeading: Boolean = false,
    /** 显示单位：true = 英制（ft / kt / NM），false = 公制。只影响标签文字。 */
    imperial: Boolean = false,
    /** 相机方位角变化回调，供地图外层画指北针。每帧相机变化都会回调一次。 */
    onBearingChange: (Float) -> Unit = {},
    /**
     * 距离圈标签要避开的遮挡区（root 坐标系，由外层的浮层卡片给出）。
     * 标签天然聚在屏幕上方，而提示卡也在那儿 —— 不避开就会出现"标签画了但被卡片盖住"。
     */
    labelExclusions: List<Rect> = emptyList(),
    onMapReady: (AMap) -> Unit = {}
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type

    var amap by remember { mutableStateOf<AMap?>(null) }
    // 相机每动一次 +1。Canvas 在绘制阶段读它，于是只重绘、不重组。
    var cameraTick by remember { mutableIntStateOf(0) }
    // 有目标在淡出时每 500 ms 触发一次重绘：透明度是时间的函数，不重绘就停在原地。
    // 只在"确实有目标失联"时跑，正常收报文时这个循环第一次就退出了。
    var fadeTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(adsb) {
        while (true) {
            val t = android.os.SystemClock.elapsedRealtime()
            if (adsb.aircraft.none { t - it.lastSeenMs > FADE_START_MS }) break
            fadeTick++
            kotlinx.coroutines.delay(500)
        }
    }

    // 本组件在 root 中的原点：把外层给的 root 坐标遮挡区换算到 Canvas 坐标
    var boxOrigin by remember { mutableStateOf(Offset.Zero) }
    // 选中飞机的信息卡是内部浮层，自己量
    var infoCardRect by remember { mutableStateOf<Rect?>(null) }

    // 每个大类一份轮廓，避免每帧重建 Path
    val glyphs = remember {
        AircraftClass.values().associateWith { aircraftGlyph(it, 1f) }
    }
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    // 半翼展 = planePx，所以图标整体约 2×planePx 宽。11.5dp 时约 60px，
    // 翼下短舱、平尾这些细节才分得出来 —— 9dp 太小，特征会糊成一团
    val planePx = with(density) { 11.5.dp.toPx() }
    val pickRadiusPx = with(density) { 34.dp.toPx() }
    val dotPx = with(density) { 2.5.dp.toPx() }
    val unknownPx = with(density) { 3.4.dp.toPx() }
    val mePx = with(density) { 9.dp.toPx() }
    val meArrow = remember { headingArrow(1f) }

    // 手机罗盘方位（0 = 磁北，顺时针为正，与航向 trackDeg 同语义）。
    // 没有传感器时为 null，箭头退化成圆点。
    val headingState = rememberDeviceHeading()

    // 磁偏角：罗盘给的是磁北，地图和航班航向都是真北。中国境内偏 6–10°，
    // 在街道级视野下就是一条街的偏差。用 WGS-84 坐标算即可，磁偏角对
    // 坐标系差异不敏感。取不到位置时为 0。
    val declinationDeg = remember(me) {
        me?.let {
            runCatching {
                android.hardware.GeomagneticField(
                    it.lat.toFloat(), it.lon.toFloat(), 0f, System.currentTimeMillis()
                ).declination
            }.getOrNull()
        } ?: 0f
    }

    // 跟随模式下地图用的是平滑后的朝向，箭头必须用同一个值 —— 否则地图已经
    // 平滑到 30°、箭头还画在 45°，看上去就是"箭头指偏了"，而且这个偏差
    // 会随手机转动持续存在。
    var smoothedHeading by remember { mutableStateOf<Float?>(null) }

    // "跟随朝向"：地图随手机转，屏幕上方始终是手机朝向。
    // 每 16 Hz 采样 + 指数平滑，否则手持抖动会让地图一直微微晃。
    LaunchedEffect(followHeading, amap) {
        val map = amap ?: return@LaunchedEffect
        if (!followHeading) {
            smoothedHeading = null
            return@LaunchedEffect
        }
        var smooth: Float? = null
        snapshotFlow { headingState.value }.collect { h ->
            if (h == null) return@collect
            val prev = smooth
            val target = if (prev == null) h else prev + angleDelta(h, prev) * 0.22f
            smooth = target
            smoothedHeading = target
            val cam = runCatching { map.cameraPosition }.getOrNull() ?: return@collect
            // zoom<=0 说明拿到的是未初始化的相机，照它下发会把地图缩到最小级别
            if (cam.zoom <= 0f) return@collect
            // 要让手机朝向朝上（heading-up），屏幕上方对应的方位就等于手机方位，
            // 即 bearing = 方位。箭头随之在屏幕上朝上（见 screenRotationDeg）。
            val desired = (target + declinationDeg + 360f) % 360f
            if (abs(angleDelta(desired, cam.bearing)) < 0.8f) return@collect
            runCatching {
                map.moveCamera(
                    com.amap.api.maps.CameraUpdateFactory.newCameraPosition(
                        CameraPosition.Builder(cam).bearing(desired).build()
                    )
                )
            }
        }
    }

    // ADSB 数据 2.5 s 才变一次，坐标转换跟着它走，不进绘制帧。
    val coords = remember(adsb) {
        val planes = HashMap<String, LatLon>(adsb.aircraft.size * 2)
        adsb.aircraft.forEach { a ->
            val lat = a.lat
            val lon = a.lon
            if (lat != null && lon != null) planes[a.icao] = ChinaCoord.wgs84ToGcj02(lat, lon)
        }
        planes
    }

    // 只有选中的飞机才画航迹，所以也只转换它的点（一条最多 720 点）。
    // 早先给每架都转，几十架 × 720 点的三角函数会让数据刷新那一下明显卡顿。
    val selectedTrail = remember(adsb, selectedIcao) {
        val a = adsb.aircraft.firstOrNull { it.icao == selectedIcao }
        a?.trail?.map { ChinaCoord.wgs84ToGcj02(it.lat, it.lon) } ?: emptyList()
    }

    val meGcj = remember(me) { me?.let { ChinaCoord.wgs84ToGcj02(it.lat, it.lon) } }

    // 上一帧有效的投影矩阵。投影偶发失效时用它兜底，见 Canvas 里的注释。
    val projCache = remember { arrayOfNulls<LocalProjector>(1) }

    // 相机监听器只注册一次，闭包里要拿最新的回调，否则重组的回调会丢
    val onBearing = rememberUpdatedState(onBearingChange)

    Box(modifier.onGloballyPositioned { boxOrigin = it.positionInRoot() }) {
        AmapContainer(
            modifier = Modifier.fillMaxSize(),
            // 没定位权限时不能落到高德的默认点（那是北京），退而用第一个有位置的目标
            initialCenter = me ?: adsb.aircraft.firstOrNull { it.hasPosition }?.let {
                LatLon(it.lat!!, it.lon!!)
            },
            initialZoom = AMAP_DEFAULT_ZOOM,
            // 点击走这里而不是 OnMapClickListener：高德收不到这次 UP，POI 不会被选中
            onMapTap = { px, py ->
                val map = amap
                if (map != null) {
                    val latLng = runCatching {
                        map.projection.fromScreenLocation(
                            android.graphics.Point(px.toInt(), py.toInt())
                        )
                    }.getOrNull()
                    if (latLng != null) {
                        onPick(nearestAircraft(map, adsb, latLng, pickRadiusPx))
                    }
                }
            },
            onMapReady = { map ->
                amap = map
                // 首帧先把现有 bearing 报上去，指北针才不会在第一次拖动前停在 0°
                onBearing.value(runCatching { map.cameraPosition.bearing }.getOrDefault(0f))
                map.setOnCameraChangeListener(object : AMap.OnCameraChangeListener {
                    override fun onCameraChange(position: CameraPosition?) {
                        cameraTick++
                        position?.let { onBearing.value(it.bearing) }
                    }

                    override fun onCameraChangeFinish(position: CameraPosition?) {
                        cameraTick++
                        position?.let { onBearing.value(it.bearing) }
                    }
                })
                // 兜底：真正拦住 POI 点击的是 AmapContainer 里吞掉 UP 的触摸处理，
                // 这里只保证万一有 POI 回调也不会被默认实现弹窗。
                map.setOnPOIClickListener { _ -> }
                onMapReady(map)
            }
        )

        Canvas(modifier = Modifier.fillMaxSize().clipToBounds()) {
            val map = amap ?: return@Canvas
            cameraTick // 建立对相机变化的依赖，拖动时只重绘、不重组
            fadeTick   // 淡出节拍：透明度过时间会变，需要周期性重绘
            val proj = runCatching { map.projection }.getOrNull() ?: return@Canvas
            // 投影偶尔会取不到有效值（地图初始化中、动画中的一帧）。这时沿用上一帧的
            // 矩阵：位置可能偏一帧，但总比整层（中心点/飞机/圆）突然消失好。
            // 用普通数组而不是 State，避免在绘制阶段写状态触发重组。
            makeProjector(proj, size.width, size.height)?.let { projCache[0] = it }
            val projector = projCache[0] ?: return@Canvas

            val w = size.width
            val h = size.height
            fun onScreen(o: Offset, margin: Float = 80f): Boolean =
                o.x > -margin && o.y > -margin && o.x < w + margin && o.y < h + margin

            // ---- 定位精度圈 ----
            // 画在距离圆下面。网络定位常在 50–500 m，肉眼看就是"人站在马路这边，
            // 标记飘到马路对面"——把不确定范围画出来，用户才知道那是定位源的问题。
            // 30 m 以内不画：GPS 已经够准，画出来只是噪声。
            if (me != null && meGcj != null) {
                val accM = adsb.receiverAccuracyM
                if (accM != null && accM > 30f) {
                    drawAccuracyRing(projector, meGcj, me, accM)
                }
            }

            // ---- 距离圆 ----
            if (me != null && meGcj != null) {
                drawRings(
                    projector, meGcj, me, textMeasurer, t.caption,
                    imperial = imperial,
                    // 外部浮层给的是 root 坐标，换算到本 Canvas；内部信息卡本来就是本坐标
                    avoid = labelExclusions.map {
                        Rect(
                            it.left - boxOrigin.x, it.top - boxOrigin.y,
                            it.right - boxOrigin.x, it.bottom - boxOrigin.y
                        )
                    } + listOfNotNull(infoCardRect)
                )
            }

            // ---- 航迹（只画选中的那架）----
            if (selectedTrail.size >= 2) {
                val path = Path()
                var started = false
                for (p in selectedTrail) {
                    val o = projector.toScreen(p.lat, p.lon)
                    if (!started) {
                        path.moveTo(o.x, o.y)
                        started = true
                    } else {
                        path.lineTo(o.x, o.y)
                    }
                }
                if (started) {
                    // 先白后彩：航迹会横穿路网，单色线在浅底上断断续续
                    val trailAlpha = aircraftFade(
                        adsb.aircraft, selectedIcao, android.os.SystemClock.elapsedRealtime()
                    )
                    drawPath(path, MapHalo.copy(alpha = trailAlpha), style = Stroke(width = 3.dp.toPx()))
                    drawPath(
                        path, MapInk.copy(alpha = 0.75f * trailAlpha),
                        style = Stroke(width = 1.5.dp.toPx())
                    )
                }
            }

            // ---- 飞机 ----
            // 地图可旋转，图标机头要跟着转，角度见 [screenRotationDeg]。
            // 实测：bearing=45°、track=0 时图标朝左上，与南北向道路的走向一致。
            val camera = runCatching { map.cameraPosition }.getOrNull()
            val bearing = camera?.bearing ?: 0f
            // 航司徽章只在放大到街区级时出现：缩得太远时几十个方块会把地图糊住
            val showBadge = (camera?.zoom ?: 0f) >= 11f
            val planes = coords
            // 引擎的 lastSeenMs 用的是 elapsedRealtime，这里必须同源：混用墙钟会让
            // age 变成几十年，所有目标透明度直接归零（只看得见选中圈，看不到点）
            val now = android.os.SystemClock.elapsedRealtime()
            adsb.aircraft.forEach { a ->
                val g = planes[a.icao] ?: return@forEach
                val o = projector.toScreen(g.lat, g.lon)
                if (!onScreen(o)) return@forEach

                // 失联目标按时间淡出，重新收到报文时 lastSeenMs 刷新、立刻恢复不透明
                val alpha = a.fadeAlpha(now)
                val color = mapAltitudeColor(a.altitudeFt)
                val track = a.trackDeg
                val cls = a.iconClass
                val glyph = cls?.let { glyphs[it] }
                if (cls == null) {
                    // 机型未知：红点。宁可明确表示"不知道是什么"，也不假装成某种飞机。
                    // 画得比"有型号没航迹"的圆点大一圈并带白边 —— 否则在密集地名里根本看不见。
                    drawCircle(MapHalo.copy(alpha = alpha), unknownPx + 1.6.dp.toPx(), o)
                    drawCircle(UnknownDot.copy(alpha = alpha), unknownPx, o)
                } else if (track != null && glyph != null) {
                    withTransform({
                        translate(o.x, o.y)
                        rotate(screenRotationDeg(track, bearing), Offset.Zero)
                        scale(planePx, planePx, Offset.Zero)
                    }) {
                        // 整块剪影先描一圈白边，再用彩色填满：白边只露出外面一半，
                        // 不会在机身和机翼的接缝处留下白缝（逐部件交替画才会有那种缝）
                        drawPath(
                            glyph, MapHalo.copy(alpha = alpha),
                            style = Stroke(0.16f, join = StrokeJoin.Round)
                        )
                        drawPath(glyph, color.copy(alpha = alpha))
                    }
                } else {
                    // 有型号但没航迹：画圆点。机头朝上的飞机形状会被读成"正在往北飞"
                    drawCircle(MapHalo.copy(alpha = alpha), dotPx + 1.2.dp.toPx(), o)
                    drawCircle(color.copy(alpha = alpha), dotPx, o)
                }

                val info = a.airlineInfo
                if (showBadge && info != null) {
                    drawAirlineBadge(o, info, planePx, textMeasurer, alpha)
                }

                if (a.icao == selectedIcao) {
                    drawCircle(
                        color = MapHalo,
                        radius = planePx + 5.dp.toPx(),
                        center = o,
                        style = Stroke(width = 4.dp.toPx())
                    )
                    drawCircle(
                        color = MapInk,
                        radius = planePx + 5.dp.toPx(),
                        center = o,
                        style = Stroke(width = 1.5.dp.toPx())
                    )
                    drawBubble(o, a, planePx, textMeasurer, t.caption, c, imperial)
                }
            }

            // ---- 我 ----
            if (me != null && meGcj != null) {
                val o = projector.toScreen(meGcj.lat, meGcj.lon)
                if (onScreen(o, 0f)) {
                    // 罗盘方位补上磁偏角，换成真北。跟随模式下取平滑值，
                    // 与地图 bearing 用同一个数，箭头才会真正朝上。
                    val arrowHeading = (if (followHeading) {
                        smoothedHeading ?: headingState.value
                    } else {
                        headingState.value
                    })?.let { (it + declinationDeg + 360f) % 360f }
                    drawMe(
                        o = o,
                        arrow = meArrow,
                        headingDeg = arrowHeading,
                        bearing = bearing,
                        sizePx = mePx,
                        textMeasurer = textMeasurer,
                        style = t.caption
                    )
                }
            }
        }

        // 选中目标时在左上角浮出详情卡。放在 Canvas 之外，让它参与正常布局
        // 与点击命中（Canvas 不消费手势，卡片要能点）。
        val selected = adsb.aircraft.firstOrNull { it.icao == selectedIcao }
        if (selected != null) {
            AircraftInfoCard(
                aircraft = selected,
                imperial = imperial,
                onClose = { onPick(null) },
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(10.dp)
                    .onGloballyPositioned { infoCardRect = it.boundsInParent() }
            )
        }
    }
}

/**
 * 航司徽章：图标左上角的小色块，里面是 IATA 二字码。
 *
 * 没有内嵌航司 logo（商标 + 体积都不划算），用品牌色 + 二字码代替 —— 一眼能认出
 * 是哪家，也不依赖网络。字号按徽章高度定，保证在任何 dpi 下都塞得进去。
 */
private fun DrawScope.drawAirlineBadge(
    anchor: Offset,
    airline: Airline,
    planePx: Float,
    textMeasurer: TextMeasurer,
    alpha: Float
) {
    val label = airline.iata
    val fontPx = planePx * 0.52f
    val laid = textMeasurer.measure(
        label,
        TextStyle(fontSize = fontPx.toSp(), color = Color.White, fontWeight = FontWeight.Bold)
    )
    val padX = planePx * 0.22f
    val padY = planePx * 0.12f
    val w = laid.size.width + padX * 2
    val h = laid.size.height + padY * 2
    val left = anchor.x + planePx * 0.55f
    val top = anchor.y - planePx * 1.45f - h

    val rect = androidx.compose.ui.geometry.Rect(left, top, left + w, top + h)
    drawRoundRect(
        color = Color(airline.color).copy(alpha = alpha),
        topLeft = rect.topLeft,
        size = rect.size,
        cornerRadius = CornerRadius(h * 0.25f)
    )
    drawRoundRect(
        color = MapHalo.copy(alpha = alpha * 0.9f),
        topLeft = rect.topLeft,
        size = rect.size,
        cornerRadius = CornerRadius(h * 0.25f),
        style = Stroke(width = planePx * 0.10f)
    )
    drawText(
        laid,
        topLeft = Offset(left + padX, top + padY)
    )
}

/** 选中飞机当前的不透明度；找不到就返回 1，不影响未选中的航迹。 */
private fun aircraftFade(list: List<Aircraft>, icao: String?, now: Long): Float =
    list.firstOrNull { it.icao == icao }?.fadeAlpha(now) ?: 1f

/** 找出点击处附近最近的一架飞机；超出 [radiusPx] 返回 null 表示"点空白处"。 */
private fun nearestAircraft(
    map: AMap,
    adsb: AdsbState,
    tapped: LatLng,
    radiusPx: Float
): String? {
    val proj = runCatching { map.projection }.getOrNull() ?: return null
    // 点击是低频操作，直接用 SDK 逐点投影即可（不像绘制帧那样有预算压力）
    val t = runCatching { proj.toScreenLocation(tapped) }.getOrNull() ?: return null
    var best: String? = null
    var bestD = radiusPx
    adsb.aircraft.forEach { a ->
        val lat = a.lat ?: return@forEach
        val lon = a.lon ?: return@forEach
        val g = ChinaCoord.wgs84ToGcj02(lat, lon)
        val p = runCatching { proj.toScreenLocation(LatLng(g.lat, g.lon)) }.getOrNull()
            ?: return@forEach
        val d = kotlin.math.hypot((p.x - t.x).toFloat(), (p.y - t.y).toFloat())
        if (d < bestD) {
            bestD = d
            best = a.icao
        }
    }
    return best
}

/**
 * 以我为中心画同心距离圆。
 *
 * 圆用方位角采样再投影，而不是直接画正圆 —— 等距圆柱投影下高纬度的"等距圆"
 * 在屏幕上不是正圆。采样点直接在 GCJ-02 空间按圆心偏移算：几十公里内
 * GCJ 偏移量几乎不变，逐点转换的误差远小于 1 px，却省掉 32×N 次三角函数。
 *
 * 圆心移出屏幕后圆仍然要画 —— 圆可能还在屏幕上（人在视野外但视野里有圆）。
 */
private fun DrawScope.drawRings(
    projector: LocalProjector,
    centerGcj: LatLon,
    me: LatLon,
    textMeasurer: TextMeasurer,
    labelStyle: TextStyle,
    imperial: Boolean,
    avoid: List<Rect> = emptyList()
) {
    val cosLat = max(cos(Math.toRadians(me.lat)), 0.05)
    val centerScreen = projector.toScreen(centerGcj.lat, centerGcj.lon)

    // 每像素对应多少公里：由"每度经度多少像素"反推
    val pxPerDegLon = projector.lonPxPerDeg()
    if (pxPerDegLon < 1f) return
    val kmPerPx = (111.0 * cosLat) / pxPerDegLon
    if (kmPerPx <= 0) return

    // 间距按**短边**算：它决定视野里该有多少圈、最内圈从多远起画。
    // 不能用对角线 —— 竖屏时长边是短边的 2.2 倍，按它算会让最内圈直接翻倍，
    // 表现为"靠近中心的那圈不见了"。
    val shortHalfKm = minOf(size.width, size.height) / 2f * kmPerPx
    val step = Units.niceRingStep(shortHalfKm / 2.5, imperial)
    if (step <= 0) return

    // 覆盖范围另算，按"圆心到最远屏幕角"，保证圆心偏到角落时外圈还在
    val farPx = maxOf(
        kotlin.math.hypot(centerScreen.x, centerScreen.y),
        kotlin.math.hypot(size.width - centerScreen.x, centerScreen.y),
        kotlin.math.hypot(centerScreen.x, size.height - centerScreen.y),
        kotlin.math.hypot(size.width - centerScreen.x, size.height - centerScreen.y)
    )
    val farKm = farPx * kmPerPx
    if (farKm <= 0) return

    val dash = PathEffect.dashPathEffect(floatArrayOf(7.dp.toPx(), 7.dp.toPx()))
    val labelStyle2 = labelStyle.copy(color = MapLabel, fontSize = labelStyle.fontSize * 0.85f)

    var r = step
    // 已占用的位置：外层浮层 + 已经画下的标签牌。圆挤在一起时让后画的换锚点，避免压成一坨
    val plates = ArrayList<Rect>(4 + avoid.size).apply { addAll(avoid) }
    // 多留半圈：最外圈常常正好压在最远角落上，卡死在 farKm 会把它漏掉
    while (r <= farKm + step * 0.5) {
        val dLat = r / 111.0
        val dLon = dLat / cosLat
        // 与屏幕相交判断：圆心可能在屏幕外，但圆仍穿过视口
        val rPx = projector.approxRadiusPx(dLat, dLon)
        if (circleHitsScreen(centerScreen, rPx, size.width, size.height)) {
            val path = Path()
            // 采样点留下来选标签锚点：圆心或正北顶点滑出屏幕时，标签还能挂在
            // 仍然可见的那段弧上（见 [pickLabelPlate]）
            val xs = FloatArray(RING_SEGMENTS)
            val ys = FloatArray(RING_SEGMENTS)
            for (i in 0 until RING_SEGMENTS) {
                val brg = Math.toRadians(i * 360.0 / RING_SEGMENTS)
                val o = projector.toScreen(
                    centerGcj.lat + dLat * cos(brg),
                    centerGcj.lon + dLon * sin(brg)
                )
                xs[i] = o.x
                ys[i] = o.y
                if (i == 0) path.moveTo(o.x, o.y) else path.lineTo(o.x, o.y)
            }
            path.close()
            // 白色描边 + 深色虚线：只在浅底上有虚线圈会糊，只在深底上没有描边会断
            drawPath(path, MapHalo, style = Stroke(width = 2.5.dp.toPx()))
            drawPath(path, MapRing, style = Stroke(width = 1.2.dp.toPx(), pathEffect = dash))

            val label = Units.ringLabel(r, imperial)
            val laid = textMeasurer.measure(label, labelStyle2)
            val plate = pickLabelPlate(
                xs, ys, size.width, size.height,
                bw = laid.size.width + 6.dp.toPx(),
                bh = laid.size.height + 2.dp.toPx(),
                pad = 4.dp.toPx(),
                avoid = plates
            )
            if (plate != null) {
                plates += plate
                // 文字底衬，避免压在地名上读不出来
                drawRoundRect(
                    color = MapHalo,
                    topLeft = plate.topLeft,
                    size = plate.size,
                    cornerRadius = CornerRadius(3.dp.toPx())
                )
                drawText(
                    laid,
                    topLeft = Offset(plate.left + 3.dp.toPx(), plate.top + 1.dp.toPx())
                )
            }
        }
        r += step
    }
}

/**
 * 给一个距离圈挑标签牌的落点。
 *
 * 早先标签固定挂在圆的**正北顶点**：圆心或这个顶点一滑出屏幕（拖动、放大），
 * 标签就没了 —— 屏幕上明明还有圈，却分不清是多少公里。
 * 现在改成在圆的屏幕采样点里挑锚点：优先"屏幕内最靠上"的点（整圈可见时与原来的
 * 观感一致），牌子压在该点上方；上方放不下就翻到下方，横向越界就往里夹。
 *
 * 锚点本身必须在屏幕内：否则牌子会被夹到屏幕边缘，和圆完全对不上，比不标更误导。
 *
 * @param xs/ys 圆在屏幕上的采样点
 * @param avoid 已经用掉的牌子位置，尽量不重叠
 * @return 牌子矩形；没有一个锚点放得下时返回 null（通常只剩贴边的几个像素）
 */
internal fun pickLabelPlate(
    xs: FloatArray,
    ys: FloatArray,
    w: Float,
    h: Float,
    bw: Float,
    bh: Float,
    pad: Float,
    avoid: List<Rect> = emptyList()
): Rect? {
    fun plateAt(top: Float, ax: Float): Rect {
        val maxLeft = w - pad - bw
        val left = if (maxLeft < pad) pad else (ax - bw / 2f).coerceIn(pad, maxLeft)
        return Rect(left, top, left + bw, top + bh)
    }

    var fallback: Rect? = null
    // 按 y 从小到大：先试屏幕上方的点，和"标签挂在圈顶"的老观感一致
    for (i in xs.indices.sortedBy { ys[it] }) {
        val ax = xs[i]
        val ay = ys[i]
        if (ax < 0f || ax > w || ay < 0f || ay > h) continue

        val above = ay - bh - 2f
        if (above >= pad && above + bh <= h - pad) {
            val rect = plateAt(above, ax)
            if (fallback == null) fallback = rect
            if (avoid.none { it.overlaps(rect) }) return rect
        }
        val below = ay + 2f
        if (below >= pad && below + bh <= h - pad) {
            val rect = plateAt(below, ax)
            if (fallback == null) fallback = rect
            if (avoid.none { it.overlaps(rect) }) return rect
        }
    }
    return fallback
}

/** 圆（圆心 [c]，半径 [rPx]）是否与 [0,0]–[w,h] 的矩形相交。 */
private fun circleHitsScreen(c: Offset, rPx: Float, w: Float, h: Float): Boolean {
    val dx = maxOf(0f, maxOf(-c.x, c.x - w))
    val dy = maxOf(0f, maxOf(-c.y, c.y - h))
    return dx * dx + dy * dy <= rPx * rPx
}

/**
 * 定位精度圈：把 [accuracyM] 画成一个半透明圆，表示"我"可能落在这个范围内。
 *
 * 半径按经度方向换算像素。精度圈只有几十米到几百米，投影的非线性在这个尺度上
 * 可以忽略，不需要像距离圆那样做方位角采样。
 */
private fun DrawScope.drawAccuracyRing(
    projector: LocalProjector,
    centerGcj: LatLon,
    me: LatLon,
    accuracyM: Float
) {
    val cosLat = max(cos(Math.toRadians(me.lat)), 0.05)
    val dLonDeg = accuracyM / (111320.0 * cosLat)
    val rPx = (dLonDeg * projector.lonPxPerDeg()).toFloat()
    if (rPx < 2f || rPx > 20000f) return
    val o = projector.toScreen(centerGcj.lat, centerGcj.lon)
    drawCircle(MapInk.copy(alpha = 0.12f), rPx, o)
    drawCircle(MapInk.copy(alpha = 0.35f), rPx, o, style = Stroke(width = 1.dp.toPx()))
}

/** 选中飞机的数据气泡。贴近顶边时翻到飞机下方，避免被标题栏切掉。 */
private fun DrawScope.drawBubble(
    anchor: Offset,
    a: Aircraft,
    planePx: Float,
    textMeasurer: TextMeasurer,
    style: TextStyle,
    c: SdrColors,
    imperial: Boolean
) {
    val alt = Units.altitude(a.altitudeFt, imperial)
    val speed = a.groundSpeedKt?.let { Units.speed(it, imperial) } ?: ""
    val line1 = a.callsign?.trim()?.takeIf { it.isNotEmpty() } ?: a.icao
    val line2 = listOfNotNull(alt, speed.takeIf { it.isNotEmpty() }).joinToString(" · ")

    val m1 = textMeasurer.measure(line1, style.copy(color = c.textPrimary))
    val m2 = textMeasurer.measure(
        line2,
        style.copy(color = c.textSecondary, fontSize = style.fontSize * 0.85f)
    )
    val bw = maxOf(m1.size.width, m2.size.width).toFloat() + 16.dp.toPx()
    val bh = (m1.size.height + m2.size.height).toFloat() + 10.dp.toPx()

    val above = anchor.y - planePx - 10.dp.toPx() - bh > 0
    val top = if (above) anchor.y - planePx - 10.dp.toPx() - bh else anchor.y + planePx + 10.dp.toPx()
    val left = (anchor.x - bw / 2f).coerceIn(2f, size.width - bw - 2f)

    drawRoundRect(
        color = c.bgOverlay,
        topLeft = Offset(left, top),
        size = Size(bw, bh),
        cornerRadius = CornerRadius(6.dp.toPx())
    )
    drawText(m1, topLeft = Offset(left + 8.dp.toPx(), top + 4.dp.toPx()))
    drawText(m2, topLeft = Offset(left + 8.dp.toPx(), top + 4.dp.toPx() + m1.size.height))
}

/** "我"的朝向箭头：带尾凹的三角，机头朝 -y（正上方）。 */
private fun headingArrow(s: Float): Path = Path().apply {
    moveTo(0f, -s)
    lineTo(s * 0.66f, s * 0.95f)
    lineTo(0f, s * 0.48f)
    lineTo(-s * 0.66f, s * 0.95f)
    close()
}

/**
 * 地理方位 → 屏幕旋转角（`rotate` 的入参）。
 *
 * `bearing` 的语义是"屏幕正上方对应的地理方位"，所以一个方位为 [headingDeg]
 * 的目标，相对屏幕上方转过的是 `headingDeg - bearingDeg`。Compose 的 `rotate`
 * 正角度在屏幕坐标系（y 轴向下）里表现为**顺时针** —— 与方位角同向，因此相减即可。
 *
 * 对照（bearing=0，北朝上）：方位 90°（东）→ +90，箭头朝右；
 * bearing=90（东朝上）时方位 0°（北）→ -90，箭头朝左。
 *
 * 抽成独立函数是为了能单测：这里符号错一次，叠加层整体镜像，而"跟随朝向"
 * 模式下 bearing ≈ heading 恰好把误差抵消成 0°，真机上极易被误判成"正常"。
 */
internal fun screenRotationDeg(headingDeg: Float, bearingDeg: Float): Float =
    angleDelta(headingDeg, bearingDeg)

/**
 * "我"：朝向箭头 + 文字。
 *
 * 箭头指向手机朝向（罗盘方位角），跟着地图一起转 —— 角度用 [screenRotationDeg]，
 * 与飞机图标一套公式。没有罗盘传感器时画成圆点：那种情况下画个朝上的箭头会
 * 被误读成"手机正朝北"。
 */
private fun DrawScope.drawMe(
    o: Offset,
    arrow: Path,
    headingDeg: Float?,
    bearing: Float,
    sizePx: Float,
    textMeasurer: TextMeasurer,
    style: TextStyle
) {
    if (headingDeg != null) {
        withTransform({
            translate(o.x, o.y)
            // heading 与 trackDeg 同语义（0=北、顺时针），所以和飞机一样直接换算。
            // 实测（一加 12，bearing=0）：方位 90°（朝东）时箭头朝右，270° 时朝左。
            rotate(screenRotationDeg(headingDeg, bearing), Offset.Zero)
            scale(sizePx, sizePx, Offset.Zero)
        }) {
            drawPath(arrow, MapHalo, style = Stroke(width = 0.5f))
            drawPath(arrow, MapInk)
        }
    } else {
        drawCircle(MapHalo, sizePx * 0.42f, o)
        drawCircle(MapInk, sizePx * 0.34f, o)
    }

    // 文字带白底，压在路网上也读得出来
    val m = textMeasurer.measure("我", style.copy(color = MapInk))
    val left = o.x - m.size.width / 2f
    val top = o.y + sizePx * 1.15f
    drawRoundRect(
        color = MapHalo,
        topLeft = Offset(left - 4.dp.toPx(), top - 1.dp.toPx()),
        size = Size(m.size.width + 8.dp.toPx(), m.size.height + 2.dp.toPx()),
        cornerRadius = CornerRadius(3.dp.toPx())
    )
    drawText(m, topLeft = Offset(left, top))
}

/** 两个角度之间的最短差值，落在 (-180, 180]。跨 0/360 时不会绕一整圈。 */
private fun angleDelta(a: Float, b: Float): Float {
    var d = (a - b) % 360f
    if (d > 180f) d -= 360f
    if (d < -180f) d += 360f
    return d
}
