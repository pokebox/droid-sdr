package cn.pokebox.droidsdr.ui.panel

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.pokebox.droidsdr.core.ConnectionState
import cn.pokebox.droidsdr.core.SdrController
import cn.pokebox.droidsdr.core.SdrUiState
import cn.pokebox.droidsdr.core.sstv.SstvRoute
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import cn.pokebox.droidsdr.core.i18n.tr

/**
 * 链路看板：所有通道和消费者同屏显示，只读。
 *
 * 存在的理由只有一个——**没被选中的通道**和**全局消费者**的状态，
 * 在别的页面看不到。开关都在各自面板里。
 */
@Composable
fun ChannelPanel(
    state: SdrUiState,
    controller: SdrController,
    modifier: Modifier = Modifier
) {
    val sstv by controller.sstv.state.collectAsStateWithLifecycle()

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        ChannelCard(
            title = "IQ",
            subtitle = tr("原始全带宽"),
            enabled = state.connection == ConnectionState.Connected
        ) {
            ConsumerRow(tr("解调"), tr("→ 全部通道"), active = true)
            ConsumerRow(
                tr("IQ 录制"),
                if (state.recording.active) {
                    val mb = state.recording.frames * 4L / (1024 * 1024)
                    "${state.recording.fileName} · $mb MB"
                } else {
                    tr("未录制")
                },
                active = state.recording.active
            )
            ConsumerRow(
                "ADS-B",
                if (state.adsbMode) tr("解码中") else tr("未启用"),
                active = state.adsbMode
            )
        }

        state.vfos.forEach { v ->
            val selected = v.id == state.selectedVfo?.id
            ChannelCard(
                title = tr("通道 {id}", "id" to v.id),
                subtitle = "${"%.3f".format(v.freqHz / 1e6)} ${v.mode.label}",
                highlight = selected
            ) {
                ConsumerRow(
                    tr("扬声器"),
                    if (v.muted) tr("静音") else "${(v.volume * 100).toInt()}%",
                    active = !v.muted
                )
                ConsumerRow(
                    tr("录音"),
                    if (v.recording) tr("录制中") else tr("未录制"),
                    active = v.recording
                )
                ConsumerRow(
                    "SSTV",
                    when {
                        sstv.rxRunning && sstv.txRoute == SstvRoute.SDR && selected -> tr("解码中")
                        sstv.rxRunning && sstv.txRoute == SstvRoute.SOUND -> tr("麦克风输入")
                        else -> tr("未监听")
                    },
                    active = sstv.rxRunning && sstv.txRoute == SstvRoute.SDR && selected
                )
            }
        }

        ChannelCard(
            title = tr("麦克风"),
            subtitle = if (sstv.micRate > 0) "${sstv.micRate / 1000}k" else tr("空闲")
        ) {
            ConsumerRow(
                "SSTV",
                if (sstv.rxRunning && sstv.txRoute == SstvRoute.SOUND) tr("解码中") else tr("未监听"),
                active = sstv.rxRunning && sstv.txRoute == SstvRoute.SOUND
            )
        }
    }
}

@Composable
private fun ChannelCard(
    title: String,
    subtitle: String,
    enabled: Boolean = true,
    highlight: Boolean = false,
    content: @Composable () -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (highlight) c.bgSelected else c.bgSurface)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Dot(if (enabled) c.accentPrimary else c.borderDefault)
            Spacer(Modifier.width(6.dp))
            Text(title, style = t.controlLabel, color = c.textPrimary)
            Spacer(Modifier.width(8.dp))
            Text(subtitle, style = t.hint, color = c.textHint)
        }
        Spacer(Modifier.height(1.dp))
        content()
    }
}

@Composable
private fun ConsumerRow(label: String, detail: String, active: Boolean) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Dot(if (active) c.accentPrimary else c.borderDefault)
        Spacer(Modifier.width(8.dp))
        Text(
            label,
            style = t.label,
            color = if (active) c.textPrimary else c.textTertiary,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.widthIn(min = 96.dp).padding(end = 8.dp)
        )
        Text(
            detail,
            style = t.hint,
            color = if (active) c.textSecondary else c.textHint,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
private fun Dot(color: androidx.compose.ui.graphics.Color) {
    Spacer(
        Modifier
            .width(6.dp)
            .height(6.dp)
            .clip(CircleShape)
            .background(color)
    )
}
