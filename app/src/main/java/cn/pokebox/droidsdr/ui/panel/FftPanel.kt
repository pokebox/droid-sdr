package cn.pokebox.droidsdr.ui.panel

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import cn.pokebox.droidsdr.core.FFT_SIZES
import cn.pokebox.droidsdr.core.FreqFormat
import cn.pokebox.droidsdr.core.FftWindow
import cn.pokebox.droidsdr.core.SdrController
import cn.pokebox.droidsdr.core.SdrUiState
import cn.pokebox.droidsdr.ui.drawer.ChipRow
import cn.pokebox.droidsdr.ui.drawer.ChipScrollRow
import cn.pokebox.droidsdr.ui.drawer.ToggleLine
import cn.pokebox.droidsdr.ui.drawer.UiPrefs
import cn.pokebox.droidsdr.ui.theme.ColormapStyle
import cn.pokebox.droidsdr.ui.theme.SdrTheme

/**
 * FFT 与频谱显示。
 *
 * 从参数抽屉里提出来单独成一栏：这些选项调的是"看的方式"，不是设备参数，
 * 调的时候要同时盯着频谱看结果，藏在两层抽屉后面很不方便。
 *
 * 分组沿用 SDR++ 的语义：FFT 段决定**怎么算**（点数/刷新率/窗），
 * 显示段决定**怎么画**（量程、色图、刻度、书签）。
 */
@Composable
fun FftPanel(
    state: SdrUiState,
    controller: SdrController,
    prefs: UiPrefs,
    onPrefsChange: (UiPrefs) -> Unit,
    modifier: Modifier = Modifier
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Text(
            "FFT 影响分辨率与刷新率，显示影响量程与配色；均不改变信号。",
            style = t.hint,
            color = c.textHint
        )
        Spacer(Modifier.height(6.dp))
        PanelSection("显示") {
            // 结构性开关放最前面：它会改变整块频谱区的高度，不是单纯的观感选项
            ToggleLine(
                title = "显示瀑布图",
                subtitle = "关闭后仅保留刻度与曲线，释放显示高度",
                checked = prefs.showWaterfall
            ) { onPrefsChange(prefs.copy(showWaterfall = it)) }
            Spacer(Modifier.height(8.dp))

            // 这三行是**控件标题**（下面各跟一行 chip），不是说明：13sp Medium + textPrimary。
            // 原来是 11sp + textTertiary，和说明同级、且 4.24:1 不达 AA，
            // 正是"标题与说明分不出来"那类问题的第 4 次复现。
            Text("FFT 点数", style = t.controlLabel, color = c.textPrimary)
            // 7 档（1024…65536）在 411dp 上排不下，用横向滚动：等宽会把 65536 压成 "655…"
            ChipScrollRow(
                options = FFT_SIZES,
                current = state.display.fftSize,
                labelOf = { it.toString() }
            ) { controller.setFftSize(it) }
            Text(
                "点数越高分辨率越细，单帧耗时增加；默认 65536。",
                style = t.hint,
                color = c.textHint
            )

            Spacer(Modifier.height(8.dp))
            // 标题与说明拆开：原来写成"FFT 刷新率（决定瀑布时间跨度）"，
            // 说明被塞进标题的括号里，又变回"标题和说明长在一起"。
            Text("FFT 刷新率", style = t.controlLabel, color = c.textPrimary)
            ChipRow(
                options = listOf(10, 20, 30, 60),
                current = state.display.fftRateHz,
                labelOf = { "$it fps" },
                hint = "决定瀑布的时间跨度"
            ) { controller.setFftRate(it) }

            Spacer(Modifier.height(8.dp))
            Text("FFT 窗", style = t.controlLabel, color = c.textPrimary)
            ChipRow(
                options = FftWindow.entries.toList(),
                current = FftWindow.fromId(state.display.fftWindow),
                labelOf = { it.label },
                hint = "矩形窗最锐、旁瓣高；Nuttall 旁瓣最低（默认）"
            ) { controller.setFftWindow(it.id) }

            Spacer(Modifier.height(8.dp))
            ToggleLine(
                title = "FFT Hold",
                subtitle = "逐 bin 保持历史最大值并缓慢回落；用于间歇信号",
                checked = state.display.fftHold
            ) { controller.setFftHold(it) }
            if (state.display.fftHold) {
                ValueSlider(
                    title = "回落速度",
                    value = state.display.fftHoldSpeed.toFloat(),
                    range = 1f..1000f,
                    step = 1f,
                    label = "${state.display.fftHoldSpeed}",
                    hint = "数值越大回落越快",
                    onChange = { controller.setFftHoldSpeed(it.toInt()) }
                )
            }

            Spacer(Modifier.height(8.dp))
            ToggleLine(
                title = "FFT 平滑",
                subtitle = "抑制噪声抖动；弱信号略有滞后",
                checked = state.display.fftSmoothing
            ) { controller.setFftSmoothing(it) }
            if (state.display.fftSmoothing) {
                ValueSlider(
                    title = "平滑速度",
                    value = state.display.fftSmoothingSpeed.toFloat(),
                    range = 1f..1000f,
                    step = 1f,
                    label = "${state.display.fftSmoothingSpeed}",
                    hint = "数值越大响应越快，越小越平滑",
                    onChange = { controller.setFftSmoothingSpeed(it.toInt()) }
                )
            }

            Spacer(Modifier.height(8.dp))
            // SDR++ 右侧那根 Zoom 竖滑块的等价物。手势缩放仍然保留，
            // 但滑块能给“精确回到某个跨度”和单手操作，不必双指。
            val sr = state.effectiveSampleRateHz.toDouble()
            val zoom = if (sr <= 1_000.0) 1f else
                kotlin.math.sqrt(
                    ((state.view.spanHz - 1_000.0) / (sr - 1_000.0)).coerceIn(0.0, 1.0)
                ).toFloat()
            ValueSlider(
                title = "缩放 Zoom",
                value = zoom,
                range = 0f..1f,
                label = FreqFormat.bandwidth(state.view.spanHz.toInt()),
                step = 0.001f,
                hint = "0 = 最窄（1 kHz），1 = 整个硬件带宽；以选中通道为中心",
                onChange = { controller.setZoomLevel(it) }
            )

            Spacer(Modifier.height(8.dp))
            ToggleLine(
                title = "自动量程",
                subtitle = "按噪声底自适应；增益变化后瀑布仍保持可见",
                checked = state.display.autoRange
            ) { controller.setAutoRange(it) }

            if (!state.display.autoRange) {
                // SDR++ 右侧是两个独立滑块（Max / Min），不是"一个跨度"。
                // 跨度模式下用户没法把噪声底单独抬起来看弱信号。
                ValueSlider(
                    title = "上限 Max",
                    value = state.display.maxDb,
                    range = -160f..0f,
                    step = 1f,
                    label = "${state.display.maxDb.toInt()} dB",
                    hint = "至少比下限高 10 dB",
                    onChange = { controller.setDisplayMax(it) }
                )
                Spacer(Modifier.height(12.dp))
                ValueSlider(
                    title = "下限 Min",
                    value = state.display.minDb,
                    range = -160f..0f,
                    step = 1f,
                    label = "${state.display.minDb.toInt()} dB",
                    hint = "至少比上限低 10 dB",
                    onChange = { controller.setDisplayMin(it) }
                )
            }

            Spacer(Modifier.height(8.dp))
            Text("瀑布色图", style = t.controlLabel, color = c.textPrimary)
            ChipRow(
                options = ColormapStyle.entries.toList(),
                current = prefs.colormap,
                labelOf = { it.label }
            ) { onPrefsChange(prefs.copy(colormap = it)) }

            Spacer(Modifier.height(8.dp))
            // 对应 SDR++ Frequency Manager 的 "Bookmark display mode"
            Text("频谱上的书签", style = t.controlLabel, color = c.textPrimary)
            ChipRow(
                options = listOf(0, 1, 2),
                current = state.display.bookmarkMode,
                labelOf = { when (it) { 0 -> "关"; 1 -> "顶部"; else -> "底部" } },
                hint = "点击书签竖线跳转（还原频率/模式/带宽）"
            ) { controller.setBookmarkMode(it) }

            Spacer(Modifier.height(8.dp))
            Text("频率刻度单位", style = t.controlLabel, color = c.textPrimary)
            ChipRow(
                options = listOf(0, 1, 2, 3),
                current = state.display.freqUnit,
                labelOf = { when (it) { 0 -> "自动"; 1 -> "Hz"; 2 -> "kHz"; else -> "MHz" } },
                hint = "自动：跨度大用 MHz，小用 kHz"
            ) { controller.setFreqUnit(it) }

            Spacer(Modifier.height(6.dp))
            ToggleLine(
                title = "瀑布时间刻度",
                subtitle = "左侧标注绝对时间（时:分:秒），随瀑布滚动",
                checked = state.display.waterfallTimeAxis
            ) { controller.setWaterfallTimeAxis(it) }
        }
    }
}
