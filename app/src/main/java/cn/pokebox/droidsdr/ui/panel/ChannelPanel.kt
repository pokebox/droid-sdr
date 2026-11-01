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
import cn.pokebox.droidsdr.core.SdrController
import cn.pokebox.droidsdr.core.SdrUiState
import cn.pokebox.droidsdr.core.sstv.SstvRoute
import cn.pokebox.droidsdr.ui.theme.SdrTheme

/**
 * 通道模块：一眼看清"数据从哪来、送到哪去"。
 *
 * 数据链路是分层的：
 *
 * ```
 * SDR 设备 ──IQ──> 解调器 ──音频──> 音频通道 N ──┬─> 扬声器
 *                                    ├─> 录音
 *                                    └─> SSTV
 * 麦克风 ───────────────────────> 麦克风通道 ──┬─> SSTV
 *                                    └─> 录音
 * ```
 *
 * 这里只做**总览**，不放开关：每个消费者的开关都在它自己的面板里
 * （录音在"录制"、SSTV 在"SSTV"、ADS-B 在"ADS-B"），避免两处入口打架。
 */
@Composable
fun ChannelPanel(
    state: SdrUiState,
    controller: SdrController,
    modifier: Modifier = Modifier
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val sstv by controller.sstv.state.collectAsStateWithLifecycle()

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("数据链路", style = t.sectionHeader, color = c.textPrimary)
        Text(
            "每条通道可以挂多个消费者。通道之间互不影响——某条通道静音或被拖出显示窗口，" +
                "只影响扬声器，抽头（录音 / SSTV）照常拿到数据。",
            style = t.hint,
            color = c.textHint
        )

        // ── IQ 通道 ──────────────────────────────────────────────
        ChannelCard(
            title = "IQ 通道",
            subtitle = "设备 → 原始全带宽 IQ（抽取之前）",
            enabled = state.connection == cn.pokebox.droidsdr.core.ConnectionState.Connected
        ) {
            ConsumerRow("解调器 → 音频通道", "所有通道共用这一份 IQ", active = true)
            ConsumerRow(
                "IQ 录制",
                if (state.recording.active) {
                    val mb = state.recording.frames * 4L / (1024 * 1024)
                    "${state.recording.fileName}  ·  ${mb} MB"
                } else {
                    "未录制"
                },
                active = state.recording.active
            )
            ConsumerRow(
                "ADS-B 解码",
                if (state.adsbMode) "正在解码 1090ES" else "未启用",
                active = state.adsbMode
            )
        }

        // ── 音频通道（每个 VFO 一条）──────────────────────────────
        state.vfos.forEach { v ->
            val selected = v.id == state.selectedVfo?.id
            ChannelCard(
                title = "音频通道 ${v.id}" + if (selected) "（当前）" else "",
                subtitle = "${"%.3f".format(v.freqHz / 1e6)} MHz  ·  ${v.mode.label}"
            ) {
                ConsumerRow(
                    "扬声器",
                    when {
                        v.muted -> "已静音（通道仍照常产生数据）"
                        else -> "音量 ${(v.volume * 100).toInt()}%"
                    },
                    active = !v.muted
                )
                ConsumerRow(
                    "录音",
                    if (v.recording) "正在写入 WAV/OGG" else "未录制",
                    active = v.recording
                )
                ConsumerRow(
                    "SSTV 解码",
                    when {
                        !sstv.rxRunning -> "未监听"
                        sstv.txRoute == SstvRoute.SOUND -> "正在用麦克风通道，未接本通道"
                        selected -> "正在监听本通道"
                        else -> "监听的不是本通道"
                    },
                    active = sstv.rxRunning && sstv.txRoute == SstvRoute.SDR && selected
                )
            }
        }

        // ── 麦克风通道 ────────────────────────────────────────────
        ChannelCard(
            title = "麦克风通道",
            subtitle = if (sstv.micRate > 0) {
                "${sstv.micSource} @ ${sstv.micRate} Hz"
            } else {
                "设备麦克风（独立于电台）"
            }
        ) {
            ConsumerRow(
                "SSTV 解码",
                when {
                    !sstv.rxRunning -> "未监听"
                    sstv.txRoute == SstvRoute.SOUND -> "正在监听麦克风"
                    else -> "当前走电台通道"
                },
                active = sstv.rxRunning && sstv.txRoute == SstvRoute.SOUND
            )
        }

        Spacer(Modifier.height(8.dp))
        Text(
            "新增消费者（FT8、其他解码器）只需要在通道上 attach，不用改设备线程。" +
                "IQ 消费者目前有 4 个槽位。",
            style = t.hint,
            color = c.textHint
        )
    }
}

@Composable
private fun ChannelCard(
    title: String,
    subtitle: String,
    enabled: Boolean = true,
    content: @Composable () -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(c.bgSurface)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Dot(if (enabled) c.accentPrimary else c.textHint)
            Spacer(Modifier.width(6.dp))
            Text(title, style = t.controlLabel, color = c.textPrimary)
        }
        Text(subtitle, style = t.hint, color = c.textHint)
        Spacer(Modifier.height(2.dp))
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
            modifier = Modifier.width(120.dp)
        )
        Text(
            detail,
            style = t.hint,
            color = if (active) c.textSecondary else c.textHint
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
