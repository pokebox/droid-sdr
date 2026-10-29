package cn.pokebox.droidsdr.ui.panel

import androidx.compose.foundation.Canvas
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import cn.pokebox.droidsdr.core.Aircraft
import cn.pokebox.droidsdr.core.AdsbState
import cn.pokebox.droidsdr.core.LatLon
import cn.pokebox.droidsdr.ui.theme.SdrColors
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * ADS-B 地图（全屏）。
 *
 * **不用地图 SDK**：构建离线，引 osmdroid / MapLibre 直接拉不下来；而这里真正要看的是
 * "飞机相对我在哪、往哪飞、航迹长什么样"，街道底图帮不上忙。所以自绘经纬网格 ——
 * 零依赖、断网可用、按 dpi 缩放。
 *
 * 交互与雷达图对齐：以「我」为中心画同心距离圆；可拖动、双指缩放；底部列表与地图联动，
 * 点列表把目标挪进视野并在其上方弹数据气泡。
 */
@Composable
fun AdsbMapOverlay(adsb: AdsbState, onDismiss: () -> Unit) {
    BackHandler { onDismiss() }
    val c = SdrTheme.colors
    val t = SdrTheme.type

    val data = adsb

    var selectedIcao by remember { mutableStateOf<String?>(null) }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    var viewport by remember { mutableStateOf<MapViewport?>(null) }

    val me = remember(data.receiverLat, data.receiverLon) {
        val lat = data.receiverLat
        val lon = data.receiverLon
        if (lat != null && lon != null) LatLon(lat, lon) else null
    }

    LaunchedEffect(canvasSize, me) {
        if (viewport == null && canvasSize.height > 0) {
            val center = me ?: fleetCenter(data) ?: LatLon(23.0, 113.9)
            viewport = MapViewport(center.lat, center.lon, canvasSize.height * KM_PER_DEG / DEFAULT_SPAN_KM)
        }
    }

    fun focusOn(a: Aircraft) {
        val lat = a.lat ?: return
        val lon = a.lon ?: return
        val vp = viewport ?: return
        val h = canvasSize.height
        val w = canvasSize.width
        if (h <= 0 || w <= 0) return
        val cosLat = max(cos(Math.toRadians(vp.centerLat)), 0.05)
        val x = w / 2f + (normalizeLonDelta(lon - vp.centerLon) * vp.scale * cosLat).toFloat()
        val y = h / 2f - ((lat - vp.centerLat) * vp.scale).toFloat()
        val inside = x > w * 0.15f && x < w * 0.85f && y > h * 0.15f && y < h * 0.85f
        if (!inside) viewport = vp.copy(centerLat = lat, centerLon = lon)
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
                        Text("飞机地图", style = t.title, color = c.textPrimary)
                        Text(
                            "${data.aircraft.size} 架 · 有位置 ${data.withPosition}" +
                                if (me == null) " · 未授权定位，以目标分布居中" else " · 以我为中心",
                            style = t.caption,
                            color = c.textHint,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Text("双指缩放 · 拖动平移", style = t.caption, color = c.textHint, fontSize = 9.sp)
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "关闭地图", tint = c.textSecondary)
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(mapH)
                        .onSizeChanged { if (canvasSize != it) canvasSize = it }
                ) {
                    val vp = viewport
                    if (vp != null) {
                        AdsbMapCanvas(
                            adsb = data,
                            me = me,
                            viewport = vp,
                            selectedIcao = selectedIcao,
                            onPick = { icao -> selectedIcao = if (selectedIcao == icao) null else icao },
                            onViewportChange = { viewport = it }
                        )
                    }

                    if (data.withPosition == 0) {
                        // 不能居中：正中央是"我"的准星，两段说明会把十字整个盖住。
                        // 挪到上方并限宽，既避开准星，也不会拉成横贯全屏的一行。
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 20.dp, start = 32.dp, end = 32.dp),
                            contentAlignment = Alignment.TopCenter
                        ) {
                            Text(
                                "还没有带位置的目标。\n等奇偶位置报文配对成功，或授予定位权限后单帧即可定位。",
                                style = t.caption,
                                color = c.textHint,
                                textAlign = TextAlign.Center
                            )
                        }
                    }

                    if (me != null && vp != null) {
                        IconButton(
                            onClick = { viewport = vp.copy(centerLat = me.lat, centerLon = me.lon) },
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(end = 10.dp, bottom = 10.dp)
                                .size(36.dp)
                                .background(c.bgSurface.copy(alpha = 0.85f), RoundedCornerShape(18.dp))
                        ) {
                            Icon(
                                Icons.Default.MyLocation,
                                contentDescription = "回到我的位置",
                                tint = c.accentPrimary,
                                modifier = Modifier.size(18.dp)
                            )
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

/** 地图视口：中心 + 缩放。scale 的单位是「像素/度纬度」。 */
private data class MapViewport(
    val centerLat: Double,
    val centerLon: Double,
    val scale: Double
)

private const val DEFAULT_SPAN_KM = 100.0

/** 公里 ↔ 纬度度数。所有距离换算都走这一个常量。 */
private const val KM_PER_DEG = 111.0

/** 缩放下限 = 一屏约 2000 km，上限 = 一屏约 2 km。 */
private const val MIN_SCALE = 30.0
private const val MAX_SCALE = 60_000.0

@Composable
private fun AdsbMapCanvas(
    adsb: AdsbState,
    me: LatLon?,
    viewport: MapViewport,
    selectedIcao: String?,
    onPick: (String) -> Unit,
    onViewportChange: (MapViewport) -> Unit
) {
    val c = SdrTheme.colors

    // pointerInput(Unit) 的 lambda 只在首次组合时创建，闭包里捕获的是当时的 viewport。
    // 之后 viewport 更新不会重建手势检测器，于是每次拖动都从旧中心起算 —— 表现就是
    // "拖不动 / 一松手被拉回中心"。必须通过 State 读最新值。
    val vpState = rememberUpdatedState(viewport)
    val liveAdsb = rememberUpdatedState(adsb)

    val gridColor = c.borderSubtle
    val labelPaint = remember {
        android.graphics.Paint().apply {
            isAntiAlias = true
            textAlign = android.graphics.Paint.Align.LEFT
        }
    }

    Canvas(
        modifier = Modifier
            .fillMaxSize()
            .background(c.bgSunken)
            .pointerInput(Unit) {
                detectTransformGestures { centroid, pan, zoom, _ ->
                    val vp = vpState.value
                    val w = size.width.toFloat()
                    val h = size.height.toFloat()
                    if (w <= 0f || h <= 0f) return@detectTransformGestures

                    val cosLat = max(cos(Math.toRadians(vp.centerLat)), 0.05)
                    // 以双指中心为锚点缩放：先算出该点对应的经纬度，缩放后再让它回到原位
                    val anchorLat = vp.centerLat - (centroid.y - h / 2f) / vp.scale
                    val anchorLon = vp.centerLon + (centroid.x - w / 2f) / (vp.scale * cosLat)

                    val newScale = (vp.scale * zoom).coerceIn(MIN_SCALE, MAX_SCALE)
                    var newLat = anchorLat + (centroid.y - h / 2f) / newScale
                    var newLon = anchorLon - (centroid.x - w / 2f) / (newScale * cosLat)

                    // 平移：手指往右拖，视野中心往左走
                    newLon -= pan.x / (newScale * cosLat)
                    newLat += pan.y / newScale

                    onViewportChange(
                        vp.copy(
                            centerLat = newLat.coerceIn(-85.0, 85.0),
                            centerLon = normalizeLon(newLon),
                            scale = newScale
                        )
                    )
                }
            }
            .pointerInput(Unit) {
                detectTapGestures { tap ->
                    val hit = hitTest(
                        liveAdsb.value, vpState.value, tap,
                        size.width.toFloat(), size.height.toFloat(), 34.dp.toPx()
                    )
                    if (hit != null) onPick(hit)
                }
            }
    ) {
        val w = size.width
        val h = size.height
        val cosLat = max(cos(Math.toRadians(viewport.centerLat)), 0.05).toFloat()

        fun px(lat: Double, lon: Double): Offset = Offset(
            x = w / 2f + (normalizeLonDelta(lon - viewport.centerLon) * viewport.scale * cosLat).toFloat(),
            y = h / 2f - ((lat - viewport.centerLat) * viewport.scale).toFloat()
        )

        // ---- 经纬网格 ----
        val visibleLat = h / viewport.scale
        val step = niceStep(visibleLat / 6)
        labelPaint.textSize = 9.sp.toPx()
        labelPaint.color = c.textTertiary.toArgb()

        val latFrom = viewport.centerLat - visibleLat / 2
        val latTo = viewport.centerLat + visibleLat / 2
        var latLine = kotlin.math.floor(latFrom / step) * step
        while (latLine <= latTo) {
            val y = px(latLine, viewport.centerLon).y
            drawLine(gridColor, Offset(0f, y), Offset(w, y), 1.dp.toPx())
            drawContext.canvas.nativeCanvas.drawText(
                formatLat(latLine), 6.dp.toPx(), y - 3.dp.toPx(), labelPaint
            )
            latLine += step
        }

        val visibleLon = w / (viewport.scale * cosLat)
        val lonFrom = viewport.centerLon - visibleLon / 2
        val lonTo = viewport.centerLon + visibleLon / 2
        var lonLine = kotlin.math.floor(lonFrom / step) * step
        while (lonLine <= lonTo) {
            val x = px(viewport.centerLat, lonLine).x
            drawLine(gridColor, Offset(x, 0f), Offset(x, h), 1.dp.toPx())
            drawContext.canvas.nativeCanvas.drawText(
                formatLon(lonLine), x + 3.dp.toPx(), 14.dp.toPx(), labelPaint
            )
            lonLine += step
        }

        // ---- 以我为中心的距离圆 ----
        if (me != null) {
            val mePx = px(me.lat, me.lon)
            // 圆环间距随缩放自适应：半个屏幕大约容纳 2.5 圈
            val halfScreenKm = (h / 2f) / viewport.scale * KM_PER_DEG
            val ringKm = niceDistance(halfScreenKm / 2.5)
            val ringColor = c.borderDefault
            val dash = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx()))

            var i = 1
            while (i <= 6) {
                val rKm = ringKm * i
                val rPx = (rKm / KM_PER_DEG * viewport.scale).toFloat()
                if (rPx > h * 0.78f) break
                drawCircle(
                    color = ringColor,
                    radius = rPx,
                    center = mePx,
                    style = Stroke(width = 1.dp.toPx(), pathEffect = dash)
                )
                // 标注挂在圆的正上方，避开中心的准星
                labelPaint.color = c.textTertiary.toArgb()
                drawContext.canvas.nativeCanvas.drawText(
                    "${rKm.roundToInt()} km",
                    mePx.x + 4.dp.toPx(),
                    mePx.y - rPx + 11.dp.toPx(),
                    labelPaint
                )
                i++
            }
        }

        // ---- 我的位置：准星 + 空心环，不与飞机混淆 ----
        if (me != null) {
            val p = px(me.lat, me.lon)
            val arm = 9.dp.toPx()
            val ring = 7.dp.toPx()
            drawCircle(
                color = c.accentPrimary.copy(alpha = 0.9f),
                radius = ring,
                center = p,
                style = Stroke(width = 1.5.dp.toPx())
            )
            drawLine(c.accentPrimary, Offset(p.x - arm, p.y), Offset(p.x + arm, p.y), 1.5.dp.toPx())
            drawLine(c.accentPrimary, Offset(p.x, p.y - arm), Offset(p.x, p.y + arm), 1.5.dp.toPx())
            labelPaint.color = c.accentPrimary.toArgb()
            drawContext.canvas.nativeCanvas.drawText(
                "我", p.x + ring + 3.dp.toPx(), p.y + 4.dp.toPx(), labelPaint
            )
        }

        // ---- 航迹 + 飞机 ----
        val plane = aircraftPath(1f)
        val planeSize = 7.5.dp.toPx()

        adsb.aircraft.forEach { a ->
            val lat = a.lat ?: return@forEach
            val lon = a.lon ?: return@forEach

            val trail = a.trail
            if (trail.size >= 2) {
                val color = altitudeColor(a.altitudeFt)
                for (i in 1 until trail.size) {
                    val p0 = px(trail[i - 1].lat, trail[i - 1].lon)
                    val p1 = px(trail[i].lat, trail[i].lon)
                    val fade = 0.15f + 0.55f * (i.toFloat() / trail.size)
                    drawLine(
                        color = color.copy(alpha = fade),
                        start = p0,
                        end = p1,
                        strokeWidth = 1.5.dp.toPx(),
                        cap = StrokeCap.Round
                    )
                }
            }

            val p = px(lat, lon)
            val color = altitudeColor(a.altitudeFt)
            val track = a.trackDeg
            if (track != null) {
                withTransform({
                    translate(p.x, p.y)
                    rotate(track, Offset.Zero)
                    scale(planeSize, planeSize, Offset.Zero)
                }) {
                    drawPath(plane, color)
                }
            } else {
                drawCircle(color, 3.dp.toPx(), p)
            }

            if (a.icao == selectedIcao) {
                drawCircle(
                    color = c.accentPrimary,
                    radius = planeSize + 7.dp.toPx(),
                    center = p,
                    style = Stroke(width = 1.5.dp.toPx())
                )
                drawCallout(a, p, planeSize, c, labelPaint)
            }
        }

        // ---- 比例尺 ----
        val kmPerPx = KM_PER_DEG / viewport.scale
        val barKm = niceDistance(kmPerPx * w * 0.25)
        val barPx = (barKm / kmPerPx).toFloat()
        val y0 = h - 22.dp.toPx()
        val x0 = w - barPx - 16.dp.toPx()
        drawLine(c.textTertiary, Offset(x0, y0), Offset(x0 + barPx, y0), 2.dp.toPx())
        drawLine(c.textTertiary, Offset(x0, y0 - 4.dp.toPx()), Offset(x0, y0 + 4.dp.toPx()), 2.dp.toPx())
        drawLine(c.textTertiary, Offset(x0 + barPx, y0 - 4.dp.toPx()), Offset(x0 + barPx, y0 + 4.dp.toPx()), 2.dp.toPx())
        labelPaint.color = c.textTertiary.toArgb()
        drawContext.canvas.nativeCanvas.drawText("${barKm.roundToInt()} km", x0, y0 - 7.dp.toPx(), labelPaint)
    }
}

/** 选中飞机的数据气泡：画在图标上方，两行。 */
private fun DrawScope.drawCallout(
    a: Aircraft,
    center: Offset,
    planeSize: Float,
    c: SdrColors,
    paint: android.graphics.Paint
) {
    val title = a.callsign?.takeIf { it.isNotBlank() } ?: a.icao
    val sub = buildString {
        append(a.altitudeFt?.let { if (it >= 18_000) "FL${it / 100}" else "${it}ft" } ?: "高度—")
        a.groundSpeedKt?.let { append(" · ${it}kt") }
        a.trackDeg?.let { append(" · ${it.roundToInt()}°") }
    }

    paint.textSize = 10.sp.toPx()
    val w1 = paint.measureText(title)
    paint.textSize = 9.sp.toPx()
    val w2 = paint.measureText(sub)

    val pad = 6.dp.toPx()
    val boxW = max(w1, w2) + pad * 2
    val boxH = 30.dp.toPx()
    val above = center.y - planeSize - 8.dp.toPx() - boxH
    // 贴近顶部时翻到飞机下方，避免被裁掉
    val boxY = if (above < 4.dp.toPx()) center.y + planeSize + 8.dp.toPx() else above
    val boxX = (center.x - boxW / 2).coerceIn(4.dp.toPx(), size.width - boxW - 4.dp.toPx())

    drawRoundRect(
        color = Color(0xE61A2029),
        topLeft = Offset(boxX, boxY),
        size = Size(boxW, boxH),
        cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx())
    )
    drawRoundRect(
        color = c.accentPrimary.copy(alpha = 0.6f),
        topLeft = Offset(boxX, boxY),
        size = Size(boxW, boxH),
        cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
        style = Stroke(width = 1.dp.toPx())
    )

    paint.textSize = 10.sp.toPx()
    paint.color = c.textPrimary.toArgb()
    drawContext.canvas.nativeCanvas.drawText(title, boxX + pad, boxY + 13.dp.toPx(), paint)
    paint.textSize = 9.sp.toPx()
    paint.color = c.textSecondary.toArgb()
    drawContext.canvas.nativeCanvas.drawText(sub, boxX + pad, boxY + 25.dp.toPx(), paint)
    paint.color = c.textTertiary.toArgb()
}

/** 底部列表项。 */
@Composable
private fun MapChip(a: Aircraft, selected: Boolean, onClick: () -> Unit) {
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
                append(a.altitudeFt?.let { if (it >= 18_000) "FL${it / 100}" else "${it}ft" } ?: "—")
                a.distanceKm?.let { append(" · ${it.roundToInt()}km") }
            },
            style = t.caption,
            fontSize = 10.sp,
            color = c.textHint,
            maxLines = 1
        )
    }
}

/** 屏幕上点中最近的飞机：距离小于 [radiusPx] 才算，多个命中取最近。 */
private fun hitTest(
    adsb: AdsbState,
    vp: MapViewport,
    tap: Offset,
    w: Float,
    h: Float,
    radiusPx: Float
): String? {
    if (w <= 0f || h <= 0f) return null
    val cosLat = max(cos(Math.toRadians(vp.centerLat)), 0.05)
    var best: String? = null
    var bestDist = radiusPx
    adsb.aircraft.forEach { a ->
        val lat = a.lat ?: return@forEach
        val lon = a.lon ?: return@forEach
        val x = w / 2f + (normalizeLonDelta(lon - vp.centerLon) * vp.scale * cosLat).toFloat()
        val y = h / 2f - ((lat - vp.centerLat) * vp.scale).toFloat()
        val d = kotlin.math.hypot(tap.x - x, tap.y - y)
        if (d < bestDist) {
            bestDist = d
            best = a.icao
        }
    }
    return best
}

private fun fleetCenter(adsb: AdsbState): LatLon? {
    var minLat = Double.MAX_VALUE
    var maxLat = -Double.MAX_VALUE
    var minLon = Double.MAX_VALUE
    var maxLon = -Double.MAX_VALUE
    var n = 0
    adsb.aircraft.forEach {
        val lat = it.lat ?: return@forEach
        val lon = it.lon ?: return@forEach
        minLat = min(minLat, lat); maxLat = max(maxLat, lat)
        minLon = min(minLon, lon); maxLon = max(maxLon, lon)
        n++
    }
    if (n == 0) return null
    return LatLon((minLat + maxLat) / 2, (minLon + maxLon) / 2)
}

/** 跨 180° 经线时把差值折回 [-180, 180]，否则地图会横跳一整圈。 */
private fun normalizeLonDelta(d: Double): Double = when {
    d > 180.0 -> d - 360.0
    d < -180.0 -> d + 360.0
    else -> d
}

private fun normalizeLon(lon: Double): Double {
    var v = lon
    while (v > 180.0) v -= 360.0
    while (v < -180.0) v += 360.0
    return v
}

/** 网格步长取 1/2/5 × 10ⁿ 里最接近目标值的那个，避免出现 0.037° 这种刻度。 */
private fun niceStep(target: Double): Double {
    if (target <= 0) return 0.01
    val exp = kotlin.math.floor(kotlin.math.log10(target))
    val base = Math.pow(10.0, exp)
    val n = target / base
    val mult = when {
        n < 1.5 -> 1.0
        n < 3.5 -> 2.0
        n < 7.5 -> 5.0
        else -> 10.0
    }
    return mult * base
}

/** 比例尺长度取 1/2/5 × 10ⁿ km。 */
private fun niceDistance(target: Double): Double {
    if (target <= 0) return 10.0
    val exp = kotlin.math.floor(kotlin.math.log10(target))
    val base = Math.pow(10.0, exp)
    val n = target / base
    val mult = when {
        n < 1.5 -> 1.0
        n < 3.5 -> 2.0
        n < 7.5 -> 5.0
        else -> 10.0
    }
    return mult * base
}

private fun formatLat(lat: Double): String =
    "%.2f°%s".format(abs(lat), if (lat >= 0) "N" else "S")

private fun formatLon(lon: Double): String =
    "%.2f°%s".format(abs(lon), if (lon >= 0) "E" else "W")

/** 高度配色与雷达一致：低空绿、中空橙、高空蓝。 */
private fun altitudeColor(altFt: Int?): Color = when {
    altFt == null -> Color(0xFF8B949E)
    altFt < 10_000 -> Color(0xFF7EE787)
    altFt < 25_000 -> Color(0xFFFFA657)
    else -> Color(0xFF58A6FF)
}
