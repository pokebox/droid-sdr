package cn.pokebox.droidsdr.ui.panel

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.GpsFixed
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import cn.pokebox.droidsdr.MapRuntime
import cn.pokebox.droidsdr.core.Aircraft
import cn.pokebox.droidsdr.core.AdsbState
import cn.pokebox.droidsdr.core.LatLon
import cn.pokebox.droidsdr.core.LocationTracker
import cn.pokebox.droidsdr.ui.map.BasemapMode
import cn.pokebox.droidsdr.ui.map.BasemapPrefs
import cn.pokebox.droidsdr.ui.map.MapCamera
import cn.pokebox.droidsdr.ui.map.MapHandle
import cn.pokebox.droidsdr.ui.map.MapSurface
import cn.pokebox.droidsdr.ui.map.RadarCoverage
import cn.pokebox.droidsdr.ui.map.screenRotationDeg
import cn.pokebox.droidsdr.core.Units
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import kotlin.math.abs
import kotlin.math.roundToInt
import cn.pokebox.droidsdr.core.i18n.tr

/**
 * ADS-B 地图（全屏）。
 *
 * **不用地图 SDK**：构建离线，引 osmdroid / MapLibre 直接拉不下来；而这里真正要看的是
 * "飞机相对我在哪、往哪飞、航迹长什么样"，街道底图只是辅助。`amap` 版用高德 3D 底图，
 * `grid` 版自行按需加载免费的 OpenStreetMap 瓦片（无需 Key，本地缓存），断网时回落到
 * 自绘经纬网格 —— 零第三方依赖、离线可用、按 dpi 缩放。
 *
 * 交互与雷达图对齐：以「我」为中心画同心距离圆；可拖动、双指缩放；底部列表与地图联动，
 * 点列表把目标挪进视野并在其上方弹数据气泡。
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun AdsbMapOverlay(
    adsb: AdsbState,
    imperial: Boolean,
    onToggleUnits: () -> Unit,
    onDismiss: () -> Unit,
    /**
     * 天线覆盖范围。所有权在页面层：地图只是显示它、切换它、重置它 ——
     * 这样关掉地图再打开，之前积累的边界还在。
     */
    coverage: RadarCoverage,
    coverageOn: Boolean,
    onToggleCoverage: () -> Unit,
    /** 跟踪模式：每秒主动更新本机位置。 */
    trackingOn: Boolean,
    onSetTracking: (Boolean) -> Unit
) {
    BackHandler { onDismiss() }
    val c = SdrTheme.colors
    val t = SdrTheme.type

    val data = adsb

    var selectedIcao by remember { mutableStateOf<String?>(null) }
    // 地图是否跟随手机朝向旋转（heading-up）
    var followHeading by remember { mutableStateOf(false) }
    // 底图控制句柄（回北 / 定位 / 聚焦），由 MapSurface 就绪后交出
    var mapHandle by remember { mutableStateOf<cn.pokebox.droidsdr.ui.map.MapHandle?>(null) }
    // 地图当前方位角（屏幕正上方对应的地理方位）。
    // 指北针在绘制阶段读它 —— 拖动地图时只重绘那根针，不重组整页。
    val mapBearing = remember { mutableStateOf(0f) }
    // "还没有带位置的目标"提示卡的实际位置（root 坐标），用来让距离圈标签躲开它
    var noTargetCardRect by remember { mutableStateOf<Rect?>(null) }

    val me = remember(data.receiverLat, data.receiverLon) {
        val lat = data.receiverLat
        val lon = data.receiverLon
        if (lat != null && lon != null) LatLon(lat, lon) else null
    }

    // 定位权限与跟踪开关
    val ctx = androidx.compose.ui.platform.LocalContext.current
    // 当前底图与下拉框展开状态：完整版可选 高德 / OSM / 经纬网格，开源版可选 OSM / 经纬网格
    var basemap by remember {
        mutableStateOf(BasemapPrefs.load(ctx, MapRuntime.availableBasemaps))
    }
    var basemapMenu by remember { mutableStateOf(false) }
    // 切换底图时从旧底图抓取的相机快照（WGS-84 中心 / 纵向跨度 / 方位角），
    // 交给新底图作为初始视角；缩放超限由新底图夹到其支持的最大/最小值。
    var initialCamera by remember { mutableStateOf<MapCamera?>(null) }
    var canLocate by remember { mutableStateOf(LocationTracker.hasPermission(ctx)) }
    val locPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        canLocate = result.values.any { it }
        // 用户刚把权限给了，那这次长按的意图就是"开跟踪"，直接打开，不用再按一次
        if (canLocate) onSetTracking(true)
    }
    fun requestLocationPermission() {
        locPermission.launch(
            arrayOf(
                android.Manifest.permission.ACCESS_FINE_LOCATION,
                android.Manifest.permission.ACCESS_COARSE_LOCATION
            )
        )
    }

    /** 把相机移到某个经纬度；已经在视野内就不动，避免点一下列表画面乱跳。 */
    fun moveCameraTo(lat: Double, lon: Double) {
        mapHandle?.focusOn(lat, lon)
    }

    fun focusOn(a: Aircraft) {
        val lat = a.lat ?: return
        val lon = a.lon ?: return
        moveCameraTo(lat, lon)
    }

    Surface(modifier = Modifier.fillMaxSize(), color = c.bgBase) {
        // 高度用 BoxWithConstraints 显式分配：这层约束下 weight 分配不准，
        // 地图会把底部列表整个挤出屏幕（实测只露出卡片上沿）。
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val titleH = 56.dp
            val listH = 64.dp
            // 覆盖层是全屏的，标题会压到状态栏底下；这里把状态栏高度从地图里扣掉
            val statusH = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
            val mapH = (maxHeight - titleH - listH - statusH).coerceAtLeast(160.dp)

            Column(modifier = Modifier.fillMaxSize().statusBarsPadding()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(titleH)
                        .padding(start = 16.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(tr("飞机地图"), style = t.title, color = c.textPrimary)
                        Text(
                            buildString {
                                append(tr("{n} 架 · 有位置 {pos}", "n" to data.aircraft.size, "pos" to data.withPosition))
                                append(
                                    when {
                                        me == null && !canLocate -> tr(" · 未授权定位，以目标分布居中")
                                        me == null -> tr(" · 正在取我的位置")
                                        trackingOn -> tr(" · 跟踪中（每秒）· 以我为中心")
                                        else -> tr(" · 以我为中心")
                                    }
                                )
                                if (coverageOn && coverage.maxKm > 0f) {
                                    // 走 Units：英制下应该是海里，之前这里硬编码成 km，
                                    // 切到英制后只有这一处还写着公制
                                    append(tr(" · 覆盖最远 "))
                                    append(Units.distance(coverage.maxKm.toDouble(), imperial))
                                }
                            },
                            style = t.caption,
                            color = c.textHint,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    // 底图下拉框：完整版 高德/OSM/经纬网格，开源版 OSM/经纬网格
                    Box {
                        Text(
                            text = basemap.displayLabel + " ▾",
                            style = t.caption,
                            fontSize = 11.sp,
                            color = c.accentPrimary,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(c.bgSurface)
                                .clickable { basemapMenu = true }
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                        DropdownMenu(
                            expanded = basemapMenu,
                            onDismissRequest = { basemapMenu = false },
                            containerColor = c.bgSurface
                        ) {
                            MapRuntime.availableBasemaps.forEach { mode ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            mode.displayLabel,
                                            style = t.body,
                                            color = if (mode == basemap) c.accentPrimary else c.textPrimary
                                        )
                                    },
                                    onClick = {
                                        if (mode != basemap) {
                                            // 在切换前抓快照：新底图按这个中心、跨度和方位角打开
                                            mapHandle?.cameraSnapshot()?.let { initialCamera = it }
                                            basemap = mode
                                            BasemapPrefs.save(ctx, mode)
                                        }
                                        basemapMenu = false
                                    }
                                )
                            }
                        }
                    }
                    Spacer(Modifier.width(4.dp))
                    // 显示单位：地图上直接能切，不用退出去再点一次。
                    // 放顶栏是因为右下角那三个是"地图操作"，混进去反而更乱。
                    Text(
                        text = if (imperial) tr("英制") else tr("公制"),
                        style = t.caption,
                        fontSize = 11.sp,
                        color = c.accentPrimary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(c.bgSurface)
                            .clickable(onClickLabel = tr("切换显示单位"), onClick = onToggleUnits)
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    // 提示语占剩余宽度并允许省略：长语言下不把左侧标题挤没
                    Text(
                        tr("双指缩放 · 拖动平移"),
                        style = t.caption,
                        color = c.textHint,
                        fontSize = 9.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(0.8f)
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = tr("关闭地图"), tint = c.textSecondary)
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(mapH)
                ) {
                    MapSurface(
                        adsb = data,
                        me = me,
                        selectedIcao = selectedIcao,
                        onPick = { icao -> selectedIcao = if (selectedIcao == icao) null else icao },
                        basemap = basemap,
                        initialCamera = initialCamera,
                        modifier = Modifier.fillMaxSize(),
                        followHeading = followHeading,
                        onBearingChange = { mapBearing.value = it },
                        imperial = imperial,
                        labelExclusions = if (data.withPosition == 0) {
                            listOfNotNull(noTargetCardRect)
                        } else {
                            emptyList()
                        },
                        onHandle = { mapHandle = it },
                        coverage = if (coverageOn) coverage else null
                    )

                    if (data.withPosition == 0) {
                        // 不能居中：正中央是"我"的准星，说明会把它盖住。
                        // 也不能裸字压地图 —— 高德底图是浅色，主题的浅灰字会在路网上糊成一片。
                        // 挪到上方 + 自带白底卡片。
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 16.dp, start = 24.dp, end = 24.dp),
                            contentAlignment = Alignment.TopCenter
                        ) {
                            Surface(
                                color = Color(0xF2FFFFFF),
                                shape = RoundedCornerShape(8.dp),
                                // 卡片会盖住上方的距离圈标签：把它的实际位置量出来交给地图避让
                                modifier = Modifier.onGloballyPositioned {
                                    noTargetCardRect = it.boundsInRoot()
                                }
                            ) {
                                Text(
                                    tr("还没有带位置的目标。\n等奇偶位置报文配对成功，或授予定位权限后单帧即可定位。"),
                                    style = t.caption,
                                    color = Color(0xDD1A1A1A),
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                                )
                            }
                        }
                    }

                    Column(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 10.dp, bottom = 10.dp),
                        horizontalAlignment = Alignment.End,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        // 覆盖范围开关：打开后从这一刻开始累积；关掉只是隐藏图层
                        CoverageButton(active = coverageOn, onClick = onToggleCoverage)

                        // 重置：清空已积累的扇形与连线，立刻按当前目标重新开始
                        if (coverageOn) {
                            Box(
                                modifier = Modifier
                                    .height(30.dp)
                                    .background(c.bgSurface.copy(alpha = 0.85f), RoundedCornerShape(15.dp))
                                    .clickable(onClickLabel = tr("重置覆盖范围")) {
                                        coverage.reset()
                                        coverage.ingest(data.aircraft)
                                    }
                                    .padding(horizontal = 10.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(tr("重置"), style = t.caption, color = c.textSecondary, fontSize = 11.sp)
                            }
                        }

                        // 指北针：针始终指向地图北方，按一下把地图转回北朝上。
                        // 点击会关掉「朝向」—— 跟随模式每帧都会把 bearing 改回手机方位，
                        // 不关的话这次复位立刻被覆盖，按钮等于没反应。
                        NorthButton(bearing = { mapBearing.value }) {
                            followHeading = false
                            val h = mapHandle ?: return@NorthButton
                            // 已经朝北就不下发，免得点一下画面白抖一次
                            if (abs(h.bearing) < 0.5f) return@NorthButton
                            h.rotateTo(0f)
                        }

                        // 朝向开关：开启后地图随手机转，屏幕上方始终是手机朝向
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .background(
                                    if (followHeading) c.accentPrimary.copy(alpha = 0.92f)
                                    else c.bgSurface.copy(alpha = 0.85f),
                                    RoundedCornerShape(18.dp)
                                )
                                .clickable { followHeading = !followHeading },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = tr("朝向"),
                                style = t.caption,
                                color = if (followHeading) c.textOnAccent else c.textSecondary,
                                fontSize = 10.sp
                            )
                        }

                        if (me != null || canLocate) {
                            // 长按＝跟踪模式：每秒要一次最新位置。短按仍是"回到我"。
                            // 跟踪打开后按钮变实心并常亮，避免用户忘了它还在跑
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .background(
                                        if (trackingOn) c.accentPrimary.copy(alpha = 0.22f)
                                        else c.bgSurface.copy(alpha = 0.85f),
                                        RoundedCornerShape(18.dp)
                                    )
                                    .combinedClickable(
                                        onClickLabel = tr("回到我的位置"),
                                        onLongClickLabel = if (trackingOn) tr("关闭位置跟踪") else tr("开启位置跟踪"),
                                        onClick = {
                                            if (me != null) {
                                                // 回到我：强制搬运，不走"已在视野内就跳过"的判断
                                                mapHandle?.focusOn(me.lat, me.lon, force = true)
                                            } else if (canLocate) {
                                                onSetTracking(true)
                                            } else {
                                                requestLocationPermission()
                                            }
                                        },
                                        onLongClick = {
                                            if (!canLocate) {
                                                requestLocationPermission()
                                            } else {
                                                onSetTracking(!trackingOn)
                                            }
                                        }
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    if (trackingOn) Icons.Default.GpsFixed else Icons.Default.MyLocation,
                                    contentDescription = if (trackingOn) {
                                        tr("位置跟踪中（每秒更新），长按关闭")
                                    } else {
                                        tr("回到我的位置，长按开启位置跟踪")
                                    },
                                    tint = if (trackingOn || me != null) c.accentPrimary else c.textSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(color = c.borderSubtle)
                if (data.aircraft.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(listH)
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        data.aircraft.forEach { a ->
                            MapChip(
                                a = a,
                                selected = a.icao == selectedIcao,
                                imperial = imperial,
                                onClick = {
                                    selectedIcao = a.icao
                                    focusOn(a)
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 打开地图的入口。
 *
 * 地图是**主界面根节点上的覆盖层**而不是 Dialog：Dialog 的 window 在这版 Android 上
 * 拿不到整屏高度，底部列表始终被裁。覆盖层与主界面在同一棵 Compose 树里，尺寸可控。
 *
 * 用 CompositionLocal 而不是参数穿透：入口在 AdsbPanel 深处，中间隔着
 * PhoneLayout / TabContent，为一个回调改四处签名不划算。
 */
val LocalOpenAdsbMap = staticCompositionLocalOf<() -> Unit> { {} }

/**
 * 指北针按钮。
 *
 * 针始终指向**地图北方**：`bearing` 是屏幕正上方对应的地理方位，正北的屏幕角
 * 就是 `screenRotationDeg(0, bearing)`（与飞机、"我"的箭头共用一个函数）——
 * bearing=0 时朝上，bearing=90（东朝上）时朝左。
 *
 * 角度在绘制阶段从 [bearing] 读，相机每动一帧只重绘这根针。
 * 北半针实心、南半针淡出：不给方向做注释，靠形状区分哪头是北。
 */
@Composable
private fun NorthButton(bearing: () -> Float, onClick: () -> Unit) {
    val c = SdrTheme.colors
    Box(
        modifier = Modifier
            .size(36.dp)
            .background(c.bgSurface.copy(alpha = 0.85f), RoundedCornerShape(18.dp))
            .clickable(onClickLabel = tr("把地图转回北朝上"), onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(20.dp)) {
            rotate(screenRotationDeg(0f, bearing())) {
                val r = size.minDimension / 2f
                val halfW = r * 0.36f
                // 南半针先画，北半针盖在上层，交界处不会露出底色的缝
                drawPath(
                    Path().apply {
                        moveTo(center.x, center.y + r * 0.74f)
                        lineTo(center.x + halfW, center.y)
                        lineTo(center.x - halfW, center.y)
                        close()
                    },
                    c.textSecondary.copy(alpha = 0.45f)
                )
                drawPath(
                    Path().apply {
                        moveTo(center.x, center.y - r)
                        lineTo(center.x + halfW, center.y)
                        lineTo(center.x - halfW, center.y)
                        close()
                    },
                    c.accentPrimary
                )
            }
        }
    }
}

/**
 * 雷达覆盖范围开关。
 *
 * 图标自绘：一个扇形 + 一圈轮廓 + 一个采样点 —— material 自带图标里没有"覆盖范围"
 * 这一语义，用 Layers 或者 Place 都会被读成别的东西。
 */
@Composable
private fun CoverageButton(active: Boolean, onClick: () -> Unit) {
    val c = SdrTheme.colors
    Box(
        modifier = Modifier
            .size(36.dp)
            .background(
                if (active) c.accentPrimary.copy(alpha = 0.92f)
                else c.bgSurface.copy(alpha = 0.85f),
                RoundedCornerShape(18.dp)
            )
            .clickable(
                onClickLabel = if (active) tr("隐藏雷达覆盖范围") else tr("显示雷达覆盖范围"),
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(22.dp)) {
            val ink = if (active) c.textOnAccent else c.accentPrimary
            val r = size.minDimension / 2f - 1.dp.toPx()
            val box = Offset(center.x - r, center.y - r)
            val boxSize = Size(r * 2, r * 2)

            // 扇区：代表"这一段方位能收到"
            drawArc(
                color = ink.copy(alpha = 0.32f),
                startAngle = -55f, sweepAngle = 110f, useCenter = true,
                topLeft = box, size = boxSize
            )
            // 轮廓：整圈的接收边界
            drawArc(
                color = ink.copy(alpha = 0.85f),
                startAngle = 0f, sweepAngle = 360f, useCenter = false,
                topLeft = box, size = boxSize,
                style = Stroke(width = 1.2.dp.toPx())
            )
            // 采样点：一架被收到过的飞机
            drawCircle(ink, 1.6.dp.toPx(), Offset(center.x + r * 0.52f, center.y - r * 0.38f))
        }
    }
}

/** 底部列表项。 */
@Composable
private fun MapChip(a: Aircraft, selected: Boolean, imperial: Boolean, onClick: () -> Unit) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val accent = altitudeColor(a.altitudeFt)

    Column(
        modifier = Modifier
            .width(132.dp)
            .height(48.dp)
            .background(if (selected) c.bgSelected else c.bgSurface, RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 5.dp),
        verticalArrangement = Arrangement.Center
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(modifier = Modifier.size(6.dp).background(accent, RoundedCornerShape(3.dp)))
            Spacer(Modifier.width(5.dp))
            Text(
                a.callsign?.takeIf { it.isNotBlank() } ?: a.icao,
                style = t.body,
                fontSize = 12.sp,
                color = if (a.callsign != null) c.textPrimary else c.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Text(
            buildString {
                if (!a.hasPosition) {
                    // 只有地址没有坐标：地图上画不出来，这里必须说清楚，否则像是地图坏了
                    append(tr("无位置 · "))
                    append(Units.altitude(a.altitudeFt, imperial))
                } else {
                    append(Units.altitude(a.altitudeFt, imperial))
                    a.distanceKm?.let { append(" · ").append(Units.distance(it, imperial)) }
                }
            },
            style = t.caption,
            fontSize = 10.sp,
            color = c.textHint,
            maxLines = 1
        )
    }
}
