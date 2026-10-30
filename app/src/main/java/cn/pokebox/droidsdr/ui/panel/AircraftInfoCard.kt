package cn.pokebox.droidsdr.ui.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.pokebox.droidsdr.core.Aircraft
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 地图左上角的目标详情卡。
 *
 * 字段与 ADS-B 页面底部列表点开的详情面板保持一一对应 —— 两处显示同一份数据，
 * 不该出现"地图上看到的速度和列表里不一样"这种事。差异只在形态：这里是浮在
 * 地图上的紧凑卡片，那边是底部弹层。
 *
 * 深色卡片压在浅色地图上，对比度足够；宽度固定，避免长呼号把卡片撑到半个屏幕。
 */
@Composable
fun AircraftInfoCard(
    aircraft: Aircraft,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type

    Column(
        modifier = modifier
            .width(232.dp)
            .background(c.bgOverlay.copy(alpha = 0.95f), RoundedCornerShape(10.dp))
            .padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = aircraft.callsign?.takeIf { it.isNotBlank() } ?: aircraft.icao,
                style = t.label,
                color = c.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Icon(
                Icons.Default.Close,
                contentDescription = "取消选中",
                tint = c.textSecondary,
                modifier = Modifier
                    .size(20.dp)
                    .clickable(onClick = onClose)
                    .padding(2.dp)
            )
        }
        Text(
            text = listOfNotNull(
                "ICAO ${aircraft.icao}",
                aircraft.category,
                if (aircraft.onGround) "地面" else null
            ).joinToString(" · "),
            style = t.caption,
            color = c.textHint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        Spacer(Modifier.height(6.dp))
        CardRow("高度", aircraft.altitudeFt?.let { formatAlt(it) } ?: "—")
        CardRow("地速", aircraft.groundSpeedKt?.let { "$it kt" } ?: "—")
        CardRow("航迹", aircraft.trackDeg?.let { "${it.roundToInt()}°" } ?: "—")
        CardRow(
            "垂直速率",
            aircraft.verticalRateFpm?.let {
                if (it == 0) "平飞" else "${if (it > 0) "↑" else "↓"} ${abs(it)} ft/min"
            } ?: "—"
        )
        CardRow("距离", aircraft.distanceKm?.let { "%.1f km".format(it) } ?: "—")
        CardRow("方位", aircraft.bearingDeg?.let { "${it.roundToInt()}°" } ?: "—")
        CardRow("应答机", aircraft.squawk ?: "—")
        CardRow(
            "位置",
            if (aircraft.lat != null && aircraft.lon != null) {
                "%.4f, %.4f".format(aircraft.lat, aircraft.lon)
            } else {
                "—"
            }
        )
        CardRow("信号", "%.0f dB".format(aircraft.rssiDb))
        CardRow("累计", "${aircraft.messages} 帧")
    }
}

/** 一行"标签 + 值"。标签定宽右对齐，值靠左，多行数据能对齐成一列。 */
@Composable
private fun CardRow(label: String, value: String) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Row(modifier = Modifier.fillMaxWidth().height(19.dp)) {
        Text(
            text = label,
            style = t.caption,
            color = c.textHint,
            fontSize = 11.sp,
            modifier = Modifier.width(52.dp)
        )
        Text(
            text = value,
            style = t.caption,
            color = c.textPrimary,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
