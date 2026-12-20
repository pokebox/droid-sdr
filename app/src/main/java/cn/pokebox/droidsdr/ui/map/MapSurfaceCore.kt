package cn.pokebox.droidsdr.ui.map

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
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import cn.pokebox.droidsdr.core.AircraftClass
import cn.pokebox.droidsdr.core.AircraftSprites
import cn.pokebox.droidsdr.core.AircraftTypes
import cn.pokebox.droidsdr.core.Airline
import cn.pokebox.droidsdr.core.AdsbState
import cn.pokebox.droidsdr.core.FADE_START_MS
import cn.pokebox.droidsdr.core.Aircraft
import cn.pokebox.droidsdr.core.LatLon
import cn.pokebox.droidsdr.core.TrailPoint
import cn.pokebox.droidsdr.ui.panel.AircraftInfoCard
import cn.pokebox.droidsdr.ui.panel.GLYPH_SOFT_ALPHA
import cn.pokebox.droidsdr.ui.panel.aircraftGlyph
import cn.pokebox.droidsdr.ui.panel.rememberDeviceHeading
import cn.pokebox.droidsdr.ui.map.LocalProjector
import cn.pokebox.droidsdr.ui.map.solveAffine
import cn.pokebox.droidsdr.core.Units
import cn.pokebox.droidsdr.ui.theme.SdrColors
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import cn.pokebox.droidsdr.core.i18n.tr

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

/**
 * 航迹高度色标。三个强调色对应"地面 / 爬升 / 巡航"三个可一眼分辨的阶段，
 * 中间线性过渡 —— 爬升段的颜色是连续变化的，不会在 10000 ft 处突然换色。
 *
 * 和 [mapAltitudeColor] 一样取深色系：底图是浅色，亮色航迹会糊进路网。
 *
 * 地面用绿、低空用青，而不是反过来：底图上大片的绿是机场草坪、公园、山体，
 * 航迹贴地滑行时和它们重合无所谓（本来就该"隐身"，飞行中的线才是要看的信息）；
 * 一旦离地，颜色必须从那片绿里跳出来 —— 低空还常和无人机高度重叠，越显眼越好。
 */
private val TrailGroundInk = Color(0xFF1B7F3B)   // 地面/滑行：绿（融进底图的绿地）
private val TrailLowInk = Color(0xFF00695C)      // 低空：深青（从绿色底图里跳出来）
private val TrailClimbInk = Color(0xFFB4560A)    // 爬升中：琥珀
private val TrailCruiseInk = Color(0xFF0D47A1)   // 巡航：深蓝
private val TrailHighInk = Color(0xFF4A148C)     // 极高空：紫
private val TrailUnknownInk = Color(0xFF54606D)  // 高度未知：灰

/**
 * 航迹着色的高度量化档位（英尺）。
 *
 * 不按每个点一个颜色画：那会变成几千次 drawPath，一帧就把 UI 线程压满。
 * 按 1500 ft 归并后，一次航程（0–35000 ft）最多二十几条 path，
 * 每条 path 只画一次描边、一次主色，档间的颜色差肉眼已经是渐变。
 */
private const val TRAIL_BAND_FT = 1_500
private const val TRAIL_BAND_MAX = 30            // 45000 ft / 1500

/** 高度 → 色标索引；-1 表示这一帧还没有高度。 */
private fun trailBand(altFt: Int?): Int =
    if (altFt == null) -1 else (altFt / TRAIL_BAND_FT).coerceIn(0, TRAIL_BAND_MAX - 1)

/** 档位 → 颜色，取档位中点的高度去插值，避免整档同色。 */
private fun trailColor(band: Int): Color {
    if (band < 0) return TrailUnknownInk
    val ft = (band * TRAIL_BAND_FT + TRAIL_BAND_FT / 2).toFloat()
    return when {
        ft < 5_000f -> lerp(TrailGroundInk, TrailLowInk, ft / 5_000f)
        ft < 15_000f -> lerp(TrailLowInk, TrailClimbInk, (ft - 5_000f) / 10_000f)
        ft < 25_000f -> lerp(TrailClimbInk, TrailCruiseInk, (ft - 15_000f) / 10_000f)
        else -> lerp(TrailCruiseInk, TrailHighInk, ((ft - 25_000f) / 15_000f).coerceIn(0f, 1f))
    }
}

/** 航迹顶点：已经是 GCJ-02 坐标，绘制时只需投影到屏幕。 */
private data class TrailVertex(val lat: Double, val lon: Double, val altFt: Int?)

/**
 * 引擎的航迹点 → 叠加层顶点：顺便把高度做五点滑动平均。
 *
 * 为什么要平滑：ADS-B 气压高度是 25 ft 量化，卡在档位边界（1500 ft 的整数倍）
 * 时会一格一格来回跳，画出来是一串 1 像素宽的碎色块。滑动平均把这种抖动抹平，
 * 而真实的爬升是几百英尺/帧的量级，五点平均只会让它晚一个点。
 */
private fun trailVertices(
    trail: List<TrailPoint>,
    xform: (Double, Double) -> LatLon
): List<TrailVertex> {
    if (trail.isEmpty()) return emptyList()
    val out = ArrayList<TrailVertex>(trail.size)
    for (i in trail.indices) {
        val g = xform(trail[i].lat, trail[i].lon)
        var sum = 0.0
        var cnt = 0
        for (k in (i - 2).coerceAtLeast(0)..(i + 2).coerceAtMost(trail.lastIndex)) {
            trail[k].altitudeFt?.let {
                sum += it
                cnt++
            }
        }
        out.add(TrailVertex(g.lat, g.lon, if (cnt == 0) null else (sum / cnt).roundToInt()))
    }
    return out
}

/**
 * 按高度分段画航迹。
 *
 * 同色档的连续点合成一条 path 一次画完；档位切换时让当前段多连一个点
 * （lineTo 到下一档的首点），否则两段接缝处会露出底图 —— 那条缝白描边和
 * 彩色线都没盖住，看起来像航迹断了。
 *
 * 每条 path 画两遍（白描边 + 彩色主线），和原来单色航迹的画法一致：
 * 航迹会横穿路网，单色线在浅底上会断断续续。
 */
private fun DrawScope.drawAltitudeTrail(
    projector: LocalProjector,
    trail: List<TrailVertex>,
    alpha: Float
) {
    if (trail.size < 2) return
    val haloWidth = 3.dp.toPx()
    val coreWidth = 1.5.dp.toPx()
    val join = StrokeJoin.Round

    var i = 0
    while (i < trail.size - 1) {
        val band = trailBand(trail[i].altFt)
        val path = Path()
        val head = projector.toScreen(trail[i].lat, trail[i].lon)
        path.moveTo(head.x, head.y)
        var j = i + 1
        while (j < trail.size && trailBand(trail[j].altFt) == band) {
            val o = projector.toScreen(trail[j].lat, trail[j].lon)
            path.lineTo(o.x, o.y)
            j++
        }
        if (j < trail.size) {
            // 跨档的那一小段留给本段画，接缝才不会断
            val o = projector.toScreen(trail[j].lat, trail[j].lon)
            path.lineTo(o.x, o.y)
        }
        drawPath(path, MapHalo.copy(alpha = alpha), style = Stroke(width = haloWidth, join = join))
        drawPath(
            path, trailColor(band).copy(alpha = 0.85f * alpha),
            style = Stroke(width = coreWidth, join = join)
        )
        i = j
    }
}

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
 * 坐标：ADS-B 是 WGS-84，底图坐标系由调用方通过 xform 转换后传入。
 * 转换结果按数据刷新周期（2.5 s）缓存，不在绘制帧里算 —— 一次转换有 6 个
 * 三角函数，每帧几百次就是卡顿的主因。
 */
/**
 * 叠加层文字排版缓存。拖动/缩放时 Canvas 每帧重绘，而距离圈标签、中文"我"、
 * 航司徽章等文字内容在相机移动时并没有变化；Compose 的 textMeasurer.measure
 * 每次都要重新排版，几处加起来就能吃掉大半个帧预算。按 (文字, 样式) 缓存后
 * 每帧只剩一次 Map 查找。
 */
internal class MapTextCache(private val tm: TextMeasurer) {
    private val map = HashMap<Pair<String, TextStyle>, TextLayoutResult>(32)

    fun measure(text: String, style: TextStyle): TextLayoutResult {
        val key = text to style
        map[key]?.let { return it }
        if (map.size > 128) map.clear()
        return tm.measure(text, style).also { map[key] = it }
    }
}

@Composable
internal fun MapSurfaceCore(
    container: MapContainer,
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
    /** WGS-84 → 本底图坐标系。高德传 GCJ-02 转换，网格版恒等。 */
    xform: (Double, Double) -> LatLon = { la, lo -> LatLon(la, lo) },
    /** 底图就绪后交出控制句柄，供页面层做"回北/定位"这类相机操作。 */
    onHandle: (MapHandle?) -> Unit = {},
    /** 切换底图时带入的相机快照；null 时按 [me] / 默认缩放初始化。 */
    initialCamera: MapCamera? = null,
    /**
     * 天线覆盖范围累积器。null = 不画这一层。
     *
     * 层级固定在**底图之上、距离圈/航迹/飞机之下**：它是背景信息，
     * 任何前景元素都必须压在它上面。
     */
    coverage: RadarCoverage? = null
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type

    var handle by remember { mutableStateOf<MapHandle?>(null) }
    // 相机每动一次 +1。Canvas 在绘制阶段读它，于是只重绘、不重组。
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
    // 地图视口尺寸（px）：点选目标时要按真实视口投影，否则自绘底图的缩放会被算错
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    // 选中飞机的信息卡是内部浮层，自己量
    var infoCardRect by remember { mutableStateOf<Rect?>(null) }

    // 每个大类一份轮廓，避免每帧重建 Path
    val glyphs = remember {
        AircraftClass.values().associateWith { aircraftGlyph(it, 1f) }
    }
    val textMeasurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val textCache = remember(textMeasurer) { MapTextCache(textMeasurer) }
    // 距离圈虚线样式固定，不必每帧新建 PathEffect
    val ringDash = remember(density) {
        with(density) { PathEffect.dashPathEffect(floatArrayOf(7.dp.toPx(), 7.dp.toPx())) }
    }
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
    LaunchedEffect(followHeading, handle) {
        val map = handle ?: return@LaunchedEffect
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
            // 要让手机朝向朝上（heading-up），bearing 就等于手机方位
            val desired = (target + declinationDeg + 360f) % 360f
            if (abs(angleDelta(desired, map.bearing)) < 0.8f) return@collect
            map.rotateTo(desired)
        }
    }

    // ADSB 数据 2.5 s 才变一次，坐标转换跟着它走，不进绘制帧。
    val coords = remember(adsb) {
        val planes = HashMap<String, LatLon>(adsb.aircraft.size * 2)
        adsb.aircraft.forEach { a ->
            val lat = a.lat
            val lon = a.lon
            if (lat != null && lon != null) planes[a.icao] = xform(lat, lon)
        }
        planes
    }

    // 只有选中的飞机才画航迹，所以也只转换它的点（抽稀后一条最多 3600 点）。
    // 早先给每架都转，几十架 × 上千点的三角函数会让数据刷新那一下明显卡顿；
    // 单架 3600 点约 2 ms，2.5 Hz 刷新下看不出来。
    // 高度一起带过来：航迹按高度上色，颜色信息只能在这里的原始点上取，
    // 投影之后只剩屏幕坐标，再回头查高度就得每帧重建索引。
    val selectedTrail = remember(adsb, selectedIcao) {
        val a = adsb.aircraft.firstOrNull { it.icao == selectedIcao }
        trailVertices(a?.trail.orEmpty(), xform)
    }

    val meGcj = remember(me) { me?.let { xform(it.lat, it.lon) } }

    // 上一帧有效的投影矩阵。投影偶发失效时用它兜底，见 Canvas 里的注释。
    val projCache = remember { arrayOfNulls<LocalProjector>(1) }

    // 相机监听器只注册一次，闭包里要拿最新的回调，否则重组的回调会丢
    val onBearing = rememberUpdatedState(onBearingChange)
    // 点击拾取也用最新目标列表，避免极端情况下读到旧快照
    val latestAdsb by rememberUpdatedState(adsb)

    Box(modifier = modifier
        .onGloballyPositioned { boxOrigin = it.positionInRoot() }
        .onSizeChanged { viewportSize = it }
    ) {
        // 底图由后端提供：高德是 MapView，网格版是自绘 Canvas。
        // 叠加层只通过 MapHandle 与它交互。
        container(
            Modifier.fillMaxSize(),
            // 没定位权限时不能落到地图默认点，退而用第一个有位置的目标
            me ?: adsb.aircraft.firstOrNull { it.hasPosition }?.let {
                LatLon(it.lat!!, it.lon!!)
            },
            DEFAULT_MAP_ZOOM,
            initialCamera,
            { px, py ->
                handle?.let { h ->
                    val ll = h.fromScreen(px, py)
                    if (ll != null) {
                        onPick(
                            nearestAircraft(
                                h, latestAdsb, ll, pickRadiusPx, xform,
                                viewportSize.width.toFloat(),
                                viewportSize.height.toFloat()
                            )
                        )
                    }
                }
            },
            { b -> onBearing.value(b) },
            { h ->
                handle = h
                onBearing.value(h.bearing)
                onHandle(h)
            }
        )

        Canvas(modifier = Modifier.fillMaxSize().clipToBounds()) {
            val mh = handle ?: return@Canvas
            mh.cameraTick // 建立对相机变化的依赖，拖动时只重绘、不重组
            fadeTick   // 淡出节拍：透明度过时间会变，需要周期性重绘
            // 投影偶尔取不到（初始化中、动画中的一帧）。这时沿用上一帧的矩阵：
            // 位置可能偏一帧，但总比整层（中心点/飞机/圆）突然消失好。
            // 用普通数组而不是 State，避免绘制阶段写状态触发重组。
            mh.projector(size.width, size.height)?.let { projCache[0] = it }
            val projector = projCache[0] ?: return@Canvas

            val w = size.width
            val h = size.height
            fun onScreen(o: Offset, margin: Float = 80f): Boolean =
                o.x > -margin && o.y > -margin && o.x < w + margin && o.y < h + margin

            // ---- 天线覆盖范围 ----
            // 整层最底：它是背景信息，距离圈、航迹、飞机都必须压在它上面。
            // 透明度压得很低（面 12%），保证底图的路网/地名还能看清。
            if (coverage != null && me != null && meGcj != null) {
                coverage.revision   // 数据更新时让这一帧重画
                drawRadarCoverage(projector, me, meGcj, coverage, xform)
            }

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
                    projector, meGcj, me, textCache, t.caption,
                    imperial = imperial,
                    ringDash = ringDash,
                    // 外部浮层给的是 root 坐标，换算到本 Canvas；内部信息卡本来就是本坐标
                    avoid = labelExclusions.map {
                        Rect(
                            it.left - boxOrigin.x, it.top - boxOrigin.y,
                            it.right - boxOrigin.x, it.bottom - boxOrigin.y
                        )
                    } + listOfNotNull(infoCardRect)
                )
            }

            // ---- 航迹（只画选中的那架，按高度分段上色）----
            if (selectedTrail.size >= 2) {
                val trailAlpha = aircraftFade(
                    adsb.aircraft, selectedIcao, android.os.SystemClock.elapsedRealtime()
                )
                drawAltitudeTrail(projector, selectedTrail, trailAlpha)
            }

            // ---- 飞机 ----
            // 地图可旋转，图标机头要跟着转，角度见 [screenRotationDeg]。
            // 实测：bearing=45°、track=0 时图标朝左上，与南北向道路的走向一致。
            val bearing = mh.bearing
            // 航司徽章只在放大到街区级时出现：缩得太远时几十个方块会把地图糊住
            val showBadge = mh.zoom >= 11f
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
                // 类别、机型都查不到：红点。明确表示"不知道是什么"，不画一个猜出来的形状。
                val cls = a.iconClass
                val glyph = cls?.let { glyphs[it] }
                if (cls == null) {
                    drawCircle(MapHalo.copy(alpha = alpha), unknownPx + 1.6.dp.toPx(), o)
                    drawCircle(UnknownDot.copy(alpha = alpha), unknownPx, o)
                } else if (track != null) {
                    val sprite = AircraftSprites.of(cls)
                    if (sprite != null) {
                        drawAircraftSprite(o, track, bearing, sprite, color, alpha, planePx)
                    } else if (glyph != null) {
                        // 图集还在后台解析（启动最初几百毫秒）：退回矢量剪影，不空着
                        withTransform({
                            translate(o.x, o.y)
                            rotate(screenRotationDeg(track, bearing), Offset.Zero)
                            scale(planePx, planePx, Offset.Zero)
                        }) {
                            glyph.soft?.let { drawPath(it, color.copy(alpha = alpha * GLYPH_SOFT_ALPHA)) }
                            drawPath(
                                glyph.main, MapHalo.copy(alpha = alpha),
                                style = Stroke(0.16f, join = StrokeJoin.Round)
                            )
                            drawPath(glyph.main, color.copy(alpha = alpha))
                        }
                    }
                } else {
                    // 有型号但没航迹：画圆点。机头朝上的飞机形状会被读成"正在往北飞"
                    drawCircle(MapHalo.copy(alpha = alpha), dotPx + 1.2.dp.toPx(), o)
                    drawCircle(color.copy(alpha = alpha), dotPx, o)
                }

                val info = a.airlineInfo
                if (showBadge && info != null) {
                    drawAirlineBadge(o, info, planePx, textCache, alpha)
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
                    drawBubble(o, a, planePx, textCache, t.caption, c, imperial)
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
                        textCache = textCache,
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
 *
 * 只有内置的中文常用航司才有二字码和品牌色；从三字码库查出来的条目两者都没有，
 * 直接不画 —— 编一个错的二字码比不画更糟。
 */
private fun DrawScope.drawAirlineBadge(
    anchor: Offset,
    airline: Airline,
    planePx: Float,
    textCache: MapTextCache,
    alpha: Float
) {
    val label = airline.iata ?: return
    val brand = airline.color?.let { Color(it) } ?: return
    val fontPx = planePx * 0.52f
    val laid = textCache.measure(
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
        color = brand.copy(alpha = alpha),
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
    handle: MapHandle,
    adsb: AdsbState,
    tapped: LatLon,
    radiusPx: Float,
    xform: (Double, Double) -> LatLon,
    widthPx: Float,
    heightPx: Float
): String? {
    if (widthPx < 2f || heightPx < 2f) return null
    val proj = handle.projector(widthPx, heightPx) ?: return null
    val t = proj.toScreen(tapped.lat, tapped.lon)
    var best: String? = null
    var bestD = radiusPx
    adsb.aircraft.forEach { a ->
        val lat = a.lat ?: return@forEach
        val lon = a.lon ?: return@forEach
        val g = xform(lat, lon)
        val p = proj.toScreen(g.lat, g.lon)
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
    textCache: MapTextCache,
    labelStyle: TextStyle,
    imperial: Boolean,
    ringDash: PathEffect,
    avoid: List<Rect> = emptyList()
) {
    val cosLat = max(cos(Math.toRadians(me.lat)), 0.05)
    val centerScreen = projector.toScreen(centerGcj.lat, centerGcj.lon)

    // "我"离视口太远（例如正在地图上查看另一个国家）：距离圈只会在屏幕边缘切出
    // 几乎笔直的弧，而且半径可达数百万像素的虚线圆在 Skia 里开销极大 —— 直接不画。
    val diag = kotlin.math.hypot(size.width, size.height)
    if (kotlin.math.hypot(centerScreen.x - size.width / 2f, centerScreen.y - size.height / 2f) >
        diag * 1.5f
    ) return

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

    // 只遍历可能与屏幕相交的半径区间：探索远离"我"的地点并放大时，"我"在屏幕外
    // 几十个屏幕之外，若从 step 一路数到 farKm 会有上万次空转（实测单帧 rings 70+ ms）。
    // 最近距离 = 圆心到屏幕矩形的距离，从它前一圈开始即可。
    val nearX = centerScreen.x.coerceIn(0f, size.width)
    val nearY = centerScreen.y.coerceIn(0f, size.height)
    val nearPx = kotlin.math.hypot(centerScreen.x - nearX, centerScreen.y - nearY)
    val nearKm = nearPx * kmPerPx
    val firstIdx = ((nearKm / step).toLong() - 1L).coerceAtLeast(1L)
    var r = firstIdx * step

    val labelStyle2 = labelStyle.copy(color = MapLabel, fontSize = labelStyle.fontSize * 0.85f)
    val haloW = 2.5.dp.toPx()
    val ringW = 1.2.dp.toPx()
    // 采样点缓冲区整个循环复用，减少每帧分配
    val xs = FloatArray(RING_SEGMENTS)
    val ys = FloatArray(RING_SEGMENTS)

    // 已占用的位置：外层浮层 + 已经画下的标签牌。圆挤在一起时让后画的换锚点，避免压成一坨
    val plates = ArrayList<Rect>(4 + avoid.size).apply { addAll(avoid) }
    // 多留半圈：最外圈常常正好压在最远角落上，卡死在 farKm 会把它漏掉
    while (r <= farKm + step * 0.5) {
        val dLat = r / 111.0
        val dLon = dLat / cosLat
        // 与屏幕相交判断：圆心可能在屏幕外，但圆仍穿过视口
        val rPx = projector.approxRadiusPx(dLat, dLon)
        if (circleHitsScreen(centerScreen, rPx, size.width, size.height)) {
            // 本地仿射投影下采样出来的圈就是正圆（经度按 1/cosLat 补偿），
            // 直接 drawCircle 比每帧构造/描边 48 边形 Path 便宜得多。
            drawCircle(MapHalo, radius = rPx, center = centerScreen, style = Stroke(width = haloW))
            drawCircle(
                MapRing, radius = rPx, center = centerScreen,
                style = Stroke(width = ringW, pathEffect = ringDash)
            )

            // 采样点留下来选标签锚点：圆心或正北顶点滑出屏幕时，标签还能挂在
            // 仍然可见的那段弧上（见 [pickLabelPlate]）
            for (i in 0 until RING_SEGMENTS) {
                val brg = Math.toRadians(i * 360.0 / RING_SEGMENTS)
                val o = projector.toScreen(
                    centerGcj.lat + dLat * cos(brg),
                    centerGcj.lon + dLon * sin(brg)
                )
                xs[i] = o.x
                ys[i] = o.y
            }

            val label = Units.ringLabel(r, imperial)
            val laid = textCache.measure(label, labelStyle2)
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
 * 天线覆盖范围：**面（方位扇形）+ 线（到我 → 每架飞机）+ 点（采样位置）**。
 *
 * 面按 2° 方位格画，半径取该方向收到过的最远距离 —— 有缺口就是缺口，
 * 不做插值补齐，否则会把"这个方向收不到"画成"能收到"。
 *
 * 颜色用紫罗兰：高度色已经占了绿/橙/蓝，再用一个相近的色系，用户会以为
 * 覆盖图是航迹的一部分。
 */
private val CoverageInk = Color(0xFF7E57C2)

private fun DrawScope.drawRadarCoverage(
    projector: LocalProjector,
    me: LatLon,
    meGcj: LatLon,
    cov: RadarCoverage,
    xform: (Double, Double) -> LatLon
) {
    val origin = projector.toScreen(meGcj.lat, meGcj.lon)

    fun at(bearing: Float, km: Float): Offset {
        val p = destination(me.lat, me.lon, bearing, km)
        val g = xform(p.lat, p.lon)
        return projector.toScreen(g.lat, g.lon)
    }

    // ---- 面 ----
    val fan = Path()
    val edge = Path()
    var any = false
    var penDown = false
    for (i in 0 until RadarCoverage.BINS) {
        val km = cov.binAt(i)
        if (km <= 0f) {
            // 这个方位没数据：断开边界线，不要跨过缺口连一条假边
            penDown = false
            continue
        }
        any = true
        val center = i * RadarCoverage.BIN_DEG
        // 相邻格各向外多画 0.4°：两个扇形在边界处重叠，不会露出底图发丝缝
        val half = RadarCoverage.BIN_DEG * 0.5f + 0.4f
        val far = at(center, km)
        val a = at(center - half, km)
        val b = at(center + half, km)
        fan.moveTo(origin.x, origin.y)
        fan.lineTo(a.x, a.y)
        fan.lineTo(b.x, b.y)
        fan.close()

        if (penDown) edge.lineTo(far.x, far.y) else { edge.moveTo(far.x, far.y); penDown = true }
    }
    if (any) {
        drawPath(fan, CoverageInk.copy(alpha = 0.18f))
        // 外边界：没有它，几个方向的扇形在浅色底图上分不出"到哪儿为止"
        drawPath(
            edge, CoverageInk.copy(alpha = 0.55f),
            style = Stroke(width = 1.4.dp.toPx(), join = StrokeJoin.Round)
        )
    }

    // ---- 线与点 ----
    // 一次遍历同时画，避免为了 800 个采样点再走两遍
    val spokeColor = CoverageInk.copy(alpha = 0.34f)
    val dotColor = CoverageInk.copy(alpha = 0.55f)
    val stroke = 0.7.dp.toPx()
    val dotR = 1.1.dp.toPx()
    for (s in cov.samples()) {
        val p = at(s.bearing, s.distanceKm)
        drawLine(spokeColor, origin, p, strokeWidth = stroke)
        drawCircle(dotColor, dotR, p)
    }
}

/**
 * 定位精度圈：把"我"的不确定范围画出来。
 *
 * 用经度方向的像素/度换算半径，纬度方向的差异在几十米的尺度上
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

/**
 * 画一架飞机的位图图标（每类一张，取自 assets/aircraft_sprites.png）。
 *
 * 染色用 SrcIn：只替换 RGB、保留 alpha，直升机那圈半透明旋翼因此自然变淡，
 * 高度色不会把旋翼涂成实心。
 *
 * 白边用"同一张图放大 12% 画白"实现 —— 位图没法像 Path 那样 stroke；
 * 浅色底图上没有这层，深蓝色的目标会糊进路网里。
 */
private fun DrawScope.drawAircraftSprite(
    anchor: Offset,
    trackDeg: Float,
    mapBearing: Float,
    sprite: AircraftSprites.Sprite,
    color: Color,
    alpha: Float,
    halfSpanPx: Float
) {
    val side = (halfSpanPx * 2f * sprite.scale).roundToInt().coerceAtLeast(6)
    val dst = IntSize(side, side)
    val half = side / 2
    withTransform({
        translate(anchor.x, anchor.y)
        rotate(screenRotationDeg(trackDeg, mapBearing), Offset.Zero)
    }) {
        val halo = (side * 1.12f).roundToInt()
        drawImage(
            image = sprite.image,
            srcOffset = sprite.src,
            srcSize = sprite.size,
            dstOffset = IntOffset(-halo / 2, -halo / 2),
            dstSize = IntSize(halo, halo),
            colorFilter = ColorFilter.tint(MapHalo.copy(alpha = alpha), BlendMode.SrcIn)
        )
        drawImage(
            image = sprite.image,
            srcOffset = sprite.src,
            srcSize = sprite.size,
            dstOffset = IntOffset(-half, -half),
            dstSize = dst,
            colorFilter = ColorFilter.tint(color.copy(alpha = alpha), BlendMode.SrcIn)
        )
    }
}

/** 选中飞机的数据气泡。贴近顶边时翻到飞机下方，避免被标题栏切掉。 */
private fun DrawScope.drawBubble(
    anchor: Offset,
    a: Aircraft,
    planePx: Float,
    textCache: MapTextCache,
    style: TextStyle,
    c: SdrColors,
    imperial: Boolean
) {
    val alt = Units.altitude(a.altitudeFt, imperial)
    val speed = a.groundSpeedKt?.let { Units.speed(it, imperial) } ?: ""
    val line1 = a.callsign?.trim()?.takeIf { it.isNotEmpty() } ?: a.icao
    val line2 = listOfNotNull(alt, speed.takeIf { it.isNotEmpty() }).joinToString(" · ")

    val m1 = textCache.measure(line1, style.copy(color = c.textPrimary))
    val m2 = textCache.measure(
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
    textCache: MapTextCache,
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
    val m = textCache.measure(tr("我"), style.copy(color = MapInk))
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

/** 初始缩放级别：够看到几十公里的范围，又不至于把机场挤成一团。 */
private const val DEFAULT_MAP_ZOOM = 8f
