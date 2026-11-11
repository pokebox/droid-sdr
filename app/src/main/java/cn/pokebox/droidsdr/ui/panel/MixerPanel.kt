package cn.pokebox.droidsdr.ui.panel

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cn.pokebox.droidsdr.core.FreqFormat
import cn.pokebox.droidsdr.core.SdrController
import cn.pokebox.droidsdr.core.SdrUiState
import cn.pokebox.droidsdr.core.VfoState
import cn.pokebox.droidsdr.core.normalizeDb
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import kotlin.math.max

/** 电平表量程与分段，与通道面板那条横向电平条保持一致。 */
private const val MIXER_FLOOR_DB = -60f
private const val MIXER_CEIL_DB = 0f
private const val MIXER_YELLOW_DB = -18f
private const val MIXER_RED_DB = -6f

/**
 * 调音台。
 *
 * 全屏独立页面而不是弹出层：每路一个竖向通道条，通道一多就要横向滚动，
 * 弹层在手机上高度不够，推子和电平表都会被压扁。
 *
 * 所有操作都直接走 [SdrController]，与主界面共用同一份状态：
 * 这里调音量、静音、录制，主界面的面板和 VFO 条会同步变化，反之亦然。
 */
@Composable
fun MixerScreen(
    state: SdrUiState,
    controller: SdrController,
    onClose: () -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    // 两个电平流在这里各订阅一次：20fps 的更新只影响本页面，
    // 不会把频谱、抽屉那些跟着一起重组。
    val outLevels by controller.levels.collectAsStateWithLifecycle()
    val chLevels by controller.rawLevels.collectAsStateWithLifecycle()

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
                    "${state.vfos.size} 个通道",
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
                        MixerStrip(
                            vfo = vfo,
                            channelDb = chLevels[vfo.id] ?: vfo.rawLevelDb,
                            outputDb = outLevels[vfo.id] ?: vfo.levelDb,
                            recording = vfo.id in state.channelRecordingIds,
                            controller = controller
                        )
                    }
                }
            }
        }
    }
}

/**
 * 一路通道条：从上到下是标签、推子＋双电平表、静音与录制。
 *
 * 高度全部来自父约束，推子和电平表用 weight 占满剩余空间，
 * 所以竖屏手机、横屏平板、平板分栏都能自适应，不用各写一套尺寸。
 */
@Composable
private fun MixerStrip(
    vfo: VfoState,
    channelDb: Float,
    outputDb: Float,
    recording: Boolean,
    controller: SdrController
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type

    Column(
        modifier = Modifier
            .width(116.dp)
            .fillMaxHeight()
            .background(c.bgSurface, RoundedCornerShape(12.dp))
            .border(1.dp, c.borderSubtle, RoundedCornerShape(12.dp))
            .padding(horizontal = 8.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${vfo.slot + 1}",
                style = t.sectionHeader,
                color = c.accentPrimary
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

        Spacer(Modifier.height(10.dp))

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
            Spacer(Modifier.width(12.dp))
            VerticalMeter(
                db = channelDb,
                muted = vfo.muted,
                modifier = Modifier
                    .width(20.dp)
                    .fillMaxHeight()
            )
            Spacer(Modifier.width(6.dp))
            VerticalMeter(
                db = outputDb,
                muted = vfo.muted,
                modifier = Modifier
                    .width(20.dp)
                    .fillMaxHeight()
            )
        }

        Spacer(Modifier.height(6.dp))
        // 标签与上面两条电平表对齐：先让开推子占的宽度（34 + 12），
        // 再按电平条的列宽（20 + 6 + 20）排，两边结构必须一致，否则标签会歪。
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center
        ) {
            Spacer(Modifier.width(46.dp))
            Text(
                "CH",
                style = t.caption,
                color = c.textHint,
                maxLines = 1,
                softWrap = false,
                textAlign = TextAlign.Center,
                modifier = Modifier.width(20.dp)
            )
            Spacer(Modifier.width(6.dp))
            Text(
                "OUT",
                style = t.caption,
                color = c.textHint,
                maxLines = 1,
                softWrap = false,
                textAlign = TextAlign.Center,
                modifier = Modifier.width(20.dp)
            )
        }

        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = { controller.setVfoMuted(vfo.id, !vfo.muted, force = true) },
                modifier = Modifier.size(36.dp)
            ) {
                Icon(
                    if (vfo.muted) Icons.Default.VolumeOff else Icons.Default.VolumeUp,
                    contentDescription = if (vfo.muted) "取消静音" else "静音",
                    tint = if (vfo.muted) c.danger else c.textSecondary,
                    modifier = Modifier.size(19.dp)
                )
            }
            IconButton(
                onClick = { controller.toggleChannelRecording(vfo.id) },
                modifier = Modifier.size(36.dp)
            ) {
                Icon(
                    if (recording) Icons.Default.Stop else Icons.Default.FiberManualRecord,
                    contentDescription = if (recording) "停止录制" else "开始录制",
                    tint = if (recording) c.danger else c.textSecondary,
                    modifier = Modifier.size(19.dp)
                )
            }
        }
    }
}

/**
 * 竖向音量推子。
 *
 * 不使用 Slider 旋转摆放：旋转后控件的布局尺寸与实际绘制区域不一致，
 * 手指位置和滑块会差出一截。这里直接用 Canvas 画，手势按容器高度换算比例。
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
                detectVerticalDragGestures { change, _ ->
                    val f = 1f - (change.position.y / size.height).coerceIn(0f, 1f)
                    onChange(f)
                }
            }
            .pointerInput(Unit) {
                detectTapGestures { pos ->
                    val f = 1f - (pos.y / size.height).coerceIn(0f, 1f)
                    onChange(f)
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
            val v = value.coerceIn(0f, 1f)
            val fillH = h * v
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
 * 分段配色与横向电平条一致（下段绿、中段黄、上段红），这样"峰值落在哪一档"
 * 在竖向也是同一个读法。静音时整条不填充，因为送出去的就是静音。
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
