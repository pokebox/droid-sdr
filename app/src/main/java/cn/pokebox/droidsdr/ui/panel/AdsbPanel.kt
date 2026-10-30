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
import android.location.Location
import android.location.LocationManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.pokebox.droidsdr.core.Aircraft
import cn.pokebox.droidsdr.core.AdsbEngine
import cn.pokebox.droidsdr.core.AdsbState
import cn.pokebox.droidsdr.core.ConnectionState
import cn.pokebox.droidsdr.core.SdrController
import cn.pokebox.droidsdr.core.SdrUiState
import cn.pokebox.droidsdr.ui.theme.NumericFontFamily
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.roundToInt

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
        if (hasLocation) pushReceiverLocation(ctx, controller.adsb)
    }
    LaunchedEffect(hasLocation, adsb.enabled) {
        if (hasLocation && adsb.enabled) pushReceiverLocation(ctx, controller.adsb)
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
                    text = if (adsb.enabled) "ADS-B 解码中 · 1090 MHz" else "ADS-B 未开启（dump1090 内核）",
                    style = t.body,
                    fontWeight = FontWeight.Medium,
                    color = if (adsb.enabled) c.textPrimary else c.textSecondary
                )
                Text(
                    text = if (adsb.enabled) {
                        "${adsb.aircraft.size} 架 · ${adsb.framesPerSec} 帧/秒 · " +
                            "候选 ${adsb.candidatesPerSec}/秒 · 有位置 ${adsb.withPosition}"
                    } else {
                        "开启后会把中心频率切到 1090 MHz、采样率 2 MSPS"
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
                        controller.toast("请先连接 SDR 设备")
                    } else {
                        controller.setAdsbEnabled(on)
                    }
                }
            )
        }

        // 采样率不对是"一条都解不出"最常见的原因，而且和信号弱的表现一模一样。
        // 不明确提示的话，用户会一直去调天线和增益。
        if (adsb.enabled && !adsb.stats.rateOk) {
            Text(
                text = "采样率不是 2 MSPS，解调器无法工作。请到「FFT」页或菜单把采样率改成 2 MSPS。",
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
            RadarView(
                adsb = adsb,
                onClick = openAdsbMap,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(150.dp)
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            )
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClickLabel = "打开地图", onClick = openAdsbMap)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "授予定位权限后可按方位显示，并计算距离",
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
                    Text("定位", style = t.label)
                }
            }
        }

        // ---- 列表 ----
        if (adsb.aircraft.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = "还没有解出报文。\n检查天线是否接在 1090 MHz 端口，并适当提高 LNA/VGA 增益。",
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
        AircraftSheet(aircraft = selected, onDismiss = { controller.adsb.select(null) })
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
            text = "ADS-B 是飞机每秒广播的公开数据：航班号、高度、位置、速度。\n" +
                    "1 条 2 MSPS 的 IQ 流就能解出周围几百公里内的飞机。",
            style = t.caption,
            color = c.textHint
        )
        Spacer(Modifier.height(16.dp))
        OutlinedButton(onClick = onStart, enabled = connection == ConnectionState.Connected) {
            Text(
                if (connection == ConnectionState.Connected) "开启 ADS-B 解码" else "请先连接设备",
                style = t.label
            )
        }
    }
}

@Composable
private fun AircraftRow(aircraft: Aircraft, selected: Boolean, onClick: () -> Unit) {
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
                    Text("· $it", style = t.caption, color = c.textHint, maxLines = 1)
                }
            }
            Text(
                text = buildString {
                    append(aircraft.altitudeFt?.let { formatAlt(it) } ?: "高度 —")
                    aircraft.groundSpeedKt?.let { append(" · ${it} kt") }
                    aircraft.verticalRateFpm?.takeIf { it != 0 }?.let {
                        append(if (it > 0) " ↑" else " ↓")
                        append("${kotlin.math.abs(it)}")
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
                text = aircraft.distanceKm?.let { "${it.roundToInt()} km" }
                    ?: if (aircraft.hasPosition) "有位置" else "—",
                style = t.label,
                color = if (aircraft.hasPosition) c.accentPrimary else c.textTertiary
            )
            Text(
                text = aircraft.bearingDeg?.let { "${it.roundToInt()}°" }
                    ?: "${aircraft.messages} 帧",
                style = t.caption,
                color = c.textHint
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AircraftSheet(aircraft: Aircraft, onDismiss: () -> Unit) {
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
                    if (aircraft.onGround) "地面" else null
                ).joinToString(" · "),
                style = t.caption,
                color = c.textHint
            )

            Spacer(Modifier.height(16.dp))
            DetailRow("高度", aircraft.altitudeFt?.let { formatAlt(it) } ?: "—")
            DetailRow("地速", aircraft.groundSpeedKt?.let { "$it kt" } ?: "—")
            DetailRow("航迹", aircraft.trackDeg?.let { "${it.roundToInt()}°" } ?: "—")
            DetailRow(
                "垂直速率",
                aircraft.verticalRateFpm?.let {
                    if (it == 0) "平飞" else "${if (it > 0) "↑" else "↓"} ${kotlin.math.abs(it)} ft/min"
                } ?: "—"
            )
            DetailRow("距离", aircraft.distanceKm?.let { "%.1f km".format(it) } ?: "—")
            DetailRow("方位", aircraft.bearingDeg?.let { "${it.roundToInt()}°" } ?: "—")
            DetailRow("应答机", aircraft.squawk ?: "—")
            DetailRow(
                "位置",
                if (aircraft.lat != null && aircraft.lon != null) {
                    "%.4f, %.4f".format(aircraft.lat, aircraft.lon)
                } else {
                    "—"
                }
            )
            DetailRow("信号", "%.0f dB".format(aircraft.rssiDb))
            DetailRow("累计", "${aircraft.messages} 帧")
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
        Text(label, style = t.caption, color = c.textHint, modifier = Modifier.width(76.dp))
        Text(
            value,
            style = t.body,
            color = c.textPrimary,
            fontFamily = NumericFontFamily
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
    val plane = remember { aircraftPath(1f) }

    Column(modifier = modifier) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(112.dp)
                .clickable(onClickLabel = "打开地图", onClick = onClick)
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                // 在 draw 里读 heading：传感器 16 Hz 更新时只触发重绘，不会重组整个面板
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

                    val planeSize = 6.dp.toPx()
                    adsb.aircraft.forEach { a ->
                        val brg = a.bearingDeg ?: return@forEach
                        val d = a.distanceKm ?: return@forEach
                        val rad = Math.toRadians(brg.toDouble())
                        val r = (d / maxKm).coerceIn(0.0, 1.0).toFloat() * radius
                        val x = cx + sin(rad).toFloat() * r
                        val y = cy - cos(rad).toFloat() * r
                        val color = altitudeColor(a.altitudeFt)

                        // 有航迹才画飞机。没有航迹时**必须**画圆点：
                        // 机头朝上的飞机形状会被读成"正在往北飞"，而实际上我们
                        // 只是没收到速度报文（TC19），根本不知道它朝哪。
                        val track = a.trackDeg
                        if (track != null) {
                            withTransform({
                                translate(x, y)
                                rotate(track, Offset.Zero)
                                scale(planeSize, planeSize, Offset.Zero)
                            }) {
                                drawPath(plane, color)
                            }
                        } else {
                            drawCircle(color, 2.5.dp.toPx(), Offset(x, y))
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
                    contentDescription = if (followDevice) "切换到北向上" else "切换到跟随手机",
                    tint = when {
                        headingState.value == null -> c.textDisabled
                        followDevice -> c.accentPrimary
                        else -> c.textTertiary
                    },
                    modifier = Modifier.size(16.dp)
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("半径 %.0f km".format(maxKm), style = t.caption, color = c.textHint)
            Text(
                text = when {
                    headingState.value == null -> "无姿态传感器 · 北向上"
                    followDevice -> "跟随手机"
                    else -> "北向上"
                },
                style = t.caption,
                color = if (followDevice && headingState.value != null) c.accentPrimary else c.textHint
            )
            Text("● <10k  ● <25k  ● ≥25k", style = t.caption, color = c.textHint)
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

internal fun altitudeColor(altFt: Int?): Color = when {
    altFt == null -> Color(0xFF8B949E)
    altFt < 10_000 -> Color(0xFF7EE787)
    altFt < 25_000 -> Color(0xFFFFA657)
    else -> Color(0xFF58A6FF)
}

internal fun formatAlt(ft: Int): String =
    if (ft >= 18_000) "FL${ft / 100}" else "$ft ft"

/**
 * 把最近一次已知位置交给引擎。
 *
 * 只用 lastKnown：ADS-B 页面开着的时间通常不长，为一次定位拉起 GPS 监听
 * 反而更费电；没有缓存位置时界面会提示"授予定位权限"，用户可以先去地图类应用定位。
 *
 * 选 provider 不能按固定顺序 —— 以前是"有 GPS 就用 GPS"，但 `getLastKnownLocation`
 * 返回的是**缓存**，GPS 缓存可能是十分钟前在别处留下的，反而不如刚更新的网络位置。
 * 现在两个都取，按 [Location.getAccuracy] 挑更准的；精度一并交给引擎，
 * 地图上画成半透明精度圈。
 */
private fun pushReceiverLocation(ctx: Context, engine: AdsbEngine) {
    val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
    var best: Location? = null
    for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
        val loc = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
        // getAccuracy 在极少数机型上返回负数，当作"未知"，排到最后
        val acc = if (loc.hasAccuracy() && loc.accuracy > 0f) loc.accuracy else Float.MAX_VALUE
        val bestAcc = best?.let { b ->
            if (b.hasAccuracy() && b.accuracy > 0f) b.accuracy else Float.MAX_VALUE
        } ?: Float.MAX_VALUE
        if (acc < bestAcc) best = loc
    }
    val loc = best ?: return
    val acc = if (loc.hasAccuracy() && loc.accuracy > 0f) loc.accuracy else null
    engine.setReceiver(loc.latitude, loc.longitude, acc)
}
