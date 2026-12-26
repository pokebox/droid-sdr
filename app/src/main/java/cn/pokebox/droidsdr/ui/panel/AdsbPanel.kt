package cn.pokebox.droidsdr.ui.panel

import cn.pokebox.droidsdr.BuildConfig
import android.Manifest
import android.content.Context
import android.content.res.Configuration
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.Flight
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.pokebox.droidsdr.core.Aircraft
import cn.pokebox.droidsdr.core.AircraftClass
import cn.pokebox.droidsdr.core.AircraftSprites
import cn.pokebox.droidsdr.core.AircraftTypes
import cn.pokebox.droidsdr.core.FADE_START_MS
import cn.pokebox.droidsdr.core.AdsbEngine
import cn.pokebox.droidsdr.core.AdsbState
import cn.pokebox.droidsdr.core.ConnectionState
import cn.pokebox.droidsdr.core.SdrController
import cn.pokebox.droidsdr.core.SdrUiState
import cn.pokebox.droidsdr.core.SourceKind
import cn.pokebox.droidsdr.core.Units
import cn.pokebox.droidsdr.ui.theme.NumericFontFamily
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.roundToInt
import cn.pokebox.droidsdr.core.i18n.tr

/**
 * ADS-B 飞机列表。
 *
 * 三块内容，按"先看什么"排序：
 * 1. 状态条 —— 解没解出来、有多少架（决定要不要调天线/增益）；
 * 2. 雷达图 —— 飞机在哪个方位（有定位权限时才画）；
 * 3. 列表 —— 具体每架的高度/速度/距离。
 */
@Composable
fun AdsbPanel(
    state: SdrUiState,
    controller: SdrController,
    modifier: Modifier = Modifier
) {
    val adsb by controller.adsb.state.collectAsStateWithLifecycle()
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val ctx = LocalContext.current
    val openAdsbMap = LocalOpenAdsbMap.current

    var hasLocation by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                    PackageManager.PERMISSION_GRANTED
        )
    }
    val locLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        hasLocation = result.values.any { it }
        if (hasLocation) controller.pushCachedLocation()
    }
    LaunchedEffect(hasLocation, adsb.enabled) {
        if (hasLocation && adsb.enabled) controller.pushCachedLocation()
    }

    Column(modifier = modifier.fillMaxSize()) {
        // ---- 状态条 ----
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                Icons.Default.Flight,
                contentDescription = null,
                tint = if (adsb.enabled) c.accentPrimary else c.textTertiary,
                modifier = Modifier.size(16.dp)
            )
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (adsb.enabled) tr("ADS-B 解码中 · 1090 MHz") else tr("ADS-B 未启用"),
                    style = t.body,
                    fontWeight = FontWeight.Medium,
                    color = if (adsb.enabled) c.textPrimary else c.textSecondary
                )
                Text(
                    text = if (adsb.enabled) {
                        tr("{n} 架 · {fps} 帧/秒 · 候选 {cand}/秒 · 有位置 {pos}", "n" to adsb.aircraft.size, "fps" to adsb.framesPerSec, "cand" to adsb.candidatesPerSec, "pos" to adsb.withPosition)
                    } else {
                        tr("开启后切换至 1090 MHz 并占用全带宽")
                    },
                    style = t.caption,
                    color = c.textHint,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Switch(
                checked = adsb.enabled,
                onCheckedChange = { on ->
                    // 与 enterAdsbMode 保持一致：debug 版允许无设备预览
                    if (on && state.connection != ConnectionState.Connected &&
                        !BuildConfig.DEBUG
                    ) {
                        controller.toast(tr("请先连接 SDR 设备"))
                    } else {
                        controller.setAdsbEnabled(on)
                    }
                }
            )
        }

        // 本振偏移：把零中频残余直流从信号中心挪开（本振 +500k 时信号落在瀑布左侧 500k）。
        // 仅对采样率档位能覆盖偏移后带宽的源显示；信号本身仍在 1090 MHz，解码结果不变。
        val canOffset = state.source.kind.adsbRateForOffset(SourceKind.ADSB_LO_OFFSET_HZ) > 0
        if (adsb.enabled && canOffset) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    tr("本振偏移"),
                    style = t.caption,
                    color = c.textHint,
                    modifier = Modifier.weight(1f)
                )
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .background(c.bgSunken)
                        .padding(2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val step = SourceKind.ADSB_LO_OFFSET_HZ
                    AdsbOffsetSegment("-500 kHz", state.adsbOffsetHz == -step) {
                        controller.setAdsbOffsetHz(-step)
                    }
                    AdsbOffsetSegment(tr("居中"), state.adsbOffsetHz == 0) {
                        controller.setAdsbOffsetHz(0)
                    }
                    AdsbOffsetSegment("+500 kHz", state.adsbOffsetHz == step) {
                        controller.setAdsbOffsetHz(step)
                    }
                }
            }
        }

        // 采样率不对是"一条都解不出"最常见的原因，而且和信号弱的表现一模一样。
        // 不明确提示的话，用户会一直去调天线和增益。
        if (adsb.enabled && !adsb.stats.rateOk) {
            Text(
                text = tr("采样率低于 2 MSPS，解调器无法工作；请选择 2 MSPS 或更高档位。"),
                style = t.caption,
                color = c.warning,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp)
            )
        }

        adsb.error?.let {
            Text(
                text = it,
                style = t.caption,
                color = c.danger,
                modifier = Modifier.padding(horizontal = 12.dp)
            )
        }

        if (!adsb.enabled) {
            EmptyHint(
                connection = state.connection,
                onStart = { controller.enterAdsbMode() },
                modifier = Modifier.fillMaxSize()
            )
            return@Column
        }

        HorizontalDivider(color = c.borderSubtle)

        // ---- 雷达图 ----
        val receiverReady = adsb.receiverLat != null && adsb.receiverLon != null
        if (receiverReady) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                // 圆形雷达用正方形最省地方：高度跟着宽度走。
                // 手机竖屏封顶 190dp —— 260dp 时雷达一个人占掉大半个面板，
                // 下面的飞机列表直接被挤没了。
                val cap = if (LocalConfiguration.current.screenWidthDp >= 600) 260.dp else 190.dp
                RadarView(
                    adsb = adsb,
                    imperial = state.imperialUnits,
                    onUnitChange = { controller.setImperialUnits(it) },
                    onClick = openAdsbMap,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(maxWidth.coerceAtMost(cap))
                )
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClickLabel = tr("打开地图"), onClick = openAdsbMap)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    tr("授予定位权限后可显示方位与距离"),
                    style = t.caption,
                    color = c.textHint,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = {
                    locLauncher.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_COARSE_LOCATION,
                            Manifest.permission.ACCESS_FINE_LOCATION
                        )
                    )
                }) {
                    Icon(Icons.Default.MyLocation, contentDescription = null, modifier = Modifier.size(14.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(tr("定位"), style = t.label)
                }
            }
        }

        // ---- 列表 ----
        if (adsb.aircraft.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = tr("还没有解出报文。\n检查天线是否接在 1090 MHz 端口，并适当提高 LNA/VGA 增益。"),
                    style = t.caption,
                    color = c.textHint
                )
            }
        } else {
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                items(adsb.aircraft, key = { it.icao }) { a ->
                    AircraftRow(
                        aircraft = a,
                        selected = a.icao == adsb.selectedIcao,
                        imperial = state.imperialUnits,
                        onClick = { controller.adsb.select(a.icao) }
                    )
                    HorizontalDivider(color = c.borderSubtle)
                }
            }
        }
    }

    // ---- 详情 ----
    val selected = adsb.selected
    if (selected != null) {
        AircraftSheet(
            aircraft = selected,
            imperial = state.imperialUnits,
            onDismiss = { controller.adsb.select(null) }
        )
    }
}

@Composable
private fun EmptyHint(
    connection: ConnectionState,
    onStart: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Column(
        modifier = modifier.padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = tr("ADS-B：航空器每秒广播的公开数据，含航班号、高度、位置、速度。"),
            style = t.caption,
            color = c.textHint
        )
        Spacer(Modifier.height(16.dp))
        OutlinedButton(onClick = onStart, enabled = connection == ConnectionState.Connected) {
            Text(
                if (connection == ConnectionState.Connected) tr("开启 ADS-B 解码") else tr("请先连接设备"),
                style = t.label
            )
        }
    }
}

@Composable
private fun AircraftRow(
    aircraft: Aircraft,
    selected: Boolean,
    imperial: Boolean,
    onClick: () -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val bg = if (selected) c.bgSelected else Color.Transparent

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = aircraft.callsign?.takeIf { it.isNotBlank() } ?: "—",
                    style = t.body,
                    fontWeight = FontWeight.Medium,
                    color = if (aircraft.callsign != null) c.textPrimary else c.textTertiary,
                    maxLines = 1
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    text = aircraft.icao,
                    style = t.freqSmall,
                    color = c.textTertiary
                )
                aircraft.category?.let {
                    Spacer(Modifier.width(6.dp))
                    // 类别文案可能很长（"A7 旋翼机（直升机）"），窄屏上要能被压掉尾巴，
                    // 否则会把距离那一列挤出屏幕
                    Text(
                        "· $it",
                        style = t.caption,
                        color = c.textHint,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                }
            }
            Text(
                text = buildString {
                    // 航司放最前：同一高度上有十几架目标时，"这是谁在飞"比海拔更有用
                    aircraft.airlineInfo?.name?.let { append(it).append(" · ") }
                    append(Units.altitude(aircraft.altitudeFt, imperial))
                    aircraft.groundSpeedKt?.let { append(" · ").append(Units.speed(it, imperial)) }
                    aircraft.verticalRateFpm?.takeIf { it != 0 }?.let {
                        append(" ").append(Units.verticalRateShort(it, imperial))
                    }
                    aircraft.trackDeg?.let { append(" · ${it.roundToInt()}°") }
                },
                style = t.caption,
                color = c.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }

        Column(horizontalAlignment = Alignment.End) {
            Text(
                text = aircraft.distanceKm?.let { Units.distance(it, imperial) }
                    ?: if (aircraft.hasPosition) tr("有位置") else "—",
                style = t.label,
                color = if (aircraft.hasPosition) c.accentPrimary else c.textTertiary
            )
            Text(
                text = aircraft.bearingDeg?.let { "${it.roundToInt()}°" }
                    ?: tr("{n} 帧", "n" to aircraft.messages),
                style = t.caption,
                color = c.textHint
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AircraftSheet(aircraft: Aircraft, imperial: Boolean, onDismiss: () -> Unit) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheet,
        containerColor = c.bgSurface
    ) {
        Column(modifier = Modifier.padding(start = 20.dp, end = 20.dp, bottom = 28.dp)) {
            Text(
                text = aircraft.callsign?.takeIf { it.isNotBlank() } ?: aircraft.icao,
                style = t.title,
                color = c.textPrimary
            )
            Text(
                text = listOfNotNull(
                    "ICAO ${aircraft.icao}",
                    aircraft.category,
                    if (aircraft.onGround) tr("地面") else null
                ).joinToString(" · "),
                style = t.caption,
                color = c.textHint
            )

            Spacer(Modifier.height(16.dp))
            // 和地图上的信息卡保持一致：航司、机型这两项 ADS-B 报文里没有，
            // 是靠呼号前缀 + 离线机型库查出来的，主界面同样需要它们才知道"这是谁在飞"。
            DetailRow(tr("航空公司"), AircraftTypes.airlineLabel(aircraft))
            DetailRow(tr("机型"), AircraftTypes.typeLabel(aircraft))
            aircraft.registration?.let { DetailRow(tr("注册号"), it) }
            DetailRow(tr("类别"), aircraft.kindLabel)
            DetailRow(tr("高度"), Units.altitudeDetail(aircraft.altitudeFt, imperial))
            DetailRow(tr("地速"), Units.speed(aircraft.groundSpeedKt, imperial))
            DetailRow(tr("航迹"), aircraft.trackDeg?.let { "${it.roundToInt()}°" } ?: "—")
            DetailRow(tr("垂直速率"), Units.verticalRate(aircraft.verticalRateFpm, imperial))
            DetailRow(tr("距离"), Units.distance(aircraft.distanceKm, imperial))
            DetailRow(tr("方位"), aircraft.bearingDeg?.let { "${it.roundToInt()}°" } ?: "—")
            DetailRow(tr("应答机"), aircraft.squawk ?: "—")
            DetailRow(
                tr("位置"),
                if (aircraft.lat != null && aircraft.lon != null) {
                    "%.4f, %.4f".format(aircraft.lat, aircraft.lon)
                } else {
                    "—"
                }
            )
            DetailRow(tr("信号"), aircraft.signalLabel)
            DetailRow(tr("累计"), tr("{n} 帧", "n" to aircraft.messages))
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label,
            style = t.caption,
            color = c.textHint,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.widthIn(min = 76.dp).padding(end = 8.dp)
        )
        Text(
            value,
            style = t.body,
            color = c.textPrimary,
            fontFamily = NumericFontFamily,
            modifier = Modifier.weight(1f)
        )
    }
}

/**
 * 极坐标雷达。
 *
 * 半径按"最远的一架飞机"自适应，下限 20 km —— 附近只有一架飞机时，
 * 固定标尺会把它顶到圆环边上，看不出远近。
 *
 * 支持两种朝向：**跟随手机**（屏幕上边 = 手机指向的方位）与**北向上**。
 * 前者看"我面前这架飞机在哪"，后者看"全局态势"，各有用途，所以做成可切。
 *
 * 点击雷达打开全屏地图 —— 地图就是这张图的放大版，做成同一个入口比在
 * 状态条另放一个地图图标更符合直觉。注意右上角的朝向按钮要留在最上层，
 * 否则点它会连带打开地图。
 */
@Composable
private fun RadarView(
    adsb: AdsbState,
    imperial: Boolean,
    onUnitChange: (Boolean) -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val ringColor = c.borderSubtle
    val axisColor = c.borderSubtle

    // 没有磁力计/旋转矢量传感器的机器上 heading 一直是 null，自然退回北向上
    val headingState = rememberDeviceHeading()
    var followDevice by rememberSaveable { mutableStateOf(true) }

    val maxKm = max(adsb.maxDistanceKm ?: 20.0, 20.0)
    val radarGlyphs = remember { AircraftClass.values().associateWith { aircraftGlyph(it, 1f) } }
    // 有目标失联时每 500 ms 重绘一次，否则淡出会在数据停更的那一刻冻住
    var fadeTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(adsb) {
        while (true) {
            val t = android.os.SystemClock.elapsedRealtime()
            if (adsb.aircraft.none { t - it.lastSeenMs > FADE_START_MS }) break
            fadeTick++
            kotlinx.coroutines.delay(500)
        }
    }

    Column(modifier = modifier) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                // 高度交给外层（调用处按宽度给了正方形）。原来写死 112dp，
                // 平板上一块 1000px 宽的屏只分到 112，圆圈缩成一个小点。
                .weight(1f)
                .clickable(onClickLabel = tr("打开地图"), onClick = onClick)
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                // 在 draw 里读 heading：传感器 16 Hz 更新时只触发重绘，不会重组整个面板
                fadeTick   // 建立对淡出节拍的依赖
                val follow = followDevice && headingState.value != null
                val heading = if (follow) headingState.value ?: 0f else 0f

                val cx = size.width / 2f
                val cy = size.height / 2f
                val radius = min(cx, cy) - 14.dp.toPx()

                // 整张图逆时针转 heading：手机朝东时，东边的飞机就转到了屏幕上方
                withTransform({ rotate(-heading, Offset(cx, cy)) }) {
                    for (i in 1..3) {
                        drawCircle(
                            color = ringColor,
                            radius = radius * i / 3f,
                            center = Offset(cx, cy),
                            style = Stroke(width = 1.dp.toPx())
                        )
                    }
                    drawLine(axisColor, Offset(cx - radius, cy), Offset(cx + radius, cy), 1.dp.toPx())
                    drawLine(axisColor, Offset(cx, cy - radius), Offset(cx, cy + radius), 1.dp.toPx())

                    // 正北标记：一个朝上的小三角，随整张图一起转
                    val nTip = cy - radius
                    val nPath = Path().apply {
                        moveTo(cx, nTip - 5.dp.toPx())
                        lineTo(cx - 4.dp.toPx(), nTip + 1.dp.toPx())
                        lineTo(cx + 4.dp.toPx(), nTip + 1.dp.toPx())
                        close()
                    }
                    drawPath(nPath, c.accentPrimary.copy(alpha = 0.75f))

                    // 实心剪影把整个 2×planeSize 的方框填满，比之前的笔画版本视觉上重得多，
                    // 所以尺寸压到 4.6dp（图标约 9dp 宽），在雷达圈里才不挤
                    val planeSize = 4.6.dp.toPx()
                    // 与引擎的 lastSeenMs 同源（elapsedRealtime），不能用墙钟
                    val nowMs = android.os.SystemClock.elapsedRealtime()
                    adsb.aircraft.forEach { a ->
                        val brg = a.bearingDeg ?: return@forEach
                        val d = a.distanceKm ?: return@forEach
                        val rad = Math.toRadians(brg.toDouble())
                        val r = (d / maxKm).coerceIn(0.0, 1.0).toFloat() * radius
                        val x = cx + sin(rad).toFloat() * r
                        val y = cy - cos(rad).toFloat() * r
                        val color = altitudeColor(a.altitudeFt)
                        val alpha = a.fadeAlpha(nowMs)
                        val cls = a.iconClass
                        val glyph = cls?.let { radarGlyphs[it] }

                        // 三条规则，按信息量从少到多：
                        // 机型未知 → 红点；有机型没航迹 → 圆点（朝上的机头会被读成"在往北飞"）；
                        // 都有 → 按机型大类画轮廓。
                        val track = a.trackDeg
                        if (cls == null) {
                            drawCircle(RadarUnknownDot.copy(alpha = alpha), 2.5.dp.toPx(), Offset(x, y))
                        } else if (track != null) {
                            val sprite = AircraftSprites.of(cls)
                            if (sprite != null) {
                                val side = (planeSize * 2f * sprite.scale).roundToInt().coerceAtLeast(4)
                                withTransform({
                                    translate(x, y)
                                    rotate(track, Offset.Zero)
                                }) {
                                    // 雷达底色是深色，不需要白边
                                    drawImage(
                                        image = sprite.image,
                                        srcOffset = sprite.src,
                                        srcSize = sprite.size,
                                        dstOffset = IntOffset(-side / 2, -side / 2),
                                        dstSize = IntSize(side, side),
                                        colorFilter = ColorFilter.tint(
                                            color.copy(alpha = alpha), BlendMode.SrcIn
                                        )
                                    )
                                }
                            } else if (glyph != null) {
                                withTransform({
                                    translate(x, y)
                                    rotate(track, Offset.Zero)
                                    scale(planeSize, planeSize, Offset.Zero)
                                }) {
                                    // 图集没加载完时退回矢量剪影
                                    glyph.soft?.let {
                                        drawPath(it, color.copy(alpha = alpha * GLYPH_SOFT_ALPHA))
                                    }
                                    drawPath(glyph.main, color.copy(alpha = alpha))
                                }
                            }
                        } else {
                            drawCircle(color.copy(alpha = alpha), 2.5.dp.toPx(), Offset(x, y))
                        }

                        if (a.icao == adsb.selectedIcao) {
                            drawCircle(
                                color = c.accentPrimary,
                                radius = planeSize + 4.dp.toPx(),
                                center = Offset(x, y),
                                style = Stroke(width = 1.dp.toPx())
                            )
                        }
                    }
                }
            }

            IconButton(
                onClick = { followDevice = !followDevice },
                modifier = Modifier.align(Alignment.TopEnd).size(30.dp),
                enabled = headingState.value != null
            ) {
                Icon(
                    Icons.Default.Explore,
                    contentDescription = if (followDevice) tr("切换到北向上") else tr("切换到跟随手机"),
                    tint = when {
                        headingState.value == null -> c.textDisabled
                        followDevice -> c.accentPrimary
                        else -> c.textTertiary
                    },
                    modifier = Modifier.size(16.dp)
                )
            }
        }

        // 原来三样（半径 / 姿态 / 图例）挤在同一行，窄屏上直接重叠成一坨。
        // 现在拆两行：上行是"这一刻的尺度"，下行是"图例 + 显示单位"。
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(tr("半径 ") + Units.ringLabel(maxKm, imperial), style = t.caption, color = c.textHint)
            Text(
                text = when {
                    headingState.value == null -> tr("无姿态传感器 · 北向上")
                    followDevice -> tr("跟随手机")
                    else -> tr("北向上")
                },
                style = t.caption,
                color = if (followDevice && headingState.value != null) c.accentPrimary else c.textHint
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 图例占满剩余宽度并允许换行：长语言（德/俄/泰…）下不再把 "7.6 km" 挤成两行，
            // 也不会反过来把单位开关顶出屏幕。
            AltitudeLegend(imperial = imperial, modifier = Modifier.weight(1f))
            // 单位开关从这里往右挪了一格：原来紧贴 ADS-B 开关，拇指很容易点到旁边去
            UnitToggle(imperial = imperial, onChange = onUnitChange)
        }
    }
}

/**
 * 设备方位角（0 = 正北，顺时针）。
 *
 * 用 `TYPE_ROTATION_VECTOR`：它已经把加速度计、磁力计、陀螺仪融合成绝对方位，
 * 平放和手持都能用（纯陀螺仪积分会漂，不适合这里）。没有这个传感器的机器
 * 返回的 State 一直是 null，界面自动退回"北向上"。
 *
 * 返回 State 而不是 Float：传感器是 16 Hz，用 State 可以让读取方在 draw 阶段
 * 只重绘、不重组。
 */
@Composable
internal fun rememberDeviceHeading(): State<Float?> {
    val ctx = LocalContext.current
    val orientation = LocalConfiguration.current.orientation
    val state = remember { mutableStateOf<Float?>(null) }

    DisposableEffect(ctx, orientation) {
        val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val sensor = sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        if (sm == null || sensor == null) {
            onDispose { }
        } else {
            val listener = object : SensorEventListener {
                private val rot = FloatArray(9)
                private val ori = FloatArray(3)

                override fun onSensorChanged(event: SensorEvent) {
                    SensorManager.getRotationMatrixFromVector(rot, event.values)
                    SensorManager.getOrientation(rot, ori)
                    var deg = Math.toDegrees(ori[0].toDouble()).toFloat()
                    // 横屏时屏幕的"上边"是设备的侧边，方位要补 90°
                    if (orientation == Configuration.ORIENTATION_LANDSCAPE) { deg += 90f }
                    deg %= 360f
                    if (deg < 0) { deg += 360f }
                    state.value = deg
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
            sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
            onDispose { sm.unregisterListener(listener) }
        }
    }
    return state
}

/** 机型未知目标的颜色：与高度色区分开，表示"机型未知"。 */
private val RadarUnknownDot = Color(0xFFE53935)

/**
 * 高度配色图例。
 *
 * 原来只写 "● <10k ft  ● <25k ft  ● ≥25k ft"，圆点和文字都跟含义脱节：
 * 用户不知道这三个颜色指的是**飞机高度**，也不知道颜色出现在哪儿。
 * 现在前面加"高度"两个字，圆点直接用 [altitudeColor] 的真实颜色画出来。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AltitudeLegend(imperial: Boolean, modifier: Modifier = Modifier) {
    val c = SdrTheme.colors
    val bands = Units.altitudeBands(imperial)
    // 用 FlowRow：放不下时整项折到下一行，单个标签（如 "7.6 km"）永远不会被挤断。
    FlowRow(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            tr("高度"),
            style = SdrTheme.type.caption,
            color = c.textHint,
            fontSize = 10.sp,
            maxLines = 1,
            softWrap = false
        )
        bands.forEach { (label, altFt) ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .background(altitudeColor(altFt), RoundedCornerShape(3.dp))
                )
                Text(
                    label,
                    style = SdrTheme.type.caption,
                    color = c.textHint,
                    fontSize = 10.sp,
                    maxLines = 1,
                    softWrap = false
                )
            }
        }
    }
}

/**
 * 公制 / 英制切换。
 *
 * 做成左右两段的胶囊而不是 Switch：两个选项都要**看得见**，用户才知道点下去会变成什么。
 * 只影响显示（换算全在 [Units] 里），不会重算任何数据、也不碰硬件参数。
 */
@Composable
private fun UnitToggle(imperial: Boolean, onChange: (Boolean) -> Unit) {
    val c = SdrTheme.colors
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(c.bgSunken)
            .clickable { onChange(!imperial) }
            .padding(2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        UnitSegment(tr("公制"), !imperial)
        UnitSegment(tr("英制"), imperial)
    }
}

@Composable
private fun UnitSegment(text: String, active: Boolean) {
    val c = SdrTheme.colors
    Text(
        text = text,
        style = SdrTheme.type.hint,
        color = if (active) c.textOnAccent else c.textSecondary,
        maxLines = 1,
        softWrap = false,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (active) c.accentPrimary else Color.Transparent)
            .padding(horizontal = 6.dp, vertical = 3.dp)
    )
}

/**
 * ADS-B 本振偏移的单个档位：与 [UnitSegment] 同样的胶囊分段，但可点击。
 * 选中态用强调色实心填充，未选中保持底色；点击即触发 [onClick]（由控制器热切换）。
 */
@Composable
private fun AdsbOffsetSegment(text: String, active: Boolean, onClick: () -> Unit) {
    val c = SdrTheme.colors
    Text(
        text = text,
        style = SdrTheme.type.hint,
        color = if (active) c.textOnAccent else c.textSecondary,
        maxLines = 1,
        softWrap = false,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (active) c.accentPrimary else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 3.dp)
    )
}

internal fun altitudeColor(altFt: Int?): Color = when {
    altFt == null -> Color(0xFF8B949E)
    altFt < 10_000 -> Color(0xFF7EE787)
    altFt < 25_000 -> Color(0xFFFFA657)
    else -> Color(0xFF58A6FF)
}
