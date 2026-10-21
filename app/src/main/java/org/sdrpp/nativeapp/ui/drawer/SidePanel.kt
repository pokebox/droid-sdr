package org.sdrpp.nativeapp.ui.drawer

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.sdrpp.nativeapp.R
import org.sdrpp.nativeapp.core.ConnectionState
import org.sdrpp.nativeapp.core.SourceKind
import org.sdrpp.nativeapp.core.SdrController
import org.sdrpp.nativeapp.core.SdrUiState
import org.sdrpp.nativeapp.core.UiNode
import org.sdrpp.nativeapp.ui.panel.ToggleRow
import org.sdrpp.nativeapp.ui.plugin.DynamicForm
import org.sdrpp.nativeapp.ui.theme.ColormapStyle
import org.sdrpp.nativeapp.ui.theme.SdrTheme
import androidx.compose.foundation.border
import androidx.compose.ui.res.stringResource

/** 界面偏好。与设备参数分开：这些是本机设置，不进设备的配置文件。 */
data class UiPrefs(
    val colormap: ColormapStyle = ColormapStyle.Turbo,
    val darkTheme: Boolean? = null,
    val keepScreenOn: Boolean = true
)

/**
 * 侧边面板：连接参数 + 显示设置 + 插件参数。
 *
 * 作用域被刻意限制在**控制区之内**：面板从控制区右缘滑出，上半屏频谱始终可见。
 * 这解决了"调增益时看不到瀑布"的问题——而调参闭环恰恰要求能同时看到两者。
 * 滑出方向取右侧：拇指更近，且避开了 Android 的左缘返回手势。
 */
@Composable
fun ControlSidePanel(
    state: SdrUiState,
    controller: SdrController,
    prefs: UiPrefs,
    onPrefsChange: (UiPrefs) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    /** 平板常驻侧栏时为 false：没有"收起"这个动作，按钮留着只会误导。 */
    showClose: Boolean = true
) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type

    Column(
        modifier = modifier
            .fillMaxHeight()
            .background(c.bgSurface)
            .padding(start = 1.dp)  // 左缘细描边，与频谱区分隔
            .border(1.dp, c.borderSubtle, RoundedCornerShape(topStart = d.radiusLg, bottomStart = d.radiusLg))
    ) {
        // 头部
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(d.appBarHeight)
                .padding(start = d.spaceLg, end = d.spaceSm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = stringResource(R.string.drawer_connection),
                style = t.title,
                color = c.textPrimary,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onClose) {
                if (showClose) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = stringResource(R.string.drawer_close),
                        tint = c.textSecondary,
                        modifier = Modifier.size(d.iconLg)
                    )
                }
            }
        }
        Divider(color = c.borderSubtle)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
        ) {
            // ---------------- 连接
            SectionHeader(stringResource(R.string.source_title))

            ConnectionStatus(state)

            LabeledCombo(
                label = stringResource(R.string.source_select),
                items = SourceKind.entries.map { it.displayName },
                selectedIndex = SourceKind.entries.indexOf(state.source.kind),
                onSelect = { controller.selectSourceKind(SourceKind.entries[it]) }
            )
            LabeledCombo(
                label = stringResource(R.string.source_sample_rate),
                items = state.sampleRates.map { org.sdrpp.nativeapp.core.FreqFormat.sampleRate(it) },
                selectedIndex = state.sampleRates.indexOf(state.source.sampleRateHz)
                    .coerceAtLeast(0),
                onSelect = { controller.setSampleRate(state.sampleRates[it]) }
            )
            // 增益严格按 HackRF 模块暴露的控件来：LNA / VGA / AMP 三个独立项。
            // 不提供"总增益"——原版没有这个抽象，加了就会和这里的控件互相覆盖。
            org.sdrpp.nativeapp.ui.panel.ParameterSlider(
                label = stringResource(R.string.source_lna_gain),
                value = state.source.lnaGainDb.toFloat(),
                min = 0f,
                max = 40f,
                step = 8f,
                valueText = "${state.source.lnaGainDb} dB",
                onValueChange = { controller.setLnaGain(it.toInt()) }
            )
            org.sdrpp.nativeapp.ui.panel.ParameterSlider(
                label = stringResource(R.string.source_vga_gain),
                value = state.source.vgaGainDb.toFloat(),
                min = 0f,
                max = 62f,
                step = 2f,
                valueText = "${state.source.vgaGainDb} dB",
                onValueChange = { controller.setVgaGain(it.toInt()) }
            )
            ToggleRow(
                label = stringResource(R.string.source_amp),
                checked = state.source.ampEnabled,
                onCheckedChange = { controller.setAmpEnabled(it) }
            )
            ToggleRow(
                label = stringResource(R.string.source_bias_tee),
                checked = state.source.biasTee,
                onCheckedChange = { controller.setBiasTee(it) }
            )

            Spacer(Modifier.height(d.spaceSm))
            ConnectButton(state, controller)
            Spacer(Modifier.height(d.spaceLg))

            // 插件参数暂不显示：直连模式下没有插件，之前的示例参数树是假的，
            // 而且它里面的 "Baseband filter" 与解调区的带宽重复，会误导操作。
            // 等 P3 把模块 UI 收敛到 SmGui 后，这里换成模块自己上报的控件树。

            Divider(color = c.borderSubtle)

            // ---------------- 显示
            SectionHeader(stringResource(R.string.drawer_settings))

            // 对应原版 Display→FFT rate。它不只影响性能，更决定瀑布的时间跨度：
            // 20 fps × 512 行 ≈ 25 秒历史，60 fps 只有 8.5 秒，快得像闪屏。
            LabeledCombo(
                label = stringResource(R.string.settings_fft_rate),
                items = listOf("10 fps", "20 fps", "30 fps", "60 fps"),
                selectedIndex = when (state.fftRateHz) {
                    10 -> 0
                    20 -> 1
                    30 -> 2
                    else -> 3
                },
                onSelect = { controller.setFftRate(listOf(10, 20, 30, 60)[it]) }
            )
            ColormapPicker(prefs, onPrefsChange)
            ThemePicker(prefs, onPrefsChange)
            ToggleRow(
                label = stringResource(R.string.settings_keep_screen_on),
                checked = prefs.keepScreenOn,
                onCheckedChange = { onPrefsChange(prefs.copy(keepScreenOn = it)) }
            )

            Divider(color = c.borderSubtle)
            SectionHeader(stringResource(R.string.drawer_about))
            AboutBlock()

            Spacer(Modifier.height(d.spaceXxl))
        }
    }
}

@Composable
private fun SectionHeader(text: String) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Text(
        text = text,
        style = t.sectionHeader,
        color = c.textTertiary,
        modifier = Modifier.padding(start = d.spaceLg, top = d.spaceLg, bottom = d.spaceSm)
    )
}

@Composable
private fun ConnectionStatus(state: SdrUiState) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type

    val (label, dotColor) = when (state.connection) {
        ConnectionState.Connected ->
            stringResource(R.string.source_connected) to c.success
        ConnectionState.Connecting ->
            stringResource(R.string.source_connecting) to c.warning
        ConnectionState.Scanning ->
            stringResource(R.string.source_scanning) to c.warning
        ConnectionState.Error ->
            (state.connectionError?.let { errText(it) } ?: stringResource(R.string.source_disconnected)) to c.danger
        ConnectionState.Disconnected ->
            stringResource(R.string.source_disconnected) to c.textTertiary
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = d.spaceLg, vertical = d.spaceXs),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .background(dotColor, RoundedCornerShape(d.radiusFull))
        )
        Spacer(Modifier.width(d.spaceSm))
        Text(
            text = label,
            style = t.body,
            color = if (state.connection == ConnectionState.Error) c.danger else c.textSecondary,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun errText(err: org.sdrpp.nativeapp.core.ConnectionError): String = when (err) {
    org.sdrpp.nativeapp.core.ConnectionError.UsbPermissionDenied -> stringResource(R.string.error_usb_permission)
    org.sdrpp.nativeapp.core.ConnectionError.NoDevice -> stringResource(R.string.error_no_device)
    org.sdrpp.nativeapp.core.ConnectionError.DeviceBusy -> stringResource(R.string.error_device_busy)
    org.sdrpp.nativeapp.core.ConnectionError.AudioFailure -> stringResource(R.string.error_audio)
    org.sdrpp.nativeapp.core.ConnectionError.Unknown -> stringResource(R.string.error_no_device)
}

@Composable
private fun ConnectButton(state: SdrUiState, controller: SdrController) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val connected = state.connection == ConnectionState.Connected
    val busy = state.connection == ConnectionState.Connecting || state.connection == ConnectionState.Scanning

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = d.spaceLg)
            .height(d.touchMin)
            .background(
                if (connected) c.dangerBg else c.accentPrimary,
                RoundedCornerShape(d.radiusSm)
            )
            .clickable(enabled = !busy) {
                if (connected) controller.disconnect() else controller.connect()
            },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = when {
                busy -> stringResource(R.string.source_connecting)
                connected -> stringResource(R.string.source_disconnect)
                else -> stringResource(R.string.source_connect)
            },
            style = t.bodyMedium,
            color = if (connected) c.danger else c.textOnAccent
        )
    }
}

@Composable
private fun LabeledCombo(
    label: String,
    items: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit
) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type
    var expanded by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }

    // 用纯文本下拉代替 OutlinedTextField：侧栏里带边框的输入框视觉噪音太大
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = d.spaceLg, vertical = d.spaceXs)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = d.touchMin)
                .clickable { expanded = true },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = label,
                style = t.body,
                color = c.textSecondary,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = items.getOrElse(selectedIndex) { "—" },
                style = t.bodyMedium,
                color = c.accentPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        androidx.compose.material3.DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            items.forEachIndexed { i, item ->
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text(item, style = t.body) },
                    leadingIcon = if (i == selectedIndex) {
                        { Icon(Icons.Default.Check, null, tint = c.accentPrimary, modifier = Modifier.size(d.iconSm)) }
                    } else null,
                    onClick = {
                        expanded = false
                        onSelect(i)
                    }
                )
            }
        }
    }
}

@Composable
private fun ColormapPicker(prefs: UiPrefs, onChange: (UiPrefs) -> Unit) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type

    Text(
        text = stringResource(R.string.settings_colormap),
        style = t.label,
        color = c.textSecondary,
        modifier = Modifier.padding(start = d.spaceLg, top = d.spaceSm)
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = d.spaceLg, vertical = d.spaceXs),
        horizontalArrangement = Arrangement.spacedBy(d.spaceSm)
    ) {
        ColormapStyle.entries.forEach { style ->
            val selected = prefs.colormap == style
            val lut = org.sdrpp.nativeapp.ui.chart.Colormaps.lut(style)
            // 每种配色用自身色带做小色卡，比文字更直观
            Row(
                modifier = Modifier
                    .height(28.dp)
                    .background(lut.colorAt(140), RoundedCornerShape(d.radiusXs))
                    .then(
                        if (selected) Modifier.border(2.dp, c.accentPrimary, RoundedCornerShape(d.radiusXs))
                        else Modifier
                    )
                    .clickable { onChange(prefs.copy(colormap = style)) }
                    .padding(horizontal = d.spaceSm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier
                        .size(d.iconSm)
                        .background(lut.colorAt(48), RoundedCornerShape(2.dp))
                )
                Spacer(Modifier.width(d.spaceXs))
                Box(
                    Modifier
                        .size(d.iconSm)
                        .background(lut.colorAt(220), RoundedCornerShape(2.dp))
                )
            }
        }
    }
}

@Composable
private fun ThemePicker(prefs: UiPrefs, onChange: (UiPrefs) -> Unit) {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = d.spaceLg, vertical = d.spaceXs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(d.spaceSm)
    ) {
        Text(
            text = stringResource(R.string.settings_theme),
            style = t.body,
            color = c.textSecondary,
            modifier = Modifier.weight(1f)
        )
        listOf(
            null to stringResource(R.string.settings_language_system),
            false to stringResource(R.string.settings_theme_light),
            true to stringResource(R.string.settings_theme_dark)
        ).forEach { (value, label) ->
            val selected = prefs.darkTheme == value
            Box(
                modifier = Modifier
                    .height(28.dp)
                    .background(
                        if (selected) c.accentPrimary.copy(alpha = 0.14f) else c.bgSurfaceRaised,
                        RoundedCornerShape(d.radiusXs)
                    )
                    .clickable { onChange(prefs.copy(darkTheme = value)) }
                    .padding(horizontal = d.spaceSm),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    style = t.caption,
                    color = if (selected) c.accentPrimary else c.textSecondary
                )
            }
        }
    }
}

@Composable
private fun AboutBlock() {
    val d = SdrTheme.dimen
    val c = SdrTheme.colors
    val t = SdrTheme.type

    Column(modifier = Modifier.padding(horizontal = d.spaceLg, vertical = d.spaceXs)) {
        Text("SDR++ Native", style = t.bodyMedium, color = c.textPrimary)
        Text("2.0.0-native", style = t.freqSmall, color = c.textSecondary)
        Spacer(Modifier.height(d.spaceXs))
        Text(
            "SDR++ core by AlexandreRouma · GPL-3.0",
            style = t.caption,
            color = c.textTertiary
        )
    }
}
