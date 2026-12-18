package cn.pokebox.droidsdr.ui.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.pokebox.droidsdr.core.FreqFormat
import cn.pokebox.droidsdr.core.SdrController
import cn.pokebox.droidsdr.core.SdrUiState
import cn.pokebox.droidsdr.core.VfoState
import cn.pokebox.droidsdr.core.pocsag.PocsagMessage
import cn.pokebox.droidsdr.core.vfoColorOf
import cn.pokebox.droidsdr.ui.theme.NumericFontFamily
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import cn.pokebox.droidsdr.core.i18n.tr

/**
 * POCSAG 寻呼解码页（标签页）。
 *
 * 与 SSTV 一样作为主界面标签页而不是全屏覆盖层：调频率、看频谱、翻消息要能同时进行，
 * 覆盖层会把这些挡住。
 *
 * 解码挂在当前选中通道的音频抽头上，所以这里不提供频率/模式控件——通道面板里调好即可
 * （NFM、12.5 kHz 带宽、关去加重与 300 Hz 高通）。
 */
@Composable
fun PocsagPanel(
    state: SdrUiState,
    controller: SdrController,
    modifier: Modifier = Modifier
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val st by controller.pocsag.state.collectAsStateWithLifecycle()
    val vfo = state.selectedVfo

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 4.dp, top = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .background(
                        if (st.running) c.danger.copy(alpha = 0.16f) else c.accentPrimary.copy(alpha = 0.14f),
                        RoundedCornerShape(8.dp)
                    )
                    .clickable { controller.togglePocsag() }
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(
                    if (st.running) tr("停止") else tr("开始解码"),
                    style = t.label,
                    color = if (st.running) c.danger else c.accentPrimary
                )
            }
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .border(
                        1.dp,
                        if (st.railway) c.warning else c.borderSubtle,
                        RoundedCornerShape(8.dp)
                    )
                    .clickable { controller.pocsag.setRailway(!st.railway) }
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text(
                    tr("铁路"),
                    style = t.caption,
                    color = if (st.railway) c.warning else c.textHint,
                    fontWeight = if (st.railway) FontWeight.SemiBold else FontWeight.Normal
                )
            }
            Spacer(Modifier.weight(1f))
            IconButton(
                onClick = { controller.pocsag.clear() },
                modifier = Modifier.size(34.dp)
            ) {
                Icon(
                    Icons.Default.DeleteSweep,
                    contentDescription = tr("清空记录"),
                    tint = c.textSecondary,
                    modifier = Modifier.size(19.dp)
                )
            }
        }

        // 状态一行说清：在解哪个通道、速率、已解条数
        val status = when {
            st.running && st.lastBaud > 0 ->
                tr("{vfo} · 监听中 {baud} bps · 已解 {n} 条", "vfo" to vfoLabel(vfo), "baud" to st.lastBaud, "n" to st.total)
            st.running -> tr("{vfo} · 监听中 · 已解 {n} 条", "vfo" to vfoLabel(vfo), "n" to st.total)
            else -> tr("选中一个通道后开始 · 建议 NFM 12.5k、关去加重")
        }
        Text(
            status,
            style = t.caption,
            color = if (st.running) c.success else c.textHint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 6.dp)
        )

        Divider(color = c.borderSubtle)

        if (st.messages.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    if (st.running) tr("等待信号…") else tr("还没有解出消息"),
                    style = t.body,
                    color = c.textHint
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                // 最新的在上：信号来时不用滚到底
                items(
                    st.messages.asReversed(),
                    key = { "${it.timestampMs}-${it.address}-${it.rawHex.hashCode()}" }
                ) {
                    MessageCard(it)
                }
            }
        }
    }
}

private fun vfoLabel(vfo: VfoState?): String =
    if (vfo == null) tr("无通道") else tr("通道 {n} {freq}", "n" to (vfo.slot + 1), "freq" to FreqFormat.withUnit(vfo.freqHz))

@Composable
private fun MessageCard(m: PocsagMessage) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val time = remember(m.timestampMs) {
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(m.timestampMs))
    }
    val rail = m.railway
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(c.bgSurface, RoundedCornerShape(10.dp))
            .border(
                1.dp,
                if (rail != null) c.warning.copy(alpha = 0.5f) else c.borderSubtle,
                RoundedCornerShape(10.dp)
            )
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(time, style = t.caption, color = c.textHint, fontFamily = NumericFontFamily)
            Spacer(Modifier.width(8.dp))
            Text(
                "#${m.address}",
                style = t.caption,
                color = c.textSecondary,
                fontFamily = NumericFontFamily
            )
            Spacer(Modifier.width(6.dp))
            Text(
                "${m.baud} bps" + if (m.numeric) tr(" · 数字") else tr(" · 文字"),
                style = t.caption,
                color = c.textHint
            )
            if (rail != null) {
                Spacer(Modifier.width(6.dp))
                Text(rail.kind, style = t.caption, color = c.warning)
            }
        }

        if (rail != null && rail.fields.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            rail.fields.forEach { (k, v) ->
                Row(modifier = Modifier.padding(vertical = 1.dp)) {
                    Text(k, style = t.caption, color = c.textHint, modifier = Modifier.width(56.dp))
                    Text(v, style = t.body, color = c.textPrimary)
                }
            }
        } else {
            val body = rail?.text?.takeIf { it.isNotBlank() } ?: m.text
            if (body.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(body, style = t.body, color = c.textPrimary)
            }
        }

        if (m.rawHex.isNotBlank()) {
            Spacer(Modifier.height(3.dp))
            Text(
                m.rawHex.chunked(10).joinToString(" "),
                style = t.caption,
                color = c.textHint,
                fontFamily = NumericFontFamily
            )
        }
    }
}
