package org.sdrpp.nativeapp.ui.chart

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.BoxWithConstraints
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
import org.sdrpp.nativeapp.core.SPECTRUM_CEIL_DB
import org.sdrpp.nativeapp.core.SPECTRUM_FLOOR_DB
import org.sdrpp.nativeapp.core.WaterfallBuffer
import org.sdrpp.nativeapp.ui.theme.ChartColors
import org.sdrpp.nativeapp.ui.theme.ColormapStyle
import org.sdrpp.nativeapp.ui.theme.SdrTheme
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 频谱 + 瀑布，布局与滚动方式对齐 SDR++ 桌面版。
 *
 * ```
 * ┌──────────────────────────┐
 * │ 频率刻度尺        24dp    │
 * ├──────────────────────────┤
 * │ FFT 频谱曲线      32%     │  黑底 + 曲线
 * ├──────────────────────────┤
 * │ 瀑布             68%     │  新行从顶部进入，每帧下移 1 像素
 * └──────────────────────────┘
 * ```
 *
 * 瀑布的三条硬约束（决定了它看起来像不像原版）：
 *
 * 1. **1:1 像素映射**。位图高度 == 瀑布区的实际像素高度，一行数据正好占一个像素。
 *    如果位图固定 512 行再缩放显示，每行只占 0.7 个像素，位移会在 0/1 像素之间跳动，
 *    时间轴就不均匀——这是"像闪屏"的直接原因。
 *
 * 2. **整体下移，不用环形缓冲**。环形缓冲按索引正序绘制时视觉顺序是"最旧在顶部"，
 *    绕回一圈必然跳变；要修正得倒序绘制，而 drawImage 只能正序。
 *    每帧把位图下移 1px 再写顶部，方向绝对正确、没有任何跳变点。
 *
 * 3. **ImageBitmap 必须每帧重建包装**。`remember { bmp.asImageBitmap() }` 会让 Skia
 *    连同上行的 GPU 纹理一起缓存，底层 Bitmap 改了也不重传，表现就是瀑布完全静止。
 *
 * 历史时长 = 瀑布像素高度 / FFT 刷新率。400px @ 20fps ≈ 20 秒。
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
    connected: Boolean = true
) {
    val chart = SdrTheme.chart
    val colors = SdrTheme.colors
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val textMeasurer = rememberTextMeasurer()

    val bins = waterfall.bins

    val rulerH = with(density) { 24.dp.toPx() }
    val edgeAvoidPx = with(density) { 24.dp.toPx() }
    val vfoGrabPx = with(density) { 28.dp.toPx() }

    BoxWithConstraints(modifier = modifier) {
        // 先算出各区高度，位图按瀑布区的真实像素高度创建（1:1）
        val totalH = constraints.maxHeight.toFloat()
        val plotTotal = (totalH - rulerH).coerceAtLeast(1f)
        val fftH = plotTotal * 0.32f
        val fftTop = rulerH
        val wfTop = rulerH + fftH
        val wfH = (totalH - wfTop).coerceAtLeast(1f)
        val rows = wfH.roundToInt().coerceAtLeast(8)

        val waterfallBmp = remember(bins, rows) {
            Bitmap.createBitmap(bins, rows, Bitmap.Config.ARGB_8888)
        }
        val shiftCanvas = remember(waterfallBmp) { android.graphics.Canvas(waterfallBmp) }

        var tick by remember { mutableLongStateOf(0L) }
        val waterfallImage = remember(tick) { waterfallBmp.asImageBitmap() }

        val lut = remember(colormap) { Colormaps.lut(colormap) }
        val linePixels = remember(bins) { IntArray(bins) }

        LaunchedEffect(waterfall, rows) {
            // 底色填成色图最低端，避免未写满时露出透明像素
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

                        // 1) 整幅下移 1 像素（正好一行）
                        shiftCanvas.drawBitmap(waterfallBmp, 0f, 1f, null)
                        // 2) 新行写到顶部
                        waterfallBmp.setPixels(linePixels, 0, bins, 0, 0, bins, 1)

                        lastPushed = pushed
                        tick++
                    }
                }
            }
        }

        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(controller, state.tuning.spanHz) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val width = size.width.toFloat()
                        if (width <= 0f) return@awaitEachGesture

                        // 屏幕左右边缘 24dp 留给系统返回手势，不抢
                        val atEdge = down.position.x < edgeAvoidPx ||
                            down.position.x > width - edgeAvoidPx
                        if (atEdge) {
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
                                wentMulti = true
                                val zoom = ev.calculateZoom()
                                val pan = ev.calculatePan()

                                if (zoom > 0f && zoom != 1f) {
                                    val anchor = state.tuning.centerHz +
                                        ((down.position.x / width) - 0.5f)
                                            .times(state.tuning.spanHz).toLong()
                                    controller.zoomBy(zoom, anchor)
                                }
                                if (pan.x != 0f) controller.panByFraction(pan.x / width)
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

                        // 没拖动就是单击：把频率放到点到的位置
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

            drawRect(color = chart.canvasBg, size = Size(w, size.height))

            // ---- 频率刻度与网格（只画在 FFT 区，瀑布区留干净给信号）
            drawFrequencyGrid(
                textMeasurer, state, chart, colors.textTertiary,
                rulerH, fftTop, fftH, w
            )

            // ---- FFT 曲线
            if (connected && spectrum.isNotEmpty()) {
                drawSpectrumFill(spectrum, chart.fftFillTop, fftTop, fftH, w)
                if (peakHold.isNotEmpty()) {
                    drawSpectrumPath(peakHold, chart.peakHold, fftTop, fftH, w, 1.dp.toPx())
                }
                drawSpectrumPath(spectrum, chart.fftLine, fftTop, fftH, w, 1.5.dp.toPx())
            } else {
                drawEmptyLabel(textMeasurer, w, fftTop, fftH, colors.textTertiary)
            }

            // ---- 瀑布（1:1，纵向不缩放）
            if (connected) {
                drawImage(
                    image = waterfallImage,
                    srcOffset = IntOffset.Zero,
                    srcSize = IntSize(bins, rows),
                    dstOffset = IntOffset(0, wfTop.roundToInt()),
                    dstSize = IntSize(w.roundToInt(), rows),
                    filterQuality = FilterQuality.None
                )
            }

            // ---- FFT 与瀑布的分隔线
            drawLine(
                color = chart.rulerTick,
                start = Offset(0f, wfTop),
                end = Offset(w, wfTop),
                strokeWidth = 1.dp.toPx()
            )

            // ---- 噪声底参考线
            drawLine(
                color = chart.threshold.copy(alpha = 0.45f),
                start = Offset(0f, fftTop + fftH * 0.88f),
                end = Offset(w, fftTop + fftH * 0.88f),
                strokeWidth = 1.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(
                    floatArrayOf(6.dp.toPx(), 6.dp.toPx())
                )
            )

            if (connected) {
                // ---- 带宽遮罩：贯穿 FFT 与瀑布
                val bwPx = (state.demod.bandwidthHz.toFloat() / state.tuning.spanHz) * w
                val vfoX = w / 2f + (state.tuning.vfoOffsetHz.toFloat() / state.tuning.spanHz) * w
                drawRect(
                    color = chart.bandFillActive,
                    topLeft = Offset(vfoX - bwPx / 2f, fftTop),
                    size = Size(bwPx.coerceAtLeast(1f), plotTotal)
                )

                drawVfo(vfoX, fftTop, plotTotal, chart.vfo, chart.vfoBright)
            }

            @Suppress("UNUSED_EXPRESSION") tick
        }
    }
}

// ---------------------------------------------------------------- 绘制辅助

private fun dbToY(db: Float, top: Float, height: Float): Float {
    // 与瀑布共用同一动态范围，否则曲线和瀑布对"强/弱"的判断不一致
    val span = SPECTRUM_CEIL_DB - SPECTRUM_FLOOR_DB
    val v = ((db - SPECTRUM_FLOOR_DB) / span).coerceIn(0f, 1f)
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

private fun DrawScope.drawEmptyLabel(
    textMeasurer: TextMeasurer,
    w: Float,
    top: Float,
    height: Float,
    color: Color
) {
    val layout = textMeasurer.measure("—", TextStyle(fontSize = 14.sp, color = color))
    drawText(
        layout,
        topLeft = Offset(
            w / 2f - layout.size.width / 2f,
            top + height / 2f - layout.size.height / 2f
        )
    )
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
    // 刻度尺底衬：标签直接压在瀑布/曲线上会掉到 3:1 以下
    drawRect(
        color = chart.canvasBg.copy(alpha = 0.94f),
        topLeft = Offset(0f, 0f),
        size = Size(w, rulerH)
    )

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

    drawPath(Path().apply {
        moveTo(x - hw, top)
        lineTo(x + hw, top)
        lineTo(x, top + hh)
        close()
    }, bright)

    drawPath(Path().apply {
        moveTo(x - hw, top + height)
        lineTo(x + hw, top + height)
        lineTo(x, top + height - hh)
        close()
    }, bright)
}
