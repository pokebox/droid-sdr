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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.sdrpp.nativeapp.core.FreqFormat
import org.sdrpp.nativeapp.core.SdrController
import org.sdrpp.nativeapp.core.SdrUiState
import org.sdrpp.nativeapp.core.VfoState
import org.sdrpp.nativeapp.core.WaterfallBuffer
import org.sdrpp.nativeapp.core.WaterfallScale
import org.sdrpp.nativeapp.core.vfoColor
import org.sdrpp.nativeapp.ui.theme.ChartColors
import org.sdrpp.nativeapp.ui.theme.ColormapStyle
import org.sdrpp.nativeapp.ui.theme.SdrTheme
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 频谱 + 瀑布。
 *
 * 布局与 SDR++ 一致：顶上是频率刻度，中间 FFT 曲线，下面瀑布，VFO 标记贯穿两者。
 *
 * 三条硬约束（都是踩坑换来的）：
 *
 * 1. **瀑布 1 行 = 1 个 FFT 帧，滚动 1 像素**。按刷新率整数倍跳行会让时间轴忽快忽慢；
 *    按帧推进才能让"信号持续多久"在图上可读。
 * 2. **位图宽度 = min(FFT 点数, 2048)**。16384 点直接建位图是 52MB，必然 OOM；
 *    降采样时取每组的**最大值**，窄带信号不会因为抽点而消失。
 * 3. **缩放靠裁剪，不靠重算 FFT**。位图始终覆盖整个采样带宽，显示窗口只是取其中一段，
 *    所以缩放/平移是零成本的，频谱不会因为缩放而重新收敛。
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
    val st by rememberUpdatedState(state)

    val rulerH = with(density) { 22.dp.toPx() }
    val vfoHitPx = with(density) { 22.dp.toPx() }

    BoxWithConstraints(modifier = modifier) {
        val totalH = constraints.maxHeight.toFloat()
        val fftH = max(1f, (totalH - rulerH) * 0.34f)
        val fftTop = rulerH
        val wfTop = rulerH + fftH
        val wfH = max(1f, totalH - wfTop)
        val rows = wfH.roundToInt().coerceAtLeast(8)

        // 位图列数：点数超过 2048 时按组取最大值降采样
        val binCount = waterfall.bins.coerceAtLeast(2)
        val cols = minOf(binCount, 2048)
        val group = max(1, binCount / cols)

        val bmpW = cols
        val waterfallBmp = remember(bmpW, rows) {
            Bitmap.createBitmap(bmpW, rows, Bitmap.Config.ARGB_8888)
        }
        // 位图是一个环形行缓冲：最新的行写在 head，head 递减。
        // 这样"新行从顶部进入"只需要两段裁剪绘制，不用把整幅位图平移 1 像素
        // ——后者是位图自拷贝，Skia 在不同设备上的行为不一致，是瀑布花屏的常见来源。
        val headState = remember(bmpW, rows) { intArrayOf(0) }

        // 每写一行就换一个新的 ImageBitmap 包装，否则 Skia 会连纹理一起缓存，画面静止
        var frameTick by remember { mutableIntStateOf(0) }
        val waterfallImage = remember(frameTick) { waterfallBmp.asImageBitmap() }

        val lut = remember(colormap) { Colormaps.lut(colormap) }
        val pixels = remember(bmpW) { IntArray(bmpW) }
        val lineBytes = remember(bmpW) { ByteArray(bmpW) }

        // 双击判定用：跨手势保持上一次单击时间
        var lastTapAt by remember { mutableLongStateOf(0L) }

        LaunchedEffect(waterfallBmp, binCount, rows, lut) {
            java.util.Arrays.fill(pixels, lut.argb[0])
            for (y in 0 until rows) {
                waterfallBmp.setPixels(pixels, 0, bmpW, 0, y, bmpW, 1)
            }
            headState[0] = 0
            var lastPushed = waterfall.totalPushed
            while (true) {
                withFrameNanos {
                    val pushed = waterfall.totalPushed
                    if (pushed > lastPushed && waterfall.rowCount() > 0) {
                        // 一帧最多推进一行，跳帧时只保留最新行（时间轴宁可慢，不要跳）
                        val line = waterfall.row(waterfall.rowCount() - 1)
                        val disp = st.display
                        downsampleToBytes(line, group, bmpW, disp.floorDb, disp.ceilDb, lineBytes)
                        mapLineToArgb(lineBytes, lut, pixels)

                        var head = headState[0] - 1
                        if (head < 0) head = rows - 1
                        headState[0] = head
                        waterfallBmp.setPixels(pixels, 0, bmpW, 0, head, bmpW, 1)

                        lastPushed = pushed
                        frameTick++
                    }
                }
            }
        }

        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val width = size.width.toFloat()
                        if (width <= 0f) return@awaitEachGesture

                        fun xOf(hz: Long): Float {
                            val v = st.view
                            return ((hz - v.startHz).toDouble() / v.spanHz * width).toFloat()
                        }

                        fun hzAt(x: Float): Long {
                            val v = st.view
                            return v.startHz + (v.spanHz * (x / width)).toLong()
                        }

                        // 命中哪个 VFO：距离最近且在阈值内
                        var grabbed: VfoState? = null
                        var bestDist = Float.MAX_VALUE
                        for (v in st.vfos) {
                            val d = abs(xOf(v.markerHz) - down.position.x)
                            if (d < vfoHitPx && d < bestDist) {
                                bestDist = d
                                grabbed = v
                            }
                        }

                        var tuningId = grabbed?.id ?: st.selectedVfo?.id ?: -1
                        var multi = false
                        var moved = 0f
                        var lastHaptic = 0L

                        if (grabbed != null && grabbed.id != st.selectedVfoId) {
                            controller.selectVfo(grabbed.id)
                        }

                        while (true) {
                            val ev = awaitPointerEvent()
                            val pressed = ev.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break

                            if (pressed.size >= 2) {
                                multi = true
                                val zoom = ev.calculateZoom()
                                val pan = ev.calculatePan()
                                if (zoom > 0f && zoom != 1f) {
                                    controller.zoomBy(zoom, hzAt(down.position.x))
                                }
                                if (pan.x != 0f) controller.panByFraction(pan.x / width)
                                ev.changes.forEach { it.consume() }
                                continue
                            }
                            if (multi) continue

                            val dx = pressed.first().positionChange().x
                            if (dx == 0f) continue
                            moved += abs(dx)
                            if (tuningId > 0) {
                                controller.tuneVfoByFraction(tuningId, dx / width)
                                pressed.first().consume()
                                val now = System.currentTimeMillis()
                                if (now - lastHaptic > 40L) {
                                    lastHaptic = now
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                            }
                        }

                        // 没有拖动 = 单击：把选中 VFO 移到点到的位置；
                        // 300ms 内的第二次单击视为双击 → 复位缩放
                        if (!multi && moved < 8.dp.toPx()) {
                            val now = System.currentTimeMillis()
                            if (now - lastTapAt < 300L) {
                                controller.resetZoom()
                                lastTapAt = 0L
                            } else {
                                lastTapAt = now
                                if (grabbed != null) {
                                    controller.selectVfo(grabbed.id)
                                } else {
                                    st.selectedVfo?.let {
                                        controller.setVfoFreq(it.id, hzAt(down.position.x))
                                    }
                                }
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        }
                    }
                }
        ) {
            val w = size.width

            drawRect(color = chart.canvasBg, size = Size(w, size.height))

            drawRuler(textMeasurer, st, chart, colors.textTertiary, rulerH, fftTop, fftH, w)

            // FFT 曲线
            if (connected && spectrum.isNotEmpty()) {
                drawSpectrumFill(spectrum, st.display, chart.fftFillTop, fftTop, fftH, w)
                if (peakHold.isNotEmpty() && peakHold.size == spectrum.size) {
                    drawSpectrumPath(peakHold, st.display, chart.peakHold, fftTop, fftH, w, 1f)
                }
                drawSpectrumPath(spectrum, st.display, chart.fftLine, fftTop, fftH, w, 1.5.dp.toPx())
            } else {
                drawEmptyLabel(textMeasurer, w, fftTop, fftH, colors.textTertiary)
            }

            // 瀑布：按显示窗口裁剪 + 横向缩放到视图宽度
            if (connected && bmpW > 0) {
                val bandStart = st.hwCenterHz - st.sampleRateHz / 2
                val sr = st.sampleRateHz.toDouble().coerceAtLeast(1.0)
                val x0 = (((st.view.startHz - bandStart) / sr) * bmpW).toFloat().coerceIn(0f, bmpW - 1f)
                val x1 = (((st.view.endHz - bandStart) / sr) * bmpW).toFloat().coerceIn(x0 + 1f, bmpW.toFloat())
                val sw = (x1 - x0).roundToInt().coerceIn(1, bmpW - x0.roundToInt())
                val sx = x0.roundToInt()
                val dstW = w.roundToInt()
                val top = wfTop.roundToInt()

                // 环形缓冲分两段：head..rows-1 是最新的（画在上方），0..head-1 接在下面
                val head = headState[0]
                val newestH = rows - head
                if (newestH > 0) {
                    drawImage(
                        image = waterfallImage,
                        srcOffset = IntOffset(sx, head),
                        srcSize = IntSize(sw, newestH),
                        dstOffset = IntOffset(0, top),
                        dstSize = IntSize(dstW, newestH),
                        filterQuality = FilterQuality.Low
                    )
                }
                if (head > 0) {
                    drawImage(
                        image = waterfallImage,
                        srcOffset = IntOffset(sx, 0),
                        srcSize = IntSize(sw, head),
                        dstOffset = IntOffset(0, top + newestH),
                        dstSize = IntSize(dstW, head),
                        filterQuality = FilterQuality.Low
                    )
                }
            }

            drawLine(
                color = chart.rulerTick,
                start = Offset(0f, wfTop),
                end = Offset(w, wfTop),
                strokeWidth = 1.dp.toPx()
            )

            // VFO 标记：带宽阴影 + 竖线 + 标签
            if (connected) {
                st.vfos.forEach { v ->
                    val x = ((v.markerHz - st.view.startHz).toDouble() / st.view.spanHz * w).toFloat()
                    if (x < -40f || x > w + 40f) return@forEach
                    val selected = v.id == st.selectedVfoId
                    val bwPx = (v.bandwidthHz.toDouble() / st.view.spanHz * w).toFloat()
                    val color = vfoColor(v.slot)

                    drawRect(
                        color = color.copy(alpha = if (selected) 0.16f else 0.08f),
                        topLeft = Offset(x - bwPx / 2f, fftTop),
                        size = Size(bwPx.coerceAtLeast(1f), totalH - fftTop)
                    )
                    drawLine(
                        color = if (selected) color else color.copy(alpha = 0.65f),
                        start = Offset(x, fftTop),
                        end = Offset(x, totalH),
                        strokeWidth = if (selected) 2.dp.toPx() else 1.5.dp.toPx()
                    )
                    if (selected) {
                        val hw = 5.dp.toPx()
                        drawPath(Path().apply {
                            moveTo(x - hw, fftTop)
                            lineTo(x + hw, fftTop)
                            lineTo(x, fftTop + 7.dp.toPx())
                            close()
                        }, color)
                    }
                    // 标签：频率 + 模式，只在选中或空间足够时画
                    val label = textMeasurer.measure(
                        "${v.slot + 1} ${FreqFormat.compact(v.freqHz, 4)} ${v.mode.label}",
                        TextStyle(
                            fontSize = 9.sp,
                            color = if (selected) color else color.copy(alpha = 0.75f),
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                        )
                    )
                    val lx = (x - label.size.width / 2f).coerceIn(2f, w - label.size.width - 2f)
                    drawText(label, topLeft = Offset(lx, fftTop + 8.dp.toPx()))
                }
            }
        }
    }
}

// ---------------------------------------------------------------- 绘制辅助

/** 把 FFT 行按组取最大值压到 cols 个灰度字节。取最大值才能保住窄带尖峰。 */
private fun downsampleToBytes(
    line: ByteArray,
    group: Int,
    cols: Int,
    floorDb: Float,
    ceilDb: Float,
    out: ByteArray
) {
    if (group <= 1 && line.size >= cols) {
        System.arraycopy(line, 0, out, 0, cols)
        return
    }
    for (c in 0 until cols) {
        var best = 0
        val from = c * group
        val to = minOf(from + group, line.size)
        for (i in from until to) {
            val v = line[i].toInt() and 0xFF
            if (v > best) best = v
        }
        out[c] = best.toByte()
    }
}

private fun dbToY(db: Float, floorDb: Float, ceilDb: Float, top: Float, height: Float): Float {
    val span = (ceilDb - floorDb).coerceAtLeast(1f)
    val v = ((db - floorDb) / span).coerceIn(0f, 1f)
    return top + height * (1f - v)
}

private fun DrawScope.drawSpectrumPath(
    data: FloatArray,
    disp: org.sdrpp.nativeapp.core.DisplayConfig,
    color: Color,
    top: Float,
    height: Float,
    width: Float,
    strokeWidth: Float
) {
    val n = data.size
    if (n < 2) return
    // 4096 点逐点 lineTo 在 30fps 下是纯浪费：每 2px 取一个点足够
    val stepPx = 2f
    val stride = max(1, (n / (width / stepPx)).toInt())
    val path = Path()
    var first = true
    var i = 0
    while (i < n) {
        val x = width * i / (n - 1)
        val y = dbToY(data[i], disp.floorDb, disp.ceilDb, top, height)
        if (first) {
            path.moveTo(x, y)
            first = false
        } else {
            path.lineTo(x, y)
        }
        i += stride
    }
    drawPath(path, color, style = Stroke(width = strokeWidth))
}

private fun DrawScope.drawSpectrumFill(
    data: FloatArray,
    disp: org.sdrpp.nativeapp.core.DisplayConfig,
    color: Color,
    top: Float,
    height: Float,
    width: Float
) {
    val n = data.size
    if (n < 2) return
    val stride = max(1, (n / (width / 2f)).toInt())
    val path = Path()
    path.moveTo(0f, top + height)
    var i = 0
    while (i < n) {
        path.lineTo(width * i / (n - 1), dbToY(data[i], disp.floorDb, disp.ceilDb, top, height))
        i += stride
    }
    path.lineTo(width, dbToY(data[n - 1], disp.floorDb, disp.ceilDb, top, height))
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
    val layout = textMeasurer.measure("未连接设备", TextStyle(fontSize = 13.sp, color = color))
    drawText(
        layout,
        topLeft = Offset(w / 2f - layout.size.width / 2f, top + height / 2f - layout.size.height / 2f)
    )
}

private fun DrawScope.drawRuler(
    textMeasurer: TextMeasurer,
    state: SdrUiState,
    chart: ChartColors,
    labelColor: Color,
    rulerH: Float,
    plotTop: Float,
    plotH: Float,
    w: Float
) {
    drawRect(color = chart.canvasBg.copy(alpha = 0.96f), topLeft = Offset(0f, 0f), size = Size(w, rulerH))

    val tickCount = if (w > 900f) 7 else 5
    val ticks = FreqFormat.axisTicks(state.view.centerHz, state.view.spanHz, tickCount)
    val style = TextStyle(fontSize = 9.sp, color = labelColor)

    ticks.forEachIndexed { i, hz ->
        val x = w * i / (tickCount - 1)
        drawLine(chart.grid, Offset(x, plotTop), Offset(x, plotTop + plotH), strokeWidth = 1f)
        val layout = textMeasurer.measure(FreqFormat.axisLabel(hz, state.view.spanHz), style)
        val tx = when (i) {
            0 -> 3f
            tickCount - 1 -> w - layout.size.width - 3f
            else -> x - layout.size.width / 2f
        }
        drawText(layout, topLeft = Offset(tx, (rulerH - layout.size.height) / 2f))
    }

    drawLine(chart.rulerTick, Offset(0f, plotTop), Offset(w, plotTop), strokeWidth = 1f)
}
