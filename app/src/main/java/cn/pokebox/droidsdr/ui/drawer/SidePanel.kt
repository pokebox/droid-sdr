package cn.pokebox.droidsdr.ui.drawer

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.pokebox.droidsdr.core.BandChart
import cn.pokebox.droidsdr.core.ConnectionError
import cn.pokebox.droidsdr.core.ConnectionState
import cn.pokebox.droidsdr.core.FFT_SIZES
import cn.pokebox.droidsdr.core.FreqFormat
import cn.pokebox.droidsdr.core.SAMPLE_RATES
import cn.pokebox.droidsdr.core.SdrController
import cn.pokebox.droidsdr.core.SdrUiState
import cn.pokebox.droidsdr.core.SdrNative
import cn.pokebox.droidsdr.ui.panel.PanelSection
import cn.pokebox.droidsdr.ui.panel.ValueSlider
import cn.pokebox.droidsdr.ui.theme.ColormapStyle
import cn.pokebox.droidsdr.ui.theme.SdrTheme

/** 纯界面偏好。与后端状态无关，所以不进 ViewModel。 */
data class UiPrefs(
    val darkTheme: Boolean = true,
    val colormap: ColormapStyle = ColormapStyle.Turbo
)

/**
 * 侧栏/抽屉：连接、信号源参数、显示参数、关于。
 *
 * 分区顺序照 SDR++ 的菜单：Source（设备参数）→ Display（频谱外观）→ About。
 * 参数严格来自设备/内核真实具备的能力，不合成、不伪造。
 */
@Composable
fun ControlSidePanel(
    state: SdrUiState,
    controller: SdrController,
    prefs: UiPrefs,
    onPrefsChange: (UiPrefs) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    showClose: Boolean = true,
    onBandsReload: () -> Unit = {}
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type

    Column(
        modifier = modifier
            .background(c.bgBase)
            .verticalScroll(rememberScrollState())
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .padding(start = 16.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("菜单", color = c.textPrimary, style = t.title, modifier = Modifier.weight(1f))
            if (showClose) {
                IconButton(onClick = onClose) {
                    Icon(Icons.Default.Close, contentDescription = "关闭", tint = c.textSecondary, modifier = Modifier.size(20.dp))
                }
            }
        }

        ConnectionBlock(state, controller)

        PanelSection("采样率") {
            RateChooser(
                rates = SAMPLE_RATES,
                current = state.source.sampleRateHz,
                enabled = state.connection == ConnectionState.Connected
            ) { controller.setSampleRate(it) }
            Text(
                "改采样率会重建数据流，频谱跨度随之复位到整段带宽。",
                style = t.caption,
                color = c.textTertiary
            )
        }

        PanelSection("增益") {
            // HackRF 的三个独立增益项。没有"总增益"这种合成参数。
            GainSlider(
                label = "LNA（0–40 dB，步进 8）",
                value = state.source.lnaGainDb.toFloat(),
                range = 0f..40f,
                steps = 4,
                enabled = state.connection == ConnectionState.Connected
            ) { controller.setLnaGain(it.toInt()) }
            GainSlider(
                label = "VGA（0–62 dB，步进 2）",
                value = state.source.vgaGainDb.toFloat(),
                range = 0f..62f,
                steps = 30,
                enabled = state.connection == ConnectionState.Connected
            ) { controller.setVgaGain(it.toInt()) }

            ToggleLine(
                title = "RF 放大器（AMP，+14 dB）",
                subtitle = "会明显抬高噪声底，弱信号时才开",
                checked = state.source.ampEnabled,
                enabled = state.connection == ConnectionState.Connected
            ) { controller.setAmpEnabled(it) }

            ToggleLine(
                title = "天线供电（Bias Tee）",
                subtitle = "给有源天线/前置放大器供电",
                checked = state.source.biasTee,
                enabled = state.connection == ConnectionState.Connected
            ) { controller.setBiasTee(it) }
        }

        PanelSection("显示") {
            Text("FFT 点数", style = t.caption, color = c.textTertiary)
            ChipRow(
                options = FFT_SIZES,
                current = state.display.fftSize,
                labelOf = { it.toString() }
            ) { controller.setFftSize(it) }

            Spacer(Modifier.height(8.dp))
            Text("FFT 刷新率（决定瀑布时间跨度）", style = t.caption, color = c.textTertiary)
            ChipRow(
                options = listOf(10, 20, 30, 60),
                current = state.display.fftRateHz,
                labelOf = { "$it fps" }
            ) { controller.setFftRate(it) }

            Spacer(Modifier.height(8.dp))
            ToggleLine(
                title = "自动量程",
                subtitle = "按噪声底自适应，换增益后瀑布不会变成一片纯色",
                checked = state.display.autoRange
            ) { controller.setAutoRange(it) }

            if (!state.display.autoRange) {
                ValueSlider(
                    value = state.display.rangeDb,
                    range = 20f..120f,
                    label = "${state.display.rangeDb.toInt()} dB",
                    onChange = { controller.setRangeDb(it) }
                )
            }

            Spacer(Modifier.height(8.dp))
            Text("瀑布色图", style = t.caption, color = c.textTertiary)
            ChipRow(
                options = ColormapStyle.entries.toList(),
                current = prefs.colormap,
                labelOf = { it.label }
            ) { onPrefsChange(prefs.copy(colormap = it)) }
        }

        BandPlanSection(onBandsReload)

        PanelSection("关于") {
            Text("droidSDR 原生界面", color = c.textSecondary, style = t.body)
            Text(
                "解调与信号处理来自 SDR++ 上游 dsp（FM/AM/SSB/CW/BroadcastFM、FIR、多相重采样、AGC、去加重），" +
                    "界面用 Android 原生控件重写。",
                style = t.caption,
                color = c.textTertiary
            )
            if (!SdrNative.available) {
                Text(
                    "native 库加载失败：${SdrNative.loadError ?: "unknown"}",
                    style = t.caption,
                    color = c.danger
                )
            }
        }
        Spacer(Modifier.height(32.dp))
    }
}

@Composable
private fun BandPlanSection(onBandsReload: () -> Unit) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val ctx = LocalContext.current
    var label by remember { mutableStateOf(BandChart.sourceLabel(ctx)) }
    var custom by remember { mutableStateOf(BandChart.hasCustom(ctx)) }

    // 选 CSV 文件导入。格式：起始,结束,名称[,模式]，单位默认 MHz
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val r = BandChart.importCsv(ctx, uri)
        label = BandChart.sourceLabel(ctx)
        custom = BandChart.hasCustom(ctx)
        onBandsReload()
        val msg = when {
            r.error != null -> "导入失败：${r.error}"
            r.skipped > 0 -> "已导入 ${r.ok} 段，跳过 ${r.skipped} 行"
            else -> "已导入 ${r.ok} 段"
        }
        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
    }

    PanelSection("频率刻度") {
        Text("当前频段表：$label", style = t.body, color = c.textPrimary)
        Spacer(Modifier.height(4.dp))
        Text(
            "刻度条下方那条色带就是频段标注，拖动刻度条可以平移整段频谱。",
            style = t.caption,
            color = c.textTertiary
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = {
                runCatching { picker.launch(arrayOf("text/*", "text/csv", "application/csv", "*/*")) }
                    .onFailure { Toast.makeText(ctx, "打不开文件选择器", Toast.LENGTH_SHORT).show() }
            }) { Text("导入 CSV") }
            if (custom) {
                TextButton(onClick = {
                    BandChart.resetToBuiltin(ctx)
                    label = BandChart.sourceLabel(ctx)
                    custom = false
                    onBandsReload()
                    Toast.makeText(ctx, "已恢复内置频段表", Toast.LENGTH_SHORT).show()
                }) { Text("恢复内置") }
            }
        }
        Text(
            "格式：起始,结束,名称[,模式]，例如\n87.5,108,FM 广播,wfm\n" +
                "单位默认 MHz，也可写 108000000（Hz）或 108M / 530k；# 开头是注释。",
            style = t.caption,
            color = c.textTertiary
        )
    }
}

@Composable
private fun ConnectionBlock(state: SdrUiState, controller: SdrController) {
    val c = SdrTheme.colors
    val t = SdrTheme.type

    PanelSection("设备") {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .background(
                        when (state.connection) {
                            ConnectionState.Connected -> c.success
                            ConnectionState.Connecting, ConnectionState.Scanning -> c.warning
                            ConnectionState.Error -> c.danger
                            ConnectionState.Disconnected -> c.textTertiary
                        },
                        RoundedCornerShape(4.dp)
                    )
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = when (state.connection) {
                    ConnectionState.Connected -> "已连接 · HackRF"
                    ConnectionState.Connecting -> "正在打开设备…"
                    ConnectionState.Scanning -> "正在查找设备…"
                    ConnectionState.Error -> errorText(state.connectionError)
                    ConnectionState.Disconnected -> "未连接"
                },
                color = when (state.connection) {
                    ConnectionState.Error -> c.danger
                    else -> c.textSecondary
                },
                style = t.body
            )
        }
        Spacer(Modifier.height(10.dp))
        if (state.connection == ConnectionState.Connected) {
            OutlineAction("断开设备", c.danger) { controller.disconnect() }
        } else {
            OutlineAction("连接 HackRF", c.accentPrimary) { controller.connect() }
        }
        if (state.connection == ConnectionState.Error) {
            Spacer(Modifier.height(6.dp))
            Text(
                "检查 OTG 供电与 USB 权限。设备被占用时先关掉其它 SDR 应用。",
                style = t.caption,
                color = c.textTertiary
            )
        }
    }
}

private fun errorText(err: ConnectionError?): String = when (err) {
    ConnectionError.UsbPermissionDenied -> "USB 权限被拒绝"
    ConnectionError.NoDevice -> "没有找到 SDR 设备"
    ConnectionError.DeviceBusy -> "设备被占用"
    ConnectionError.AudioFailure -> "音频输出失败"
    ConnectionError.Unknown -> "打开失败"
    null -> "未连接"
}

@Composable
private fun OutlineAction(text: String, color: androidx.compose.ui.graphics.Color, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp)
            .border(1.dp, color.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text(text, color = color, style = SdrTheme.type.body)
    }
}

@Composable
private fun RateChooser(rates: List<Int>, current: Int, enabled: Boolean, onSelect: (Int) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        rates.take(4).forEach { r ->
            Chip(
                label = FreqFormat.sampleRate(r).replace(" MS/s", "M"),
                active = r == current,
                enabled = enabled
            ) { onSelect(r) }
        }
    }
    Spacer(Modifier.height(6.dp))
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        rates.drop(4).forEach { r ->
            Chip(
                label = FreqFormat.sampleRate(r).replace(" MS/s", "M"),
                active = r == current,
                enabled = enabled
            ) { onSelect(r) }
        }
    }
}

@Composable
private fun <T> ChipRow(
    options: List<T>,
    current: T,
    labelOf: (T) -> String,
    onSelect: (T) -> Unit
) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        options.forEach { o ->
            Chip(label = labelOf(o), active = o == current) { onSelect(o) }
        }
    }
}

@Composable
private fun Chip(label: String, active: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val c = SdrTheme.colors
    Box(
        modifier = Modifier
            .height(32.dp)
            .background(
                if (active) c.accentSubtle else c.bgSurfaceRaised,
                RoundedCornerShape(6.dp)
            )
            .border(
                1.dp,
                if (active) c.accentPrimary else c.borderSubtle,
                RoundedCornerShape(6.dp)
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            label,
            color = when {
                !enabled -> c.textDisabled
                active -> c.accentPrimary
                else -> c.textSecondary
            },
            fontSize = 11.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}

@Composable
private fun GainSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    enabled: Boolean,
    onChange: (Float) -> Unit
) {
    Text(label, style = SdrTheme.type.caption, color = SdrTheme.colors.textTertiary)
    androidx.compose.material3.Slider(
        value = value,
        onValueChange = { onChange(it) },
        valueRange = range,
        steps = steps,
        enabled = enabled,
        colors = androidx.compose.material3.SliderDefaults.colors(
            thumbColor = SdrTheme.colors.accentPrimary,
            activeTrackColor = SdrTheme.colors.accentPrimary,
            inactiveTrackColor = SdrTheme.colors.borderDefault
        )
    )
    Text(
        "${value.toInt()} dB",
        style = SdrTheme.type.caption,
        color = SdrTheme.colors.textSecondary
    )
}

@Composable
private fun ToggleLine(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit
) {
    val c = SdrTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = if (enabled) c.textPrimary else c.textDisabled, style = SdrTheme.type.body)
            Text(subtitle, style = SdrTheme.type.caption, color = c.textTertiary)
        }
        Switch(
            checked = checked,
            onCheckedChange = onChange,
            enabled = enabled,
            colors = SwitchDefaults.colors(checkedTrackColor = c.accentPrimary)
        )
    }
}

@Suppress("unused")
@Composable
private fun DrawerFooter() {
    TextButton(onClick = {}) { Text("") }
}
