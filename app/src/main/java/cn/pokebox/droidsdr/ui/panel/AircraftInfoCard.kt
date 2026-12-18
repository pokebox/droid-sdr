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
import androidx.compose.foundation.layout.widthIn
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
import cn.pokebox.droidsdr.core.AircraftTypes
import cn.pokebox.droidsdr.core.Units
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import kotlin.math.abs
import kotlin.math.roundToInt
import cn.pokebox.droidsdr.core.i18n.tr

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
    imperial: Boolean,
    onClose: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type

    Column(
        modifier = modifier
            // 比原来宽 20dp：机型/航司那两行经常二十多个字符，窄了会挤成三行
            .width(252.dp)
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
                contentDescription = tr("取消选中"),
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
                if (aircraft.onGround) tr("地面") else null
            ).joinToString(" · "),
            style = t.caption,
            color = c.textHint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )

        Spacer(Modifier.height(6.dp))
        // 航司来自呼号前缀，机型来自离线机型库（按 ICAO 地址查表）——
        // 两者 ADS-B 报文里都没有现成字段，查不到就显示 "—"，不猜。
        // 文案统一由 AircraftTypes 生成，主界面详情抽屉用的是同一份。
        CardRow(tr("航空公司"), AircraftTypes.airlineLabel(aircraft))
        CardRow(tr("机型"), AircraftTypes.typeLabel(aircraft))
        // 呼号即注册号时补一行：否则"航空公司 —"看着像数据缺失，其实是这架机没报航司
        aircraft.registration?.let { CardRow(tr("注册号"), it) }
        CardRow(tr("类别"), aircraft.kindLabel)
        CardRow(tr("高度"), Units.altitudeDetail(aircraft.altitudeFt, imperial))
        CardRow(tr("地速"), Units.speed(aircraft.groundSpeedKt, imperial))
        CardRow(tr("航迹"), aircraft.trackDeg?.let { "${it.roundToInt()}°" } ?: "—")
        CardRow(tr("升降"), Units.verticalRate(aircraft.verticalRateFpm, imperial))
        CardRow(tr("距离"), Units.distance(aircraft.distanceKm, imperial))
        CardRow(tr("方位"), aircraft.bearingDeg?.let { "${it.roundToInt()}°" } ?: "—")
        CardRow(tr("应答机"), aircraft.squawk ?: "—")
        CardRow(
            tr("位置"),
            if (aircraft.lat != null && aircraft.lon != null) {
                "%.4f, %.4f".format(aircraft.lat, aircraft.lon)
            } else {
                "—"
            }
        )
        CardRow(tr("信号"), aircraft.signalLabel)
        CardRow(tr("累计"), tr("{n} 帧", "n" to aircraft.messages))
    }
}

/** 一行"标签 + 值"。标签定宽右对齐，值靠左，多行数据能对齐成一列。 */
@Composable
private fun CardRow(label: String, value: String) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    // 不定高、允许多行：机型全名（"A327 COMAC ARJ-21-700 Xiangfeng"）和航司全名都可能有
    // 二三十个字符，截成省略号等于没写。换行多占一行比丢掉关键信息好。
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
        Text(
            text = label,
            style = t.caption,
            color = c.textHint,
            fontSize = 11.sp,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.widthIn(min = 52.dp).padding(end = 6.dp)
        )
        Text(
            text = value,
            style = t.caption,
            color = c.textPrimary,
            fontSize = 11.sp,
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
    }
}
