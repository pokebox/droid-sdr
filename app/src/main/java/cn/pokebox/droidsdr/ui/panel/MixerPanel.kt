package cn.pokebox.droidsdr.ui.panel

import androidx.activity.compose.BackHandler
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
import cn.pokebox.droidsdr.core.vfoColorOf
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import kotlinx.coroutines.delay
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import cn.pokebox.droidsdr.core.i18n.tr
import cn.pokebox.droidsdr.core.i18n.trn

/** 电平表的分段门限，与通道面板那条横向电平条保持一致。 */
private const val MIXER_YELLOW_DB = -18f
private const val MIXER_RED_DB = -6f

/**
 * 刻度上的标注点：0 在顶、−∞ 在底，各点**等距**排布，读法与调音台推子一致。
 *
 * 最后一点用 -80 dB 代替 −∞ 参与插值，落到它以下直接静音——推子拉到底
 * 必须真的不出声，不能留着 -60 dB 那种能听见的残余。
 */
private const val FADER_SILENCE_DB = -80f
private val FADER_MARKS_DB = floatArrayOf(0f, -5f, -10f, -20f, -40f, FADER_SILENCE_DB)
private val FADER_MARK_LABELS = arrayOf("0", "-5", "-10", "-20", "-40", "-∞")

/** 行程比例（0=底、1=顶）→ dB。相邻刻线之间线性插值。 */
private fun posToDb(pos: Float): Float {
    val p = pos.coerceIn(0f, 1f)
    val n = FADER_MARKS_DB.size - 1
    val seg = (1f - p) * n
    val i = seg.toInt().coerceIn(0, n - 1)
    val t = seg - i
    return FADER_MARKS_DB[i] + (FADER_MARKS_DB[i + 1] - FADER_MARKS_DB[i]) * t
}

/** dB → 行程比例（0=底、1=顶），[posToDb] 的逆运算。 */
private fun dbToPos(db: Float): Float {
    val n = FADER_MARKS_DB.size - 1
    var i = 0
    while (i < n - 1 && db < FADER_MARKS_DB[i + 1]) { i++ }
    val top = FADER_MARKS_DB[i]
    val bottom = FADER_MARKS_DB[i + 1]
    val t = ((db - top) / (bottom - top)).coerceIn(0f, 1f)
    return (1f - (i + t) / n).coerceIn(0f, 1f)
}

/** 行程比例 → 线性增益。底部一小段是死区，用来做 −∞ 的机械限位。 */
private fun posToVolume(pos: Float): Float {
    val db = posToDb(pos)
    if (db <= FADER_SILENCE_DB + 5f) { return 0f }
    return 10f.pow(db / 20f)
}

/** 线性增益 → 行程比例。0 直接落到最底。 */
private fun volumeToPos(volume: Float): Float =
    if (volume <= 0f) 0f else dbToPos(20f * log10(volume))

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
    // 返回手势/返回键先关调音台。不接这一层的话，返回会直接结束 Activity：
    // 用户以为"退回主界面"，实际上整个会话都没了，再点开就是未连接状态。
    BackHandler { onClose() }
    // 分声道输出电平；20fps 的更新只影响本页面，不会重组频谱和抽屉。
    val levels by controller.levelsLR.collectAsStateWithLifecycle()
    val mix by controller.mixLevel.collectAsStateWithLifecycle()
    val masterVolume by controller.masterVolume.collectAsStateWithLifecycle()
    val masterMuted by controller.masterMuted.collectAsStateWithLifecycle()

    // 手机音量可能被音量键改掉，页面开着时定期对一次
    LaunchedEffect(Unit) {
        while (true) {
            controller.refreshMasterVolume()
            delay(500)
        }
    }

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
                Text(tr("调音台"), style = t.title, color = c.textPrimary)
                Spacer(Modifier.width(10.dp))
                Text(
                    tr("{n} 个通道 · 只影响输出，录制不受限", "n" to state.vfos.size),
                    style = t.caption,
                    color = c.textHint
                )
                Spacer(Modifier.weight(1f))
                IconButton(onClick = onClose) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = tr("关闭调音台"),
                        tint = c.textSecondary,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
            Divider(color = c.borderSubtle)

            // 总推子固定在最右、不随通道横向滚动：通道再多也够得着，
            // 位置也永远不变，不用滑到尽头才能调手机音量
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding()
            ) {
                if (state.vfos.isEmpty()) {
                    Box(modifier = Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                        Text(tr("还没有通道"), style = t.body, color = c.textHint)
                    }
                } else {
                    LazyRow(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight(),
                        contentPadding = PaddingValues(start = 12.dp, end = 10.dp, top = 12.dp, bottom = 12.dp),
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
                // 与通道区之间一条竖线：视觉上把"主控"和"通道"分开，滚动时也不会糊在一起
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .fillMaxHeight()
                        .padding(vertical = 12.dp)
                        .background(c.borderSubtle)
                )
                MasterStrip(
                    volume = masterVolume,
                    muted = masterMuted,
                    maxVolume = controller.masterVolumeMax,
                    leftDb = mix.first,
                    rightDb = mix.second,
                    recording = SdrController.MASTER_REC_KEY in state.channelRecordingIds,
                    recordedMs = elapsed[SdrController.MASTER_REC_KEY] ?: 0L,
                    controller = controller,
                    modifier = Modifier.padding(start = 10.dp, end = 12.dp, top = 12.dp, bottom = 12.dp)
                )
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
    // 通道自己的颜色：和频谱上的 VFO 标记同色，通道多了靠颜色区分
    val accent = vfoColorOf(vfo.slot, vfo.colorIndex)

    Column(
        modifier = Modifier
            .width(124.dp)
            .fillMaxHeight()
            .background(c.bgSurface, RoundedCornerShape(12.dp))
            .border(
                1.dp,
                accent.copy(alpha = if (dimmed) 0.22f else 0.65f),
                RoundedCornerShape(12.dp)
            )
            .padding(horizontal = 8.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${vfo.slot + 1}",
                style = t.sectionHeader,
                color = if (dimmed) accent.copy(alpha = 0.4f) else accent
            )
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
            StripFader(
                position = volumeToPos(vfo.volume),
                muted = vfo.muted,
                onChange = { controller.setVfoVolume(vfo.id, posToVolume(it), force = true) },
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
                    contentDescription = if (vfo.muted) tr("取消静音") else trn("静音", "mute"),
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
                    contentDescription = if (recording) tr("停止录制") else tr("开始录制"),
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

/**
 * 总推子（最右一列）。
 *
 * 它调的是**手机系统媒体音量**，所以推子行程按档位比例走，不套 dB 刻度：
 * 手机音量的每一档不是等 dB 的，画成 dB 轴反而对不上。
 *
 * 两条电平表显示混音总线的输出（各通道推子/静音/独奏之后、系统音量之前），
 * 也就是内录下来的内容。所以音量拉到 0 时表照常跳——表反映的是"送去系统的信号"，
 * 而听到多响由系统音量决定。
 */
@Composable
private fun MasterStrip(
    volume: Int,
    muted: Boolean,
    maxVolume: Int,
    leftDb: Float,
    rightDb: Float,
    recording: Boolean,
    recordedMs: Long,
    controller: SdrController,
    modifier: Modifier = Modifier
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val frac = if (maxVolume > 0) volume.toFloat() / maxVolume else 0f

    Column(
        modifier = modifier
            .width(124.dp)
            .fillMaxHeight()
            .background(c.bgSurface, RoundedCornerShape(12.dp))
            .border(1.dp, c.accentPrimary.copy(alpha = 0.7f), RoundedCornerShape(12.dp))
            .padding(horizontal = 8.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("总音量"), style = t.sectionHeader, color = c.accentPrimary)
            Spacer(Modifier.width(4.dp))
            Text("MIX", style = t.caption, color = c.textSecondary)
        }
        Text(
            tr("系统媒体音量"),
            style = t.caption,
            color = c.textHint,
            maxLines = 1,
            textAlign = TextAlign.Center
        )
        Text(
            if (muted) tr("静音 {p}%", "p" to (frac * 100f).roundToInt())
            else "${(frac * 100f).roundToInt()}%",
            style = t.caption,
            color = if (muted) c.danger else c.textSecondary,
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
            StripFader(
                position = frac,
                muted = muted,
                onChange = { p -> controller.setMasterVolume((p * maxVolume).roundToInt()) },
                modifier = Modifier
                    .width(34.dp)
                    .fillMaxHeight()
            )
            Spacer(Modifier.width(4.dp))
            PercentScale(
                modifier = Modifier
                    .width(26.dp)
                    .fillMaxHeight()
            )
            Spacer(Modifier.width(4.dp))
            VerticalMeter(
                db = leftDb,
                muted = false,
                modifier = Modifier
                    .width(16.dp)
                    .fillMaxHeight()
            )
            Spacer(Modifier.width(4.dp))
            VerticalMeter(
                db = rightDb,
                muted = false,
                modifier = Modifier
                    .width(16.dp)
                    .fillMaxHeight()
            )
        }

        Spacer(Modifier.height(4.dp))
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
                onClick = { controller.toggleMasterMute() },
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    if (muted) Icons.Default.VolumeOff else Icons.Default.VolumeUp,
                    contentDescription = if (muted) tr("恢复音量") else trn("静音", "mute"),
                    tint = if (muted) c.danger else c.textSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }
            IconButton(
                onClick = { controller.toggleMasterRecording() },
                modifier = Modifier.size(32.dp)
            ) {
                Icon(
                    if (recording) Icons.Default.Stop else Icons.Default.FiberManualRecord,
                    contentDescription = if (recording) tr("停止内录") else tr("开始内录"),
                    tint = if (recording) c.danger else c.textSecondary,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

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

/** 总推子的百分比刻度：0/25/50/75/100，等距，与档位线性对应。 */
@Composable
private fun PercentScale(modifier: Modifier) {
    val c = SdrTheme.colors
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val labelSize = 9.sp.toPx()
        val marks = intArrayOf(100, 75, 50, 25, 0)
        marks.forEachIndexed { index, pct ->
            val y = h * index.toFloat() / (marks.size - 1)
            val long = index == 0 || index == marks.lastIndex
            drawLine(
                color = if (long) c.borderStrong else c.borderSubtle,
                start = Offset(0f, y),
                end = Offset(if (long) w * 0.55f else w * 0.34f, y),
                strokeWidth = if (long) 1.2f else 0.8f
            )
            drawContext.canvas.nativeCanvas.drawText(
                pct.toString(),
                w * 0.6f,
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
 * 刻线按调音台的推子刻度等距排布（0 / -5 / -10 / -20 / -40 / -∞），
 * 推子和右侧电平表都用这一套坐标，所以帽子和电平柱顶到哪条线就是多少 dB。
 */
@Composable
private fun DbScale(modifier: Modifier) {
    val c = SdrTheme.colors
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val tickLen = w * 0.34f
        val labelSize = 9.sp.toPx()
        FADER_MARKS_DB.forEachIndexed { index, _ ->
            // 0 dB 在顶、−∞ 在底：比例从顶往底递增
            val y = h * index.toFloat() / (FADER_MARKS_DB.size - 1)
            // 主刻线：带整数的几条画粗一点，-∞ 也画粗，方便对位
            val long = index <= 1 || index == FADER_MARKS_DB.lastIndex
            drawLine(
                color = if (long) c.borderStrong else c.borderSubtle,
                start = Offset(0f, y),
                end = Offset(if (long) w * 0.55f else tickLen, y),
                strokeWidth = if (long) 1.2f else 0.8f
            )
            drawContext.canvas.nativeCanvas.drawText(
                FADER_MARK_LABELS[index],
                w * 0.6f,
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
 * 竖向推子。
 *
 * [position] 是行程比例（0=底、1=顶），换算成 dB 或音量由调用方决定——
 * 通道推子走调音台刻度，总推子走系统音量的档位比例。
 *
 * 不使用 Slider 旋转摆放：旋转后控件的布局尺寸与实际绘制区域不一致，
 * 手指位置和滑块会差出一截。这里直接用 Canvas 画，手势按容器高度换算。
 */
@Composable
private fun StripFader(
    position: Float,
    muted: Boolean,
    onChange: (Float) -> Unit,
    modifier: Modifier
) {
    val c = SdrTheme.colors
    Box(
        modifier = modifier
            .pointerInput(Unit) {
                detectVerticalDragGestures { change, _ ->
                    onChange((1f - change.position.y / size.height).coerceIn(0f, 1f))
                }
            }
            .pointerInput(Unit) {
                detectTapGestures { pos ->
                    onChange((1f - pos.y / size.height).coerceIn(0f, 1f))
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
            val pos = position.coerceIn(0f, 1f)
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
 * 竖向电平表：从底往上填充，与刻度和推子共用同一套坐标。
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

        val frac = dbToPos(db)
        if (frac <= 0f) { return@Canvas }

        val top = h * (1f - frac)
        val yellowTop = h * (1f - dbToPos(MIXER_YELLOW_DB))
        val redTop = h * (1f - dbToPos(MIXER_RED_DB))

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
