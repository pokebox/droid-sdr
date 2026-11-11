package cn.pokebox.droidsdr.ui.panel

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.pokebox.droidsdr.core.FreqFormat
import cn.pokebox.droidsdr.core.SdrController
import cn.pokebox.droidsdr.core.SdrUiState
import cn.pokebox.droidsdr.core.VfoState
import cn.pokebox.droidsdr.core.normalizeDb
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import kotlinx.coroutines.delay
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

/** 电平表量程与分段，与通道面板那条横向电平条保持一致。 */
private const val MIXER_FLOOR_DB = -60f
private const val MIXER_CEIL_DB = 0f
private const val MIXER_YELLOW_DB = -18f
private const val MIXER_RED_DB = -6f

/** 刻度尺上的标注位置（dB）。太密会糊成一片，只挑这几个。 */
private val SCALE_TICKS = floatArrayOf(0f, -6f, -12f, -24f, -36f, -48f, -60f)

/**
 * 调音台。
 *
 * 全屏独立页面而不是弹出层：每路一个竖向通道条，通道一多就要横向滚动，
 * 弹层在手机上高度不够，推子和电平表都会被压扁。
 *
 * 所有操作都只作用于**输出层**：音量、静音、独奏在 native 里都排在录制抽头之后，
 * 所以录音内容不受本页任何控件影响。状态与主界面共用，两边双向同步。
 */
@Composable
fun MixerScreen(
    state: SdrUiState,
    controller: SdrController,
    onClose: () -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    // 分声道输出电平；20fps 的更新只影响本页面，不会重组频谱和抽屉。
    val levels by controller.levelsLR.collectAsStateWithLifecycle()

    // 录制时长要随时间走：只给正在录的通道算，没录的时候不更新、也不占位
    var elapsed by remember { mutableStateOf<Map<Int, Long>>(emptyMap()) }
    LaunchedEffect(state.channelRecordingIds) {
        while (state.channelRecordingIds.isNotEmpty()) {
            elapsed = state.channelRecordingIds.associateWith {
                controller.channelRecordingElapsedMs(it)
            }
            delay(500)
        }
        elapsed = emptyMap()
    }

    Surface(modifier = Modifier.fillMaxSize(), color = c.bgBase) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .height(50.dp)
                    .padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("调音台", style = t.title, color = c.textPrimary)
                Spacer(Modifier.width(10.dp))
                Text(
                    "${state.vfos.size} 个通道 · 只影响输出，录制不受限",
                    style = t.caption,
                    color = c.textHint
                )
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onClose) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = "关闭调音台",
                        tint = c.textSecondary,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
            Divider(color = c.borderSubtle)

            if (state.vfos.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("还没有通道", style = t.body, color = c.textHint)
                }
            } else {
                LazyRow(
                    modifier = Modifier
                        .fillMaxSize()
                        .navigationBarsPadding(),
                    contentPadding = PaddingValues(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(state.vfos, key = { it.id }) { vfo ->
                        val lr = levels[vfo.id]
                        MixerStrip(
                            vfo = vfo,
                            leftDb = lr?.first ?: vfo.levelDb,
                            rightDb = lr?.second ?: vfo.levelDb,
                            solo = state.soloVfoId == vfo.id,
                            soloActive = state.soloVfoId >= 0,
                            recording = vfo.id in state.channelRecordingIds,
                            recordedMs = elapsed[vfo.id] ?: 0L,
                            controller = controller
                        )
                    }
                }
            }
        }
    }
}

/**
 * 一路通道条：标签、推子＋刻度＋L/R 电平表、按钮、录制时长。
 *
 * 高度全部来自父约束，推子和电平表用 weight 占满剩余空间，
 * 所以竖屏手机、横屏平板、平板分栏都能自适应。
 */
@Composable
private fun MixerStrip(
    vfo: VfoState,
    leftDb: Float,
    rightDb: Float,
    solo: Boolean,
    soloActive: Boolean,
    recording: Boolean,
    recordedMs: Long,
    controller: SdrController
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    // 被独奏挤掉的通道整列压暗，一眼能看出谁不在输出
    val dimmed = soloActive && !solo

    Column(
        modifier = Modifier
            .width(124.dp)
            .fillMaxHeight()
            .background(c.bgSurface, RoundedCornerShape(12.dp))
            .border(1.dp, c.borderSubtle, RoundedCornerShape(12.dp))
            .padding(horizontal = 8.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${vfo.slot + 1}", style = t.sectionHeader, color = c.accentPrimary)
            Spacer(Modifier.width(4.dp))
            Text(vfo.mode.label, style = t.caption, color = c.textSecondary)
        }
        Text(
            FreqFormat.withUnit(vfo.freqHz),
            style = t.caption,
            color = c.textHint,
            maxLines = 1,
            textAlign = TextAlign.Center
        )
        // 推子当前对应的增益，直接标数字，省得对着刻度换算
        Text(
            if (vfo.volume <= 0.0001f) "-∞ dB" else String.format("%.1f dB", 20f * log10(vfo.volume)),
            style = t.caption,
            color = if (dimmed) c.textHint else c.textSecondary,
            maxLines = 1
        )

        Spacer(Modifier.height(8.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            VolumeFader(
                value = vfo.volume,
                muted = vfo.muted,
                onChange = { controller.setVfoVolume(vfo.id, it, force = true) },
                modifier = Modifier
                    .width(34.dp)
                    .fillMaxHeight()
            )
            Spacer(Modifier.width(4.dp))
            DbScale(
                modifier = Modifier
                    .width(26.dp)
                    .fillMaxHeight()
            )
            Spacer(Modifier.width(4.dp))
            VerticalMeter(
                db = leftDb,
                muted = vfo.muted,
                modifier = Modifier
                    .width(16.dp)
                    .fillMaxHeight()
            )
            Spacer(Modifier.width(4.dp))
            VerticalMeter(
                db = rightDb,
                muted = vfo.muted,
                modifier = Modifier
                    .width(16.dp)
                    .fillMaxHeight()
            )
        }

        Spacer(Modifier.height(4.dp))
        // 标签与电平表对齐：让开推子(34)+间距(4)+刻度(26)+间距(4)，再按电平条列宽排
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center
        ) {
            Spacer(Modifier.width(68.dp))
            Text(
                "L",
                style = t.caption,
                color = c.textHint,
                maxLines = 1,
                softWrap = false,
                textAlign = TextAlign.Center,
                modifier = Modifier.width(16.dp)
            )
            Spacer(Modifier.width(4.dp))
            Text(
                "R",
                style = t.caption,
                color = c.textHint,
                maxLines = 1,
                softWrap = false,
                textAlign = TextAlign.Center,
                modifier = Modifier.width(16.dp)
            )
        }

        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = { controller.setVfoMuted(vfo.id, !vfo.muted, force = true) },
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    if (vfo.muted) Icons.Default.VolumeOff else Icons.Default.VolumeUp,
                    contentDescription = if (vfo.muted) "取消静音" else "静音",
                    tint = if (vfo.muted) c.danger else c.textSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }
            // 独奏：只留这一路出声。做成圆底字母，按下时着色，和静音/录制区分开
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .background(
                        if (solo) c.warning.copy(alpha = 0.22f) else Color.Transparent,
                        CircleShape
                    )
                    .clickable { controller.toggleSolo(vfo.id) },
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "S",
                    style = t.sectionHeader.copy(fontWeight = FontWeight.SemiBold),
                    color = if (solo) c.warning else c.textSecondary
                )
            }
            IconButton(
                onClick = { controller.toggleChannelRecording(vfo.id) },
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    if (recording) Icons.Default.Stop else Icons.Default.FiberManualRecord,
                    contentDescription = if (recording) "停止录制" else "开始录制",
                    tint = if (recording) c.danger else c.textSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        // 录制时长只在这条通道真的在录时占位，没录的时候不留空行
        if (recording) {
            Text(
                "REC ${formatElapsed(recordedMs)}",
                style = t.caption,
                color = c.danger,
                maxLines = 1
            )
        }
    }
}

/** mm:ss，超过一小时补成 h:mm:ss。 */
private fun formatElapsed(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) String.format("%d:%02d:%02d", h, m, s)
    else String.format("%02d:%02d", m, s)
}

/**
 * 竖直 dB 刻度尺。
 *
 * 与右侧电平表共用同一条 −60…0 dB 轴，所以电平柱顶到哪条刻线就是多少 dB；
 * 推子的增益读数单独标在通道条上方，两者一起看就知道"推子推到哪、输出还有多少余量"。
 */
@Composable
private fun DbScale(modifier: Modifier) {
    val c = SdrTheme.colors
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val tickLen = w * 0.34f
        val labelSize = 9.sp.toPx()
        SCALE_TICKS.forEach { db ->
            val frac = normalizeDb(db, MIXER_FLOOR_DB, MIXER_CEIL_DB)
            val y = h * (1f - frac)
            // 主刻线：整刻（0/-6/-12）画长一点，其余短刻
            val long = db >= -12f
            drawLine(
                color = if (long) c.borderStrong else c.borderSubtle,
                start = Offset(0f, y),
                end = Offset(if (long) w * 0.55f else tickLen, y),
                strokeWidth = if (long) 1.2f else 0.8f
            )
            val label = if (db >= 0f) "0" else db.toInt().toString()
            drawContext.canvas.nativeCanvas.drawText(
                label,
                w * 0.62f,
                y + labelSize * 0.36f,
                android.graphics.Paint().apply {
                    color = c.textHint.toArgb()
                    textSize = labelSize
                    isAntiAlias = true
                }
            )
        }
    }
}

/**
 * 竖向音量推子。
 *
 * 行程按 dB 均分（−60…0），与右侧刻度尺共用同一条轴：推子帽停在哪条刻线，
 * 增益就是那个 dB 值。若按线性音量摆放，帽子和刻度会对不上，刻度就白画了。
 *
 * 不使用 Slider 旋转摆放：旋转后控件的布局尺寸与实际绘制区域不一致，
 * 手指位置和滑块会差出一截。这里直接用 Canvas 画，手势按容器高度换算。
 */
@Composable
private fun VolumeFader(
    value: Float,
    muted: Boolean,
    onChange: (Float) -> Unit,
    modifier: Modifier
) {
    val c = SdrTheme.colors
    Box(
        modifier = modifier
            .pointerInput(Unit) {
                // 位置（0=底部）→ 增益 dB → 线性音量
                val volOf = { pos: Float ->
                    val db = MIXER_FLOOR_DB + pos.coerceIn(0f, 1f) * (MIXER_CEIL_DB - MIXER_FLOOR_DB)
                    10f.pow(db / 20f)
                }
                detectVerticalDragGestures { change, _ ->
                    onChange(volOf(1f - change.position.y / size.height))
                }
            }
            .pointerInput(Unit) {
                val volOf = { pos: Float ->
                    val db = MIXER_FLOOR_DB + pos.coerceIn(0f, 1f) * (MIXER_CEIL_DB - MIXER_FLOOR_DB)
                    10f.pow(db / 20f)
                }
                detectTapGestures { pos ->
                    onChange(volOf(1f - pos.y / size.height))
                }
            }
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            // 轨道收窄到中间一小段：太宽的话和旁边的电平表分不清谁是谁
            val trackW = w * 0.3f
            val tx = (w - trackW) / 2f
            val radius = CornerRadius(trackW / 2f, trackW / 2f)
            drawRoundRect(
                color = c.bgSunken,
                topLeft = Offset(tx, 0f),
                size = Size(trackW, h),
                cornerRadius = radius
            )
            // 音量 → dB → 行程位置，和刻度尺同一套换算
            val v = value.coerceIn(0.001f, 1f)
            val db = 20f * log10(v)
            val pos = ((db - MIXER_FLOOR_DB) / (MIXER_CEIL_DB - MIXER_FLOOR_DB)).coerceIn(0f, 1f)
            val fillH = h * pos
            if (fillH > 0f) {
                drawRoundRect(
                    color = if (muted) c.textHint else c.accentPrimary,
                    topLeft = Offset(tx, h - fillH),
                    size = Size(trackW, fillH),
                    cornerRadius = radius
                )
            }
            // 推子帽横跨整个控件宽度，才能一眼看出这是一根推子而不是一条电平
            val capH = 16f
            val capY = (h - fillH - capH / 2f).coerceIn(0f, h - capH)
            drawRoundRect(
                color = c.textPrimary,
                topLeft = Offset(0f, capY),
                size = Size(w, capH),
                cornerRadius = CornerRadius(3f, 3f)
            )
        }
    }
}

/**
 * 竖向电平表：从底往上填充，-60 为底、0 为顶。
 *
 * 分段配色与横向电平条一致（下段绿、中段黄、上段红）。
 * 静音时整条不填充，因为送出去的就是静音。
 */
@Composable
private fun VerticalMeter(
    db: Float,
    muted: Boolean,
    modifier: Modifier
) {
    val c = SdrTheme.colors
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val radius = CornerRadius(w / 2f, w / 2f)
        drawRoundRect(color = c.bgSunken, cornerRadius = radius)
        if (muted) { return@Canvas }

        val frac = normalizeDb(db, MIXER_FLOOR_DB, MIXER_CEIL_DB)
        if (frac <= 0f) { return@Canvas }

        val top = h * (1f - frac)
        val yellowTop = h * (1f - normalizeDb(MIXER_YELLOW_DB, MIXER_FLOOR_DB, MIXER_CEIL_DB))
        val redTop = h * (1f - normalizeDb(MIXER_RED_DB, MIXER_FLOOR_DB, MIXER_CEIL_DB))

        // 绿色：从底部到 -18 dB
        val greenTop = max(top, yellowTop)
        if (h > greenTop) {
            drawRect(c.success, topLeft = Offset(0f, greenTop), size = Size(w, h - greenTop))
        }
        // 黄色：-18 ~ -6 dB
        if (top < yellowTop) {
            val yTop = max(top, redTop)
            drawRect(c.warning, topLeft = Offset(0f, yTop), size = Size(w, yellowTop - yTop))
        }
        // 红色：-6 dB 以上
        if (top < redTop) {
            drawRect(c.danger, topLeft = Offset(0f, top), size = Size(w, redTop - top))
        }
    }
}
