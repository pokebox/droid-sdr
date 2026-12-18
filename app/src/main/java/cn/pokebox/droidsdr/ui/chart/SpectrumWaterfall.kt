package cn.pokebox.droidsdr.ui.chart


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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.pokebox.droidsdr.core.BandEntry
import cn.pokebox.droidsdr.core.FreqFormat
import cn.pokebox.droidsdr.core.SdrController
import cn.pokebox.droidsdr.core.SdrUiState
import cn.pokebox.droidsdr.core.VfoRef
import cn.pokebox.droidsdr.core.VfoState
import cn.pokebox.droidsdr.core.WaterfallBuffer
import cn.pokebox.droidsdr.core.vfoColorOf
import cn.pokebox.droidsdr.ui.theme.ChartColors
import cn.pokebox.droidsdr.ui.theme.ColormapStyle
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import cn.pokebox.droidsdr.core.i18n.tr

/**
 * 频谱 + 瀑布。
 *
 * 布局：顶上是频率刻度，中间 FFT 曲线，下面瀑布，VFO 标记贯穿两者。
 *
 * 三条硬约束：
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
    waterfall: WaterfallBuffer,
    colormap: ColormapStyle,
    controller: SdrController,
    modifier: Modifier = Modifier,
    connected: Boolean = true,
    bands: List<BandEntry> = emptyList(),
    /** false = 只画刻度 + FFT 曲线，不占瀑布的位置（FFT 页的开关控制）。 */
    showWaterfall: Boolean = true
) {
    val chart = SdrTheme.chart
    val colors = SdrTheme.colors
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val textMeasurer = rememberTextMeasurer()
    val st by rememberUpdatedState(state)
    val bandList by rememberUpdatedState(bands)

    val rulerH = with(density) { 22.dp.toPx() }
    // 频段带：刻度条下面那一条"这段是 FM 广播"的色块
    val bandH = with(density) { 15.dp.toPx() }
    val headerH = rulerH + bandH
    val vfoHitPx = with(density) { 22.dp.toPx() }
    // 通带边缘的热区。鼠标 2px 就够，触摸至少要 14dp 才按得准；
    // 但窄带模式（CW 200Hz）通带本身不到这个宽度，所以下面还会按通带宽度做一次门控。
    val vfoEdgePx = with(density) { 14.dp.toPx() }
    /** 书签竖线的命中半宽。比 VFO 的热区略小，避免抢占"点空白处调谐"。 */
    val bookmarkHitPx = with(density) { 10.dp.toPx() }

    // FFT 曲线占频谱区的比例：可以在 FFT 与瀑布之间的那条分割线上直接拖。
    // 初值 0.34 是原来写死的值，改了之后按用户拖的来。
    var fftRatio by rememberSaveable { mutableFloatStateOf(0.34f) }
    /** 分割线的命中半高：14dp 的触摸热区在 1080p 上约 37px，手指按得准。 */
    val splitterHitPx = with(density) { 16.dp.toPx() }

    BoxWithConstraints(modifier = modifier) {
        val totalH = constraints.maxHeight.toFloat()
        // 关掉瀑布时 FFT 吃掉整块剩余高度：留 34% 的比例只会在下面留一片空白
        val fftH = if (showWaterfall) max(1f, (totalH - headerH) * fftRatio)
        else max(1f, totalH - headerH)
        val fftTop = headerH
        val wfTop = headerH + fftH
        val wfH = max(1f, totalH - wfTop)
        // 手势闭包读这份实时值：改 ratio 不会重启 pointerInput(Unit)，
        // 直接捕获 fftH 会一直用拖之前的位置去判定命中
        val splitterYState = rememberUpdatedState(headerH + fftH)
        val fftAreaHState = rememberUpdatedState(max(1f, totalH - headerH))
        // 位图高度**不能超过缓冲容量**：位图比缓冲高时，底部那段显示的是缓冲里早已不存在的行，
        // 时间轴也就标不到那里（标签会在离底还有一截的地方消失）。
        val rows = minOf(wfH.roundToInt().coerceAtLeast(8), waterfall.maxRows)
        // 每行占多少像素。rows 被夹到 maxRows 后，图像要按比例拉伸才能填满瀑布区
        val pxPerRow = wfH / rows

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
        /** 时间刻度当前使用的步长（毫秒），用于换档滞回，见时间刻度绘制处。 */
        val clockStepState = remember(waterfall, bmpW, rows) { longArrayOf(0L) }

        // 位图包装只建一次（Skia 靠 Bitmap 的 generationId 失效纹理，不靠包装对象）。
        //
        // 关键：**不能用 State<ImageBitmap> 来通知重绘**。asImageBitmap() 每次返回的包装
        // equals 都比的是同一个 Bitmap，mutableStateOf 的结构相等策略会把"新值"判成没变，
        // 于是绘制永不失效——瀑布就停在初始底色上（表现就是一片纯色）。
        // 所以用一个自增计数当作失效信号，绘制阶段读它。
        val waterfallImage = remember(waterfallBmp) { waterfallBmp.asImageBitmap() }
        var rowSeq by remember(waterfallBmp) { mutableIntStateOf(0) }
        // 实测瀑布行速率（行/秒）。时间刻度必须用它，不能用配置的帧率：
        // 掉帧时两者会差出一大截，刻度就会报错"多久之前"。
        // 时间标签用绝对时间（HH:mm:ss），跟行一起滚
        val clockFmt = remember { java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US) }

        val lut = remember(colormap) { Colormaps.lut(colormap) }
        val pixels = remember(bmpW) { IntArray(bmpW) }
        val lineBytes = remember(bmpW) { ByteArray(bmpW) }

        // 双击判定用：跨手势保持上一次单击时间
        var lastTapAt by remember { mutableLongStateOf(0L) }

        // 量程一变就重绘**整幅历史瀑布**。
        //
        // 旧行保存的是写入时的 floor/ceil，新行按当前量程画；只更新新行的话，
        // 画面中间会出现一条亮暗分界，用户看不出这是"量程变了"还是"信号变了"。
        // 手动拖 Max/Min 和自动量程走同一条路径，所以两者都是整幅一起亮暗。
        // 每次重绘只处理可见的 rows 行、每行 bmpW 列（≤2048），代价可以接受，
        // 而且自动量程已经按"一屏最多调一次"节流。
        val rangeKey = st.display.effFloorDb to st.display.effCeilDb
        // **key 必须带上 waterfall 实例本身**：换 FFT 点数时控制器会新建一个
        // WaterfallBuffer，而降采样后列数固定是 2048（4096/16384/65536 点都一样），
        // bmpW、binCount、rows 全都没变，只靠这些 key 不会重启绘制循环。
        // 结果是循环还在轮询旧缓冲（totalPushed 早已不动），画面就冻在切换前那一屏。
        LaunchedEffect(waterfall, waterfallBmp, rows, lut, rangeKey) {
            val n = waterfall.rowCount()
            if (n <= 0) return@LaunchedEffect
            val head = headState[0]
            val disp = st.display
            val count = minOf(n, rows)
            for (age in 0 until count) {
                val idx = n - 1 - age
                waterfall.renderLine(idx, group, disp.effFloorDb, disp.effCeilDb, lineBytes)
                mapLineToArgb(lineBytes, lut, pixels)
                val y = (head + age) % rows
                waterfallBmp.setPixels(pixels, 0, bmpW, 0, y, bmpW, 1)
            }
            rowSeq++
        }

        LaunchedEffect(waterfall, waterfallBmp, binCount, rows, lut, showWaterfall) {
            // 瀑布关掉时不必再往位图里写：那是每帧一次 setPixels + 整表失效，
            // 画面上什么都看不到。重新打开时这个 effect 会重启并按当前缓冲重铺。
            if (!showWaterfall) return@LaunchedEffect
            java.util.Arrays.fill(pixels, lut.argb[0])
            for (y in 0 until rows) {
                waterfallBmp.setPixels(pixels, 0, bmpW, 0, y, bmpW, 1)
            }
            headState[0] = 0
            // 缓冲刚被换掉时可能已经攒了几行，先补画出来。只靠下面的增量循环，
            // 要等下一帧推进才看得见，切换瞬间会留一屏纯底色。
            run {
                val n0 = waterfall.rowCount()
                val count0 = minOf(n0, rows)
                if (count0 > 0) {
                    val disp0 = st.display
                    for (age in 0 until count0) {
                        val idx = n0 - 1 - age
                        waterfall.renderLine(idx, group, disp0.effFloorDb, disp0.effCeilDb, lineBytes)
                        mapLineToArgb(lineBytes, lut, pixels)
                        waterfallBmp.setPixels(pixels, 0, bmpW, 0, age, bmpW, 1)
                    }
                    rowSeq++
                }
            }
            var lastPushed = waterfall.totalPushed
            while (true) {
                withFrameNanos {
                    val pushed = waterfall.totalPushed
                    val backlog = (pushed - lastPushed).toInt()
                    if (backlog > 0 && waterfall.rowCount() > 0) {
                        // **一帧要把落下的行补上**，不能只写一行。
                        //
                        // 原来写的是"一帧最多推进一行"，本意是宁慢勿跳；但平板渲染只有
                        // ~13.5 fps，而 FFT 在 18 fps 推行 —— 每帧都有 1~2 行没被画出来，
                        // 位图滚动速度只有缓冲区的 3/4，时间刻度和瀑布就对不上了
                        // （实测 pushed+=18 / writes+=13）。
                        // 现在按落后的行数补齐，一帧最多补 8 行：再多说明整机卡住了，
                        // 那时候宁可丢中间几行，也不能把主线程拖死。
                        val n = waterfall.rowCount()
                        val k = minOf(backlog, 8)
                        val disp = st.display
                        for (i in k - 1 downTo 0) {
                            val idx = n - 1 - i
                            if (idx < 0) continue
                            // 历史行保留了自己的写入量程；这里统一重映射到当前量程。
                            // 正常实时滚动时两者相同，只是一次拷贝；拖动 Min/Max 时旧行
                            // 也会跟着改变亮度，而不是“只有新行变、上面一截不动”。
                            waterfall.renderLine(
                                idx, group, disp.effFloorDb, disp.effCeilDb, lineBytes
                            )
                            mapLineToArgb(lineBytes, lut, pixels)

                            var head = headState[0] - 1
                            if (head < 0) head = rows - 1
                            headState[0] = head
                            waterfallBmp.setPixels(pixels, 0, bmpW, 0, head, bmpW, 1)
                        }
                        lastPushed = pushed
                        rowSeq++
                    }
                }
            }
        }

        Canvas(
            modifier = Modifier
                .fillMaxSize()
                // 画布不裁剪的话，落在视野外的 VFO 通带矩形（xLo 为负）会**画到相邻栏上**，
                // 平板宽屏上表现为"通道标记跑到左边控制面板里"。Canvas 默认不裁剪，
                // 父布局也不一定裁，所以这里显式裁一刀。
                .clipToBounds()
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        // FFT ↔ 瀑布 的分割线要最先判定：它只改画面比例、不碰频率，
                        // 所以放在 ADS-B 封锁判断之前 —— 解码时也能调这两块的高度。
                        if (showWaterfall &&
                            abs(down.position.y - splitterYState.value) <= splitterHitPx
                        ) {
                            var lastY = down.position.y
                            while (true) {
                                val ev = awaitPointerEvent()
                                val p = ev.changes.firstOrNull { it.pressed } ?: break
                                val dy = p.position.y - lastY
                                lastY = p.position.y
                                if (dy != 0f) {
                                    fftRatio = (fftRatio + dy / fftAreaHState.value)
                                        .coerceIn(0.15f, 0.85f)
                                    p.consume()
                                }
                            }
                            return@awaitEachGesture
                        }
                        // ADS-B 模式下整段 2 MHz 都被解码器占用：拖动会解锁音频通道（出声）、
                        // 或者把硬件中心搬离 1090 MHz，报文立刻解不出来。这里直接吞掉整个手势，
                        // 连触觉反馈都不给 —— 让用户明确感到"这块现在不能动"。
                        if (st.adsbMode) {
                            var pressed = down.pressed
                            while (pressed) {
                                val ev = awaitPointerEvent()
                                ev.changes.forEach { it.consume() }
                                pressed = ev.changes.any { it.pressed }
                            }
                            return@awaitEachGesture
                        }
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

                        // 顶部刻度条 + 频段带：这里拖动 = 平移整个频谱窗口（不是调 VFO）。
                        // 与频谱区分开处理，避免"想平移却把 VFO 拖走"。
                        val inHeader = down.position.y < headerH

                        // 命中哪个 VFO：判定的是**整个通带**（外加热区），不是中心线。
                        // 只认中心线时，SSB 这种"线在边沿、通带在另一侧"的模式会经常点不中。
                        var grabbed: VfoState? = null
                        var bestDist = Float.MAX_VALUE
                        if (!inHeader) {
                            for (v in st.vfos) {
                                val lo = xOf(v.passbandLowHz) - vfoHitPx
                                val hi = xOf(v.passbandHighHz) + vfoHitPx
                                if (down.position.x < lo || down.position.x > hi) continue
                                // 多个 VFO 重叠时取参考线最近的那个
                                val d = abs(xOf(v.markerHz) - down.position.x)
                                if (d < bestDist) {
                                    bestDist = d
                                    grabbed = v
                                }
                            }
                        }

                        // 带宽拖拽：按住通带边缘就是改带宽。
                        // 只在通带宽到能分开"边"和"中间"时才启用，否则窄带模式
                        // （CW 200Hz）整条通带都落在热区里，用户就再也拖不动频率了。
                        // REF_LOWER（USB）只能拖上沿、REF_UPPER（LSB）只能拖下沿，
                        // 因为参考点（载波）必须钉住不动。
                        var bwGrab: VfoState? = null
                        if (!inHeader && grabbed == null) {
                            for (v in st.vfos) {
                                // 锁定的通道不参与带宽拖拽
                                if (v.id != st.editingVfoId) continue
                                val loX = xOf(v.passbandLowHz)
                                val hiX = xOf(v.passbandHighHz)
                                if (hiX - loX < 40.dp.toPx()) continue
                                val nearLo = abs(down.position.x - loX) <= vfoEdgePx
                                val nearHi = abs(down.position.x - hiX) <= vfoEdgePx
                                // REF_LOWER（USB）只能拖上沿、REF_UPPER（LSB）只能拖下沿，
                                // 参考点（载波）必须钉住不动。
                                if ((nearLo && v.mode.ref != VfoRef.LOWER) ||
                                    (nearHi && v.mode.ref != VfoRef.UPPER)) {
                                    bwGrab = v
                                    break
                                }
                            }
                            if (bwGrab != null) { grabbed = bwGrab }
                        }

                        // 调谐目标只能是"已解锁"的通道：锁定态下拖频谱什么都不动。
                        // 抓到一个锁定通道时也不调它——第一次点它只是解锁（见下面的 selectVfo）。
                        val editableId = st.editingVfoId
                        var tuningId = -1
                        if (!inHeader) {
                            tuningId = if (grabbed != null) {
                                if (grabbed.id == editableId) grabbed.id else -1
                            } else {
                                editableId            // -1 = 全部锁定 → 不响应
                            }
                        }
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
                            if (inHeader) {
                                // 拖刻度条：整段频谱跟着走（超出硬件带宽时中心频率也跟着搬）
                                controller.panByFraction(dx / width)
                                pressed.first().consume()
                            } else if (bwGrab != null) {
                                // 改带宽：按"指针到参考线的距离"直接定带宽，
                                // 像素距离换算成频率：dist × (viewBW / 绘图宽度)
                                // （中心参考要乘 2，因为一边的位移对应两边各变一半）。
                                val g = bwGrab
                                val hzPerPx = st.view.spanHz.toDouble() / width
                                val dist = abs(pressed.first().position.x - xOf(g.markerHz)) * hzPerPx
                                val newBw = (if (g.mode.ref == VfoRef.CENTER) dist * 2.0 else dist).toInt()
                                controller.setVfoBandwidth(g.id, newBw)
                                pressed.first().consume()
                                val now = System.currentTimeMillis()
                                if (now - lastHaptic > 40L) {
                                    lastHaptic = now
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                            } else if (tuningId > 0) {
                                // 只在频率真的跨过一步时震：控制器会吸附到步进网格，
                                // 100 kHz 档下小幅拖动会连续几十个事件都落在同一格里。
                                if (controller.tuneVfoByFraction(tuningId, dx / width)) {
                                    val now = System.currentTimeMillis()
                                    // 12 ms ≈ 一帧：快速拖动时指针事件本来就按帧来，
                                    // 再叠一个 40 ms 的闸门会吞掉大半反馈，手感变成"跟不上"。
                                    // 留这一点间隔只是防同一帧里多次调用振动接口。
                                    if (now - lastHaptic > 12L) {
                                        lastHaptic = now
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    }
                                }
                                pressed.first().consume()
                            }
                        }

                        // 手势结束：让控制器的拖动累加器复位，下次从当前位置重新起算
                        controller.endTuneGesture()

                        // 没有拖动 = 单击：刻度条上双击复位缩放；频谱上单击把选中 VFO 移过去
                        if (!multi && moved < 8.dp.toPx()) {
                            val now = System.currentTimeMillis()
                            if (now - lastTapAt < 300L) {
                                controller.resetZoom()
                                lastTapAt = 0L
                            } else {
                                lastTapAt = now
                                if (!inHeader) {
                                    // 书签优先于"点空白处调谐"：竖线很细，误触的代价是
                                    // 把用户从调好的频率上拽走，比漏跳一次更烦
                                    val bk = if (st.display.bookmarkMode != 0) {
                                        st.bookmarks.firstOrNull {
                                            abs(xOf(it.frequencyHz) - down.position.x) <= bookmarkHitPx
                                        }
                                    } else null
                                    when {
                                        bk != null -> controller.recallBookmark(bk)
                                        grabbed != null -> controller.selectVfo(grabbed.id)
                                        else -> st.vfos.firstOrNull { it.id == st.editingVfoId }
                                            ?.let { controller.setVfoFreq(it.id, hzAt(down.position.x)) }
                                    }
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                            }
                        }
                    }
                }
        ) {
            val w = size.width

            drawRect(color = chart.canvasBg, size = Size(w, size.height))

            drawRuler(textMeasurer, st, chart, colors.textTertiary, rulerH, fftTop, fftH, w)

            // 频段带：刻度条正下方那一条，把"这一段频率是干什么的"标出来
            drawBandPlan(textMeasurer, st, bandList, rulerH, bandH, w, colors.textPrimary)

            // FFT 曲线。帧状态在**绘制阶段**读取：只让绘制失效，
            // 不触发重组与重新测量布局（20Hz 重组整棵树就是"滑动卡"的来源）。
            val f = controller.frame.value

            // dB 纵轴刻度：与曲线用同一对 floor/ceil，否则数字和曲线对不上。
            // 取值按 25/10/5 的整步进（即 0 / -25 / -50 这种），
            // 不是把量程均分——均分会得到 -1 / -26 / -51 这类怪数字。
            run {
                val floorDb = f.floorDb
                val ceilDb = f.ceilDb
                val range = (ceilDb - floorDb).coerceAtLeast(1f)
                // 档位保证刻度不超过 5 条：屏幕高度有限，密了会糊在一起
                val stepDb = when {
                    range >= 100f -> 25
                    range >= 60f -> 20
                    range >= 25f -> 10
                    else -> 5
                }
                val styleDb = TextStyle(fontSize = 10.sp, color = colors.textSecondary)
                // 截断除法（向零取整）：ceilDb=-1 时从 0 起画，而不是跳到 -25
                var db = (ceilDb / stepDb).toInt() * stepDb
                while (db >= floorDb) {
                    val y = fftTop + (ceilDb - db) / range * fftH
                    drawLine(chart.grid, Offset(0f, y), Offset(w, y), strokeWidth = 0.75.dp.toPx())
                    val layout = textMeasurer.measure("$db", styleDb)
                    val ty = (y - layout.size.height / 2f)
                        .coerceIn(fftTop, fftTop + fftH - layout.size.height)
                    // 压一层底色，曲线从标签后面穿过时还能认出来
                    drawRect(
                        color = chart.canvasBg.copy(alpha = 0.78f),
                        topLeft = Offset(0f, ty),
                        size = Size(layout.size.width + 8f, layout.size.height.toFloat())
                    )
                    drawText(layout, topLeft = Offset(5f, ty))
                    db -= stepDb
                }
            }


            if (connected && f.bins.size > 1) {
                // 曲线、瀑布、VFO 标记必须用**同一套坐标**：都从"显示窗口"映射到屏幕。
                // 之前曲线按整段采样带宽铺满，缩放/平移时就和瀑布、标记错开。
                val bandStart = st.hwCenterHz - st.effectiveSampleRateHz / 2
                val binsPerHz = f.bins.size.toDouble() / st.effectiveSampleRateHz.toDouble().coerceAtLeast(1.0)
                val binFrom = ((st.view.startHz - bandStart) * binsPerHz).toFloat()
                val binTo = ((st.view.endHz - bandStart) * binsPerHz).toFloat()
                if (f.peak.size == f.bins.size) {
                    drawSpectrumPath(f.peak, f.floorDb, f.ceilDb, binFrom, binTo,
                        chart.peakHold, fftTop, fftH, w, 1f)
                }
                // FFT Hold 是独立一条（叠在主曲线上画），关闭时不画
                val hold = f.hold
                if (hold != null && hold.size == f.bins.size) {
                    drawSpectrumPath(hold, f.floorDb, f.ceilDb, binFrom, binTo,
                        chart.fftHold, fftTop, fftH, w, 1f)
                }
                drawSpectrumPath(f.bins, f.floorDb, f.ceilDb, binFrom, binTo,
                    chart.fftLine, fftTop, fftH, w, 1.4f)
            } else {
                drawEmptyLabel(textMeasurer, w, fftTop, fftH, colors.textTertiary)
            }

            // FFT 与瀑布之间的分割线：一条细线 + 中间的小握柄，提示这里能拖。
            // 不画的话用户根本不知道这两块的高度可以调。
            if (showWaterfall) {
                val y = wfTop
                drawLine(chart.grid, Offset(0f, y), Offset(w, y), strokeWidth = 1.dp.toPx())
                val barW = 40.dp.toPx()
                val barH = 3.dp.toPx()
                drawRoundRect(
                    color = colors.borderStrong,
                    topLeft = Offset((w - barW) / 2f, y - barH / 2f),
                    size = Size(barW, barH),
                    cornerRadius = CornerRadius(barH / 2f)
                )
            }

            // 瀑布：按显示窗口裁剪 + 横向缩放到视图宽度
            if (showWaterfall && connected && bmpW > 0) {
                val bandStart = st.hwCenterHz - st.effectiveSampleRateHz / 2
                val sr = st.effectiveSampleRateHz.toDouble().coerceAtLeast(1.0)
                val x0 = (((st.view.startHz - bandStart) / sr) * bmpW).toFloat().coerceIn(0f, bmpW - 1f)
                val x1 = (((st.view.endHz - bandStart) / sr) * bmpW).toFloat().coerceIn(x0 + 1f, bmpW.toFloat())
                val sw = (x1 - x0).roundToInt().coerceIn(1, bmpW - x0.roundToInt())
                val sx = x0.roundToInt()
                val dstW = w.roundToInt()
                val top = wfTop.roundToInt()

                // 环形缓冲分两段：head..rows-1 是最新的（画在上方），0..head-1 接在下面
                val head = headState[0]
                val newestH = rows - head
                val newestDstH = (newestH * pxPerRow).roundToInt()
                if (newestH > 0) {
                    drawImage(
                        image = waterfallImage,
                        srcOffset = IntOffset(sx, head),
                        srcSize = IntSize(sw, newestH),
                        dstOffset = IntOffset(0, top),
                        dstSize = IntSize(dstW, newestDstH),
                        filterQuality = FilterQuality.Low
                    )
                }
                if (head > 0) {
                    drawImage(
                        image = waterfallImage,
                        srcOffset = IntOffset(sx, 0),
                        srcSize = IntSize(sw, head),
                        dstOffset = IntOffset(0, top + newestDstH),
                        dstSize = IntSize(dstW, (head * pxPerRow).roundToInt()),
                        filterQuality = FilterQuality.Low
                    )
                }
            }

            // 时间刻度：绝对时间，钉在行上随瀑布一起滚。
            //
            // 每行在 push 时记了墙钟时间，所以标签是"这一行是什么时候产生的"，
            // 不是用"行号 ÷ 当前速率"倒推——速率抖一下标签就会相对图像漂移。
            if (showWaterfall && st.display.waterfallTimeAxis) {
                val h = size.height
                val wfH = h - wfTop
                val n = waterfall.rowCount()
                if (wfH > 24f && n >= 2) {
                    val oldest = waterfall.timeAt(0)
                    val newest = waterfall.timeAt(n - 1)
                    if (oldest > 0L && newest > oldest) {
                        val spanMs = newest - oldest
                        // 步长带滞回：当前步长算出来的标签数仍在 3~5 条时沿用，
                        // 只有超出这个区间才换档。否则跨度在档位阈值附近抖动时，
                        // 整批标签会在两种密度之间来回跳（看起来就是刻度闪烁）。
                        val steady = clockStepState[0]
                        val stepMs = if (steady > 0L && spanMs / steady in 3L..5L) steady
                                     else clockStepMs(spanMs).also { clockStepState[0] = it }
                        val labelStyle = TextStyle(fontSize = 8.sp, color = chart.timeAxisText)
                        val head = headState[0]
                        // 缓冲区索引 → 位图行号 → 屏幕 y。
                        // 图像里最新一行在最上方，所以年龄越小 y 越小：顶部是"此刻"，整幅图往下滚。
                        fun yOfBufferRow(i: Int): Float {
                            val bmp = (head + (n - 1 - i)) % rows
                            // 年龄必须从位图头指针算：head 每推一行自减，行号越大越旧。
                            val age = ((bmp - head + rows) % rows).toFloat()
                            return wfTop + age * pxPerRow
                        }
                        // 时间 → y：二分找到第一个时间 >= t 的行，再与上一行插值。
                        // 直接按时间定位，不再依赖"相邻两行恰好夹住边界"。
                        fun yOfTime(t: Long): Float {
                            var lo = 0
                            var hi = n - 1
                            while (lo < hi) {
                                val mid = (lo + hi) ushr 1
                                if (waterfall.timeAt(mid) < t) lo = mid + 1 else hi = mid
                            }
                            val ti = waterfall.timeAt(lo)
                            if (ti <= t || lo == 0) return yOfBufferRow(lo)
                            val tp = waterfall.timeAt(lo - 1)
                            val yNew = yOfBufferRow(lo)
                            val yOld = yOfBufferRow(lo - 1)
                            // 环形回绕处两行在屏幕上分处首尾，插值没有意义
                            if (abs(yOld - yNew) > pxPerRow * 2f) return yNew
                            if (ti <= tp) return yNew
                            val frac = (t - tp).toFloat() / (ti - tp).toFloat()
                            return yNew + (yOld - yNew) * frac
                        }
                        // 枚举落在 [oldest, newest] 内的每个整刻度时刻逐个画。
                        // 逐行判断"是否跨过刻度"的做法在一行跨多个刻度、或两行时间相同时会漏标签，
                        // 表现为部分刻度时有时无。
                        var boundary = ((oldest + stepMs - 1) / stepMs) * stepMs
                        while (boundary <= newest) {
                            val y = yOfTime(boundary)
                            if (y >= wfTop + 4f && y <= h - 2f) {
                                val txt = clockFmt.format(java.util.Date(boundary))
                                val lay = textMeasurer.measure(txt, labelStyle)
                                drawLine(
                                    color = chart.timeAxisTick,
                                    start = Offset(0f, y),
                                    end = Offset(6.dp.toPx(), y),
                                    strokeWidth = 1.dp.toPx()
                                )
                                // 垫一层半透明底：瀑布本身很亮，纯文字读不出来
                                drawRect(
                                    color = chart.canvasBg.copy(alpha = 0.55f),
                                    topLeft = Offset(6.dp.toPx(), y - lay.size.height / 2f - 1f),
                                    size = Size(lay.size.width + 4f, lay.size.height + 2f)
                                )
                                drawText(lay, topLeft = Offset(8.dp.toPx(), y - lay.size.height / 2f))
                            }
                            boundary += stepMs
                        }
                    }
                }
            }

            drawLine(
                color = chart.rulerTick,
                start = Offset(0f, wfTop),
                end = Offset(w, wfTop),
                strokeWidth = 1.dp.toPx()
            )

            // VFO 标记：带宽阴影 + 竖线 + 标签
            // ADS-B 模式下不画：那些通道已经全部暂停（进入时 mute），画出来会让人以为
            // "这里还能调"，而实际上下手一碰就断解码。
            if (connected && !st.adsbMode) {
                st.vfos.forEach { v ->
                    // 两条位置分开算：**参考线**在用户调谐的那个频率上（SSB 是载波/边沿），
                    // **通带矩形**按 reference 展开到一侧。合成一个位置会让 SSB 的线画在通带正中。
                    val x = ((v.markerHz - st.view.startHz).toDouble() / st.view.spanHz * w).toFloat()
                    val xLo = ((v.passbandLowHz - st.view.startHz).toDouble() / st.view.spanHz * w).toFloat()
                    val xHi = ((v.passbandHighHz - st.view.startHz).toDouble() / st.view.spanHz * w).toFloat()
                    if (xHi < -40f || xLo > w + 40f) return@forEach
                    val selected = v.id == st.selectedVfoId
                    val bwPx = (xHi - xLo).coerceAtLeast(1f)
                    val color = vfoColorOf(v.slot, v.colorIndex)

                    drawRect(
                        color = color.copy(alpha = if (selected) 0.16f else 0.08f),
                        topLeft = Offset(xLo, fftTop),
                        size = Size(bwPx, totalH - fftTop)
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

                // 书签叠加：竖线 + 顶部/底部标签。
                // 点标签会跳转，所以只画在 FFT 区里，不压瀑布。
                if (st.display.bookmarkMode != 0 && st.bookmarks.isNotEmpty()) {
                    val atTop = st.display.bookmarkMode == 1
                    st.bookmarks.forEach { b ->
                        val bx = ((b.frequencyHz - st.view.startHz).toDouble() /
                            st.view.spanHz * w).toFloat()
                        if (bx < -20f || bx > w + 20f) return@forEach
                        drawLine(
                            color = chart.bookmark.copy(alpha = 0.55f),
                            start = Offset(bx, fftTop),
                            end = Offset(bx, fftTop + fftH),
                            strokeWidth = 1.dp.toPx()
                        )
                        val text = b.name.ifBlank { FreqFormat.compact(b.frequencyHz, 4) }
                        val layout = textMeasurer.measure(
                            text,
                            TextStyle(fontSize = 8.sp, color = chart.bookmark)
                        )
                        // 放不下就不画字：半截文字比没有字更让人困惑
                        if (layout.size.width > w - 4f) return@forEach
                        val lx2 = (bx - layout.size.width / 2f)
                            .coerceIn(2f, w - layout.size.width - 2f)
                        val ly = if (atTop) fftTop + 2.dp.toPx()
                        else fftTop + fftH - layout.size.height - 2.dp.toPx()
                        drawText(layout, topLeft = Offset(lx2, ly))
                    }
                }
            }

            @Suppress("UNUSED_EXPRESSION") rowSeq
        }
    }
}

// ---------------------------------------------------------------- 绘制辅助

private fun dbToY(db: Float, floorDb: Float, ceilDb: Float, top: Float, height: Float): Float {
    val span = (ceilDb - floorDb).coerceAtLeast(1f)
    val v = ((db - floorDb) / span).coerceIn(0f, 1f)
    return top + height * (1f - v)
}

private fun DrawScope.drawSpectrumPath(
    data: FloatArray,
    floorDb: Float,
    ceilDb: Float,
    binFrom: Float,
    binTo: Float,
    color: Color,
    top: Float,
    height: Float,
    width: Float,
    strokeWidth: Float
) {
    val n = data.size
    if (n < 2 || binTo <= binFrom || width < 2f) return

    // 每像素列取**最大值**。
    // 平均会把窄带载波摊薄：一个 bin 的 -40 dB 尖峰混进 30 个噪声 bin 后只剩 -55 dB，
    // 曲线看起来比实际弱、也不够锐利。bin 区间用浮点（放大后一列可能不足一个 bin），
    // 越界部分留空而不是画成横线。
    // 一列一像素：曲线横向分辨率就等于视图宽度，不做额外降采样。
    // （x 必须按 width/cols 换算，直接用列号就只能画到 cols 像素，
    // 宽屏右侧会留白、与瀑布错位。）
    val cols = width.toInt().coerceIn(2, 4096)
    val per = (binTo - binFrom) / cols
    val step = width / cols
    // 折线按小段拆分绘制，每段最多 SEG_PER_PATH 个线段。
    //
    // 整条 2048 点的折线在 GPU 后端会走不进三角化，被 Skia 退回
    // SoftwarePathRenderer：每帧在 CPU 上把整幅 3000×1000 的蒙版栅格化一遍再上传。
    // 实测平板上一帧 100+ ms、稳定 5 fps，采样里 66% 的 CPU 都花在这。
    // 拆成小段后每段都能走正常的 GPU 路径，且折线本身完全不变（段与段首尾相接）。
    val path = Path()
    var started = false
    var segs = 0
    for (c in 0 until cols) {
        val f0 = binFrom + c * per
        val f1 = f0 + per
        val a = kotlin.math.floor(f0).toInt().coerceAtLeast(0)
        val bRaw = kotlin.math.ceil(f1).toInt().coerceAtLeast(a + 1)
        val b = bRaw.coerceAtMost(n)
        if (a >= n || b <= a) {
            // 视口伸到采样带宽之外：断开，不要连成一条假的基线
            started = false
            continue
        }
        var peak = -Float.MAX_VALUE
        for (i in a until b) { if (data[i] > peak) peak = data[i] }
        val x = c * step
        val y = dbToY(peak, floorDb, ceilDb, top, height)
        if (!started) {
            path.moveTo(x, y)
            started = true
            segs = 0
        } else {
            path.lineTo(x, y)
            // 攒够 SEG_PER_PATH 个线段就画掉、另起一段（从当前点续上，接缝不可见）
            if (++segs >= SEG_PER_PATH) {
                drawPath(path, color, style = Stroke(width = strokeWidth))
                path.reset()
                path.moveTo(x, y)
                segs = 0
            }
        }
    }
    drawPath(path, color, style = Stroke(width = strokeWidth))
}

/**
 * 单条折线一次提交的最大线段数。
 *
 * GPU 后端对"点数很多的长折线"会放弃三角化、退回软件光栅化（每帧在 CPU 上
 * 生成整幅蒙版），这是平板上频谱卡顿的来源。128 段一份，单份尺寸小到任何
 * 设备都走 GPU 路径；份数多一点的提交开销远小于一次整幅软件光栅化。
 */
private const val SEG_PER_PATH = 64

private fun DrawScope.drawEmptyLabel(
    textMeasurer: TextMeasurer,
    w: Float,
    top: Float,
    height: Float,
    color: Color
) {
    val layout = textMeasurer.measure(tr("未连接设备"), TextStyle(fontSize = 13.sp, color = color))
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

    // 刻度按"整齐步进"生成，位置由频率决定：拖动频谱时线跟着一起走，
    // 数字始终是 100.0 / 100.5 这类固定值。密度按可用宽度自适应。
    val maxTicks = (w / 170f).toInt().coerceIn(3, 9)
    val view = state.view
    val ticks = FreqFormat.axisTicks(view.startHz, view.spanHz, maxTicks, state.display.freqUnit)
    val style = TextStyle(fontSize = 9.sp, color = labelColor)

    var lastRight = -Float.MAX_VALUE
    for (tick in ticks) {
        val x = tick.frac * w
        // 竖线先画：它是网格，标签重叠时也只跳过文字
        drawLine(chart.grid, Offset(x, plotTop), Offset(x, plotTop + plotH), strokeWidth = 0.75.dp.toPx())

        val layout = textMeasurer.measure(tick.label, style)
        var tx = x - layout.size.width / 2f
        if (tx < 2f) tx = 2f
        if (tx + layout.size.width > w - 2f) tx = w - layout.size.width - 2f
        // 与上一个标签挤在一起就只留线不留字
        if (tx < lastRight + 4f) continue
        drawText(layout, topLeft = Offset(tx, (rulerH - layout.size.height) / 2f))
        lastRight = tx + layout.size.width
    }

    drawLine(chart.rulerTick, Offset(0f, plotTop), Offset(w, plotTop), strokeWidth = 1f)
}

/** 频段带里各段用的底色，按顺序轮取（都压暗过，深色主题下不抢频谱）。 */
private val BAND_TINTS = intArrayOf(
    0xFF2C4F7C.toInt(), 0xFF2F6350.toInt(), 0xFF57406E.toInt(),
    0xFF6B4A2A.toInt(), 0xFF2A5F63.toInt(), 0xFF6B3040.toInt()
)

/**
 * 画频段带：每段与显示窗口求交，映射成矩形，填色 + 居中文字。
 *
 * 文字放不下就整段不画字（留色块），避免糊成一团。
 */
private fun DrawScope.drawBandPlan(
    textMeasurer: TextMeasurer,
    state: SdrUiState,
    bands: List<BandEntry>,
    top: Float,
    height: Float,
    w: Float,
    labelColor: Color
) {
    if (bands.isEmpty() || height <= 0f) return
    val view = state.view
    val start = view.startHz
    val end = start + view.spanHz
    val style = TextStyle(fontSize = 9.sp, color = labelColor)

    // 颜色按频段在表里的位置取，不按渲染顺序：否则拖动时同一段会换颜色
    bands.forEachIndexed { idx, b ->
        if (b.endHz <= start || b.startHz >= end) return@forEachIndexed
        val x0 = ((maxOf(b.startHz, start) - start).toDouble() / view.spanHz * w).toFloat()
        val x1 = ((minOf(b.endHz, end) - start).toDouble() / view.spanHz * w).toFloat()
        val bw = (x1 - x0).coerceAtLeast(1f)
        if (bw < 2f) return@forEachIndexed

        drawRect(
            color = Color(BAND_TINTS[idx % BAND_TINTS.size]).copy(alpha = 0.55f),
            topLeft = Offset(x0, top),
            size = Size(bw, height)
        )
        // 段间用背景色细线分开，看起来像"分区"而不是一整条
        drawLine(Color(0xFF000000).copy(alpha = 0.5f), Offset(x0, top), Offset(x0, top + height), 1f)

        val layout = textMeasurer.measure(
            text = b.displayName,
            style = style,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            constraints = Constraints(maxWidth = (bw - 6f).toInt().coerceAtLeast(1))
        )
        // 文字比色块还宽就不画了，只留颜色
        if (layout.size.width <= bw - 4f) {
            drawText(
                layout,
                topLeft = Offset(
                    x0 + (bw - layout.size.width) / 2f,
                    top + (height - layout.size.height) / 2f
                )
            )
        }
    }
    drawLine(Color(0xFF000000).copy(alpha = 0.6f), Offset(0f, top + height), Offset(w, top + height), 1f)
}

/**
 * 绝对时间刻度的间隔：从「整秒/整分」的梯子里挑，让可见范围里最多 4 个标签。
 *
 * 用 2.5/6.25 这类间隔会出现"18:26:03"这种既不整也不齐的标签，看着更乱；
 * 而标签密度上限 4 条是手机瀑布高度决定的——再多就糊在一起。
 */
private val CLOCK_STEPS_MS = longArrayOf(
    1_000L, 2_000L, 5_000L, 10_000L, 15_000L, 30_000L,
    60_000L, 120_000L, 300_000L, 600_000L
)

private fun clockStepMs(spanMs: Long): Long {
    val target = spanMs / 4
    for (step in CLOCK_STEPS_MS) if (step >= target) return step
    return CLOCK_STEPS_MS.last()
}
