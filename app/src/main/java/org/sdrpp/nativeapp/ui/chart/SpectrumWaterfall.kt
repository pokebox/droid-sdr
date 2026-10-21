package org.sdrpp.nativeapp.ui.chart

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.sdrpp.nativeapp.core.FreqFormat
import org.sdrpp.nativeapp.core.SdrController
import org.sdrpp.nativeapp.core.SdrUiState
import org.sdrpp.nativeapp.core.WaterfallBuffer
import org.sdrpp.nativeapp.ui.theme.ChartColors
import org.sdrpp.nativeapp.ui.theme.ColormapStyle
import org.sdrpp.nativeapp.ui.theme.SdrTheme
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 频谱 + 瀑布视图。
 *
 * 手势走**显式状态机**而不是多个识别器竞争，因为单指调谐与双指平移的边界必须严格判定：
 * 两个识别器嵌套时，第二根手指落下会产生一个 1dp 的伪造平移，表现为"想缩放却先跳了一下频率"。
 *
 * | 手势 | 行为 | 惯性 |
 * |------|------|------|
 * | 单指水平拖动 | 调谐（移动 VFO） | 无，松手即停 |
 * | 双指捏合 | 缩放跨度，锚点固定 | 无 |
 * | 双指拖动 | 平移频谱窗口 | 无，松手即停 |
 * | 单击 | 该位置放置 VFO | — |
 * | 左右边缘 24dp 内 | 不响应，留给侧边面板 | — |
 *
 * 精调（原设计的"长按降灵敏度"）改为显式步进按钮：隐藏手势不可发现，
 * 而步进档位既能精确到 1 Hz，也能一眼看见当前步长。
 */
@Composable
fun SpectrumWaterfall(
    state: SdrUiState,
    spectrum: FloatArray,
    peakHold: FloatArray,
    waterfall: WaterfallBuffer,
    colormap: ColormapStyle,
    controller: SdrController,
    modifier: Modifier = Modifier,
    showPeakHold: Boolean = true
) {
    val chart = SdrTheme.chart
    val colors = SdrTheme.colors
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val textMeasurer = rememberTextMeasurer()

    val bins = waterfall.bins
    val rows = waterfall.maxRows

    // 位图一次分配、长期复用；每帧只写一行，绝不重建
    val waterfallBmp = remember(bins, rows) {
        Bitmap.createBitmap(bins, rows, Bitmap.Config.ARGB_8888)
    }
    val waterfallImage = remember(waterfallBmp) { waterfallBmp.asImageBitmap() }

    val lut = remember(colormap) { Colormaps.lut(colormap) }
    val linePixels = remember(bins) { IntArray(bins) }

    /** 下一个写入行（环形）。该位置永远是"最旧"的一行。 */
    val headRow = remember { intArrayOf(0) }
    var tick by remember { mutableLongStateOf(0L) }

    val edgeAvoidPx = with(density) { 24.dp.toPx() }
    val vfoGrabPx = with(density) { 28.dp.toPx() }

    // 每帧把新增的瀑布行灌入位图，然后递增 tick 触发重绘。
    // 积压超过一行时只补最新的：视觉上等价，但避免了后台恢复后连续追帧。
    LaunchedEffect(waterfall) {
        // 预填为色图最低端（近黑）。
        // 不能重复第一帧来填满：垂直方向完全相同的行会渲染成竖条纹，看起来像信号，
        // 比空着更糟（实机试过）。纯色预填让瀑布如实从顶部开始积累。
        java.util.Arrays.fill(linePixels, lut.argb[0])
        for (y in 0 until rows) {
            waterfallBmp.setPixels(linePixels, 0, bins, 0, y, bins, 1)
        }

        var lastPushed = waterfall.totalPushed
        while (true) {
            withFrameNanos {
                val pushed = waterfall.totalPushed
                if (pushed > lastPushed && waterfall.rowCount() > 0) {
                    val line = waterfall.row(waterfall.rowCount() - 1)
                    mapLineToArgb(line, lut, linePixels)
                    waterfallBmp.setPixels(linePixels, 0, bins, 0, headRow[0], bins, 1)
                    headRow[0] = (headRow[0] + 1) % rows
                    lastPushed = pushed
                    tick++
                }
            }
        }
    }

    Box(modifier = modifier) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(controller, state.tuning.spanHz) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val width = size.width.toFloat()
                        if (width <= 0f) return@awaitEachGesture

                        // 左右边缘留给侧边面板的拉出手势
                        val atEdge = down.position.x < edgeAvoidPx ||
                            down.position.x > width - edgeAvoidPx
                        if (atEdge) {
                            // 不消费，等这一轮手势自然结束
                            do {
                                val e = awaitPointerEvent()
                            } while (e.changes.any { it.pressed })
                            return@awaitEachGesture
                        }

                        val vfoScreenX = width / 2f +
                            (state.tuning.vfoOffsetHz.toFloat() / state.tuning.spanHz) * width
                        val grabVfo = abs(down.position.x - vfoScreenX) < vfoGrabPx

                        var totalMove = 0f
                        var wentMulti = false
                        var tuning = grabVfo
                        var lastHaptic = 0L

                        while (true) {
                            val ev = awaitPointerEvent()
                            val pressed = ev.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break

                            if (pressed.size >= 2) {
                                // 进入双指模式后，之前累积的单指位移一律作废
                                wentMulti = true
                                val zoom = ev.calculateZoom()
                                val pan = ev.calculatePan()

                                if (zoom > 0f && zoom != 1f) {
                                    // 锚点 = 两指中点对应的频率，缩放时该频率保持不动
                                    val anchor = state.tuning.centerHz +
                                        ((down.position.x / width) - 0.5f)
                                            .times(state.tuning.spanHz).toLong()
                                    controller.zoomBy(zoom, anchor)
                                }
                                if (pan.x != 0f) {
                                    controller.panByFraction(pan.x / width)
                                }
                                ev.changes.forEach { it.consume() }
                                totalMove += abs(pan.x)
                                continue
                            }

                            if (wentMulti) continue

                            val dx = pressed.first().positionChange().x
                            if (dx == 0f) continue

                            totalMove += abs(dx)
                            if (totalMove > 4.dp.toPx()) tuning = true
                            if (!tuning) continue

                            controller.tuneByFraction(dx / width)
                            pressed.first().consume()

                            val now = System.currentTimeMillis()
                            if (now - lastHaptic > 40L) {
                                lastHaptic = now
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        }

                        // 位移极小视作单击：在点击处放置 VFO
                        if (!wentMulti && totalMove < 8.dp.toPx()) {
                            val frac = (down.position.x / width) - 0.5f
                            controller.setVfoFrequency(
                                state.tuning.centerHz + (state.tuning.spanHz * frac).toLong()
                            )
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                    }
                }
        ) {
            val w = size.width
            val h = size.height
            val rulerH = 24.dp.toPx()
            val plotTop = rulerH
            val plotH = (h - rulerH).coerceAtLeast(1f)

            drawRect(color = chart.canvasBg, size = Size(w, h))

            // ---- 瀑布：环形位图分两段绘制，避免每帧搬移整块像素
            val head = headRow[0]
            val rowsF = rows.toFloat()
            val segA = rows - head           // head..rows-1，较旧，画在下方
            val segB = head                  // 0..head-1，较新，画在上方
            var yCursor = plotTop

            if (segB > 0) {
                val hh = plotH * (segB / rowsF)
                drawImage(
                    image = waterfallImage,
                    srcOffset = IntOffset(0, 0),
                    srcSize = IntSize(bins, segB),
                    dstOffset = IntOffset(0, yCursor.roundToInt()),
                    dstSize = IntSize(w.roundToInt(), max(1, hh.roundToInt())),
                    filterQuality = FilterQuality.None
                )
                yCursor += hh
            }
            if (segA > 0) {
                val hh = plotH * (segA / rowsF)
                drawImage(
                    image = waterfallImage,
                    srcOffset = IntOffset(0, head),
                    srcSize = IntSize(bins, segA),
                    dstOffset = IntOffset(0, yCursor.roundToInt()),
                    dstSize = IntSize(w.roundToInt(), max(1, hh.roundToInt())),
                    filterQuality = FilterQuality.None
                )
            }

            // ---- 刻度尺底衬
            // 不垫这一层的话，刻度文字会直接压在瀑布的亮信号上：Turbo 色图的黄白段
            // 与白色文字对比度会掉到 3:1 以下，实机截图已验证。
            drawRect(
                color = chart.canvasBg.copy(alpha = 0.92f),
                topLeft = Offset(0f, 0f),
                size = Size(w, rulerH)
            )

            // ---- 网格与频率刻度
            drawFrequencyGrid(textMeasurer, state, chart, colors.textTertiary, rulerH, plotTop, plotH, w)

            // ---- 噪声底参考线
            drawLine(
                color = chart.threshold.copy(alpha = 0.5f),
                start = Offset(0f, plotTop + plotH * 0.86f),
                end = Offset(w, plotTop + plotH * 0.86f),
                strokeWidth = 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(
                    floatArrayOf(6.dp.toPx(), 6.dp.toPx())
                )
            )

            // ---- 解调带宽遮罩
            val bwPx = (state.demod.bandwidthHz.toFloat() / state.tuning.spanHz) * w
            val vfoX = w / 2f + (state.tuning.vfoOffsetHz.toFloat() / state.tuning.spanHz) * w
            drawRect(
                color = chart.bandFillActive,
                topLeft = Offset(vfoX - bwPx / 2f, plotTop),
                size = Size(bwPx.coerceAtLeast(1f), plotH)
            )

            // ---- 频谱填充 + 曲线
            if (spectrum.isNotEmpty()) {
                drawSpectrumFill(spectrum, chart.fftFillTop, plotTop, plotH, w)
                if (showPeakHold && peakHold.isNotEmpty()) {
                    drawSpectrumPath(peakHold, chart.peakHold, plotTop, plotH, w, 1.dp.toPx())
                }
                drawSpectrumPath(spectrum, chart.fftLine, plotTop, plotH, w, 1.5.dp.toPx())
            }

            // ---- VFO 标记
            drawVfo(vfoX, plotTop, plotH, chart.vfo, chart.vfoBright)

            // 读取 tick 建立重绘依赖
            @Suppress("UNUSED_EXPRESSION") tick
        }
    }
}

// ---------------------------------------------------------------- 绘制辅助

/** dBFS(-120..-10) → 频谱区 Y 坐标。范围写死是为了让不同增益下的曲线有可比性。 */
private fun dbToY(db: Float, top: Float, height: Float): Float {
    val v = ((db + 120f) / 110f).coerceIn(0f, 1f)
    return top + height * (1f - v)
}

private fun DrawScope.drawSpectrumPath(
    data: FloatArray,
    color: Color,
    top: Float,
    height: Float,
    width: Float,
    strokeWidth: Float
) {
    val n = data.size
    if (n < 2) return
    val path = Path()
    val step = width / (n - 1)
    for (i in 0 until n) {
        val x = i * step
        val y = dbToY(data[i], top, height)
        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
    }
    drawPath(path, color, style = Stroke(width = strokeWidth))
}

private fun DrawScope.drawSpectrumFill(
    data: FloatArray,
    color: Color,
    top: Float,
    height: Float,
    width: Float
) {
    val n = data.size
    if (n < 2) return
    val path = Path()
    path.moveTo(0f, top + height)
    val step = width / (n - 1)
    for (i in 0 until n) {
        path.lineTo(i * step, dbToY(data[i], top, height))
    }
    path.lineTo(width, top + height)
    path.close()
    drawPath(path, color)
}

private fun DrawScope.drawFrequencyGrid(
    textMeasurer: TextMeasurer,
    state: SdrUiState,
    chart: ChartColors,
    labelColor: Color,
    rulerH: Float,
    plotTop: Float,
    plotH: Float,
    w: Float
) {
    val tickCount = if (w > 900f) 6 else 4
    val ticks = FreqFormat.axisTicks(state.tuning.centerHz, state.tuning.spanHz, tickCount)
    val style = TextStyle(fontSize = 10.sp, color = labelColor)

    ticks.forEachIndexed { i, hz ->
        val x = w * i / (tickCount - 1)
        drawLine(
            color = chart.grid,
            start = Offset(x, plotTop),
            end = Offset(x, plotTop + plotH),
            strokeWidth = 1f
        )
        val layout = textMeasurer.measure(FreqFormat.axisLabel(hz, state.tuning.spanHz), style)
        val tx = when (i) {
            0 -> 4f
            tickCount - 1 -> w - layout.size.width - 4f
            else -> x - layout.size.width / 2f
        }
        drawText(layout, topLeft = Offset(tx, (rulerH - layout.size.height) / 2f))
    }

    drawLine(
        color = chart.rulerTick,
        start = Offset(0f, plotTop),
        end = Offset(w, plotTop),
        strokeWidth = 1f
    )
}

private fun DrawScope.drawVfo(
    x: Float,
    top: Float,
    height: Float,
    color: Color,
    bright: Color
) {
    drawLine(
        color = color,
        start = Offset(x, top),
        end = Offset(x, top + height),
        strokeWidth = 2.dp.toPx()
    )
    val hw = 6.dp.toPx()
    val hh = 8.dp.toPx()

    val topHandle = Path().apply {
        moveTo(x - hw, top)
        lineTo(x + hw, top)
        lineTo(x, top + hh)
        close()
    }
    drawPath(topHandle, bright)

    val bottomHandle = Path().apply {
        moveTo(x - hw, top + height)
        lineTo(x + hw, top + height)
        lineTo(x, top + height - hh)
        close()
    }
    drawPath(bottomHandle, bright)
}
