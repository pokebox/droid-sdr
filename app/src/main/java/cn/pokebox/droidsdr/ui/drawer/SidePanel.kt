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
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.pokebox.droidsdr.core.BandChart
import cn.pokebox.droidsdr.core.ConnectionError
import cn.pokebox.droidsdr.core.DECIMATIONS
import cn.pokebox.droidsdr.core.SCAN_STEPS
import cn.pokebox.droidsdr.core.TUNING_OFFSETS
import cn.pokebox.droidsdr.core.stepLabel
import cn.pokebox.droidsdr.core.ConnectionState
import cn.pokebox.droidsdr.core.FFT_SIZES
import cn.pokebox.droidsdr.core.FftWindow
import cn.pokebox.droidsdr.core.FreqFormat
import cn.pokebox.droidsdr.core.SdrController
import cn.pokebox.droidsdr.core.SdrUiState
import cn.pokebox.droidsdr.core.SdrNative
import cn.pokebox.droidsdr.core.SourceKind
import cn.pokebox.droidsdr.core.TuningMode
import cn.pokebox.droidsdr.core.UsbSourceDevice
import cn.pokebox.droidsdr.core.basebandBwLabel
import cn.pokebox.droidsdr.ui.panel.PanelSection
import cn.pokebox.droidsdr.ui.panel.ValueSlider
import cn.pokebox.droidsdr.ui.theme.ColormapStyle
import cn.pokebox.droidsdr.ui.theme.NumericFontFamily
import cn.pokebox.droidsdr.ui.theme.SdrTheme

/** 纯界面偏好。与后端状态无关，所以不进 ViewModel。 */
data class UiPrefs(
    val darkTheme: Boolean = true,
    val colormap: ColormapStyle = ColormapStyle.Turbo,
    /**
     * 是否显示瀑布图。
     *
     * 关掉之后频谱区只剩刻度 + FFT 曲线，空出来的高度全给下方控件 ——
     * 竖屏手机上"调参数"和"看瀑布"本来就不常同时需要。
     */
    val showWaterfall: Boolean = true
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
            // 档位跟着源走：HackRF 2–20M、RSP1 1.536–8M、RTL-SDR 1.024–3.2M。
            // 不是"隐藏掉几个选项"，而是这三套硬件根本没有同一组速率。
            RateChooser(
                rates = state.source.kind.sampleRates,
                current = state.source.sampleRateHz,
                enabled = state.connection == ConnectionState.Connected
            ) { controller.setSampleRate(it) }
            Text(
                "改采样率会重建数据流，频谱跨度随之复位到整段带宽。",
                style = t.hint,
                color = c.textHint
            )

            Spacer(Modifier.height(12.dp))
            // 抽取：与 SDR++ Source→Decimation 同义。放着不动时是 1（不抽）。
            Text("抽取", style = t.controlLabel, color = c.textPrimary)
            ChipScrollRow(
                options = DECIMATIONS,
                current = state.source.decimation,
                labelOf = { if (it == 1) "关" else "${it}×" },
                enabled = state.connection == ConnectionState.Connected
            ) { controller.setDecimation(it) }
            Text(
                "抽取 ${state.source.decimation}× → 有效采样率 ${
                    FreqFormat.sampleRate(state.effectiveSampleRateHz)
                }；频谱跨度随之上限收窄",
                style = t.hint,
                color = c.textHint
            )

            Spacer(Modifier.height(12.dp))
            // LO 泄漏在 0 Hz 是一根尖峰，拨到硬件中心时最明显。三种源都有这个问题
            // （零中频架构的通病），所以这一项不按源隐藏。
            ToggleLine(
                title = "IQ 校正（去直流）",
                subtitle = "压掉 0 Hz 的本振泄漏；拐点约 50 Hz，中心附近的真实信号也会被削",
                checked = state.source.iqCorrection,
                enabled = state.connection == ConnectionState.Connected
            ) { controller.setIqCorrection(it) }

            Spacer(Modifier.height(12.dp))
            // 调谐偏移：变频器 / LNB 用户把中频换算成"真实频率"用。
            // 上游是 None/Manual + 自定义具名项；这里给常用值做成 chip，够用且不用键盘输入。
            Text("调谐偏移", style = t.controlLabel, color = c.textPrimary)
            ChipScrollRow(
                options = TUNING_OFFSETS,
                current = state.source.tuningOffsetHz,
                labelOf = { hz ->
                    when (hz) {
                        0L -> "关"
                        -120_000_000L -> "-120M"
                        120_000_000L -> "+120M"
                        -9_750_000_000L -> "-9.75G"
                        9_750_000_000L -> "+9.75G"
                        else -> FreqFormat.compact(hz, 3)
                    }
                }
            ) { controller.setTuningOffset(it) }
            Text(
                if (state.source.tuningOffsetHz == 0L) {
                    "硬件频率 = 界面显示的频率。变频器/LNB 用户可在这里加上本振偏移。"
                } else {
                    "硬件实际调到 ${FreqFormat.compact(state.hwCenterHz + state.source.tuningOffsetHz, 4)}，" +
                        "界面仍按真实频率显示"
                },
                style = t.hint,
                color = c.textHint
            )

            // 模拟带宽：RTL-SDR 没有这个旋钮（中频带宽由 tuner 与采样率决定），整段不显示——
            // 显示一个点了没反应的控件比不显示更糟。
            if (state.source.kind.basebandBws.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                Text("模拟带宽", style = t.controlLabel, color = c.textPrimary)
                ChipScrollRow(
                    options = state.source.kind.basebandBws,
                    current = state.source.basebandBwHz,
                    labelOf = { basebandBwLabel(it) },
                    enabled = state.connection == ConnectionState.Connected
                ) { controller.setBasebandBw(it) }
                Text(
                    if (state.source.kind == SourceKind.HACKRF) {
                        "Auto 按采样率自动算（与 SDR++ 默认一致）；收弱信号时可收窄以压掉邻道。"
                    } else {
                        "MSi001 的 8 档带通：收弱信号时收窄，压掉邻道强信号。"
                    },
                    style = t.hint,
                    color = c.textHint
                )
                // 采样率高于最大模拟带宽时，多出来的那一段只是滤波器滚降，不是信号。
                // 不说清楚的话，10 MS/s + 8 MHz 带宽会被读成"能看到 10 MHz 宽的东西"。
                val maxBw = state.source.kind.basebandBws.maxOrNull() ?: 0
                if (maxBw > 0 && state.source.sampleRateHz > maxBw) {
                    val edge = (state.source.sampleRateHz - maxBw) / 2.0 / 1_000_000.0
                    Text(
                        "采样率 ${FreqFormat.sampleRate(state.source.sampleRateHz)} 高于 ${
                            basebandBwLabel(maxBw)
                        } 带宽：两侧各约 %.1f MHz 只是滤波器滚降，不是真实信号。"
                            .format(edge),
                        style = t.hint,
                        color = c.warning
                    )
                }
            }
        }

        PanelSection("增益") {
            when (state.source.kind) {
                SourceKind.HACKRF -> {
                    // 三个独立增益项。没有"总增益"这种合成参数。
                    // step 是物理步进（LNA 8 / VGA 2），不是 Material3 的"分段数"——
                    // 分段数算错一档就整条滑轨错位，物理步进不会。
                    ValueSlider(
                        title = "LNA",
                        value = state.source.lnaGainDb.toFloat(),
                        range = 0f..40f,
                        step = 8f,
                        label = "${state.source.lnaGainDb} dB",
                        hint = "0–40 dB，步进 8 dB",
                        enabled = state.connection == ConnectionState.Connected,
                        disabledHint = "连接设备后可调",
                        onChange = { controller.setLnaGain(it.toInt()) }
                    )
                    // 两个滑块之间 18dp，不是 8dp：ValueSlider 自带说明行（11sp），
                    // 8dp 只比"滑轨→说明"的 4dp 大一倍，用户会把 LNA 的说明读成 VGA 的说明。
                    Spacer(Modifier.height(18.dp))
                    ValueSlider(
                        title = "VGA",
                        value = state.source.vgaGainDb.toFloat(),
                        range = 0f..62f,
                        step = 2f,
                        label = "${state.source.vgaGainDb} dB",
                        hint = "0–62 dB，步进 2 dB",
                        enabled = state.connection == ConnectionState.Connected,
                        disabledHint = "连接设备后可调",
                        onChange = { controller.setVgaGain(it.toInt()) }
                    )
                    Spacer(Modifier.height(18.dp))
                    ToggleLine(
                        title = "RF 放大器（AMP，+14 dB）",
                        subtitle = "会明显抬高噪声底，弱信号时才开",
                        checked = state.source.ampEnabled,
                        enabled = state.connection == ConnectionState.Connected
                    ) { controller.setAmpEnabled(it) }
                }

                SourceKind.RSP1 -> {
                    // MSi001 的增益链是 三段串联：LNA(+24) → 混频器(+19) → 基带(0–59)。
                    // 只有基带是连续的，前两段是"通/断"式衰减，所以做成开关而不是滑块。
                    ValueSlider(
                        title = "基带增益",
                        value = state.source.rsp1BasebandGainDb.toFloat(),
                        range = 0f..59f,
                        step = 1f,
                        label = "${state.source.rsp1BasebandGainDb} dB",
                        hint = "0–59 dB，ADC 之前那一段；底噪主要由它决定",
                        enabled = state.connection == ConnectionState.Connected,
                        disabledHint = "连接设备后可调",
                        onChange = { controller.setRsp1Gain(basebandDb = it.toInt()) }
                    )
                    Spacer(Modifier.height(18.dp))
                    ToggleLine(
                        title = "LNA 衰减（-24 dB）",
                        subtitle = "射频端增益。强信号过载时打开；平时关着灵敏度最高",
                        checked = state.source.rsp1LnaReduced,
                        enabled = state.connection == ConnectionState.Connected
                    ) { controller.setRsp1Gain(lnaReduced = it) }
                    ToggleLine(
                        title = "混频器衰减（-19 dB）",
                        subtitle = "中频增益。互调严重时打开，代价是噪声系数变差",
                        checked = state.source.rsp1MixerReduced,
                        enabled = state.connection == ConnectionState.Connected
                    ) { controller.setRsp1Gain(mixerReduced = it) }
                    Text(
                        "三段合计 0–102 dB。LNA 决定灵敏度，基带只影响底噪——" +
                            "弱信号优先动 LNA，强信号过载先降基带。",
                        style = t.hint,
                        color = c.textHint
                    )
                }

                SourceKind.RTLSDR -> {
                    // R820T 的增益是离散档（约 29 档），界面按 0.1 dB 给，
                    // 驱动会吸附到最接近且不超过的一档，返回值再覆盖回来。
                    ToggleLine(
                        title = "自动增益（tuner AGC）",
                        subtitle = "R820T 内部 AGC；弱信号/强台混在一起时手动更可控",
                        checked = state.source.rtlGainAuto,
                        enabled = state.connection == ConnectionState.Connected
                    ) { controller.setRtlGainAuto(it) }
                    Spacer(Modifier.height(10.dp))
                    ValueSlider(
                        title = "tuner 增益",
                        value = state.source.rtlTunerGainTenthDb / 10f,
                        range = 0f..49.6f,
                        step = 0.1f,
                        label = "%.1f dB".format(state.source.rtlTunerGainTenthDb / 10f),
                        hint = "0–49.6 dB；实际生效档位由驱动吸附",
                        enabled = state.connection == ConnectionState.Connected && !state.source.rtlGainAuto,
                        disabledHint = if (state.source.rtlGainAuto) "自动增益下不可调" else "连接设备后可调",
                        onChange = { controller.setRtlTunerGain((it * 10).toInt()) }
                    )
                }
            }

            // 天线供电只对支持的硬件显示：HackRF 是 antenna enable，
            // RTL-SDR Blog 版是 GPIO 控制的 bias tee，RSP1 复刻版没有这一路。
            if (state.source.kind.hasBiasTee) {
                Spacer(Modifier.height(18.dp))
                ToggleLine(
                    title = "天线供电（Bias Tee）",
                    subtitle = "给有源天线/前置放大器供电",
                    checked = state.source.biasTee,
                    enabled = state.connection == ConnectionState.Connected
                ) { controller.setBiasTee(it) }
            }
        }

        PanelSection("调谐") {
            // SDR++ 顶栏那个 Center/Normal 按钮。放侧栏而不是频率头：
            // 头部已经有步进、±、输入三组控件，再塞一个分段控件会挤到读不清频率。
            ChipRow(
                options = TuningMode.entries.toList(),
                current = state.tuningMode,
                labelOf = { if (it == TuningMode.CENTER) "中心" else "普通" },
                hint = if (state.tuningMode == TuningMode.CENTER)
                    "通道固定在屏幕正中，调谐即搬硬件中心频率"
                else
                    "通道在带宽内移动，出了视图才平移；放不下时才搬中心"
            ) { controller.setTuningMode(it) }
        }

        BandPlanSection(onBandsReload)

        PanelSection("关于") {
            Text("droidSDR 原生界面", color = c.textSecondary, style = t.body)
            Text(
                "解调与信号处理来自 SDR++ 上游 dsp（FM/AM/SSB/CW/BroadcastFM、FIR、多相重采样、AGC、去加重），" +
                    "界面用 Android 原生控件重写。",
                style = t.hint,
                color = c.textHint
            )
            Text(
                "ADS-B 解调与 CPR 解码移植自 dump1090（BSD-3-Clause，Salvatore Sanfilippo）。" +
                    "完整许可见仓库根目录 NOTICE。",
                style = t.hint,
                color = c.textHint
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
            style = t.hint,
            color = c.textHint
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
            style = t.hint,
            color = c.textHint
        )
    }
}

@Composable
private fun ConnectionBlock(state: SdrUiState, controller: SdrController) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val connected = state.connection == ConnectionState.Connected

    // 断开状态下进菜单就扫一次：插拔之后不用重启应用，重新打开菜单即可。
    // key 用 connected 而不是 Unit：断开的那一刻也重扫一次，拿到最新的一台。
    LaunchedEffect(connected) {
        if (!connected) controller.refreshDevices()
    }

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
                    ConnectionState.Connected -> "已连接 · ${state.source.kind.displayName}"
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

        if (connected) {
            // 当前设备的源类型在连接时已经确定，这里只补一句能力说明：
            // 只收不发的设备要让用户知道发射入口为什么消失。
            Text(
                if (state.source.kind.canTransmit) {
                    "收发半双工：发射期间接收暂停"
                } else {
                    "只接收设备：发射相关功能已禁用"
                },
                style = t.hint,
                color = c.textHint
            )
            Spacer(Modifier.height(10.dp))
            OutlineAction("断开设备", c.danger) { controller.disconnect() }
        } else {
            val devices = state.devices
            if (devices.isEmpty()) {
                Text(
                    "没有找到 SDR 设备。支持 HackRF、RSP1（含复刻版）与 RTL-SDR，" +
                        "插好后点下面的重新扫描。",
                    style = t.hint,
                    color = c.textHint
                )
                Spacer(Modifier.height(10.dp))
                OutlineAction("重新扫描", c.accentPrimary) { controller.refreshDevices() }
            } else {
                Column {
                    devices.forEach { d ->
                        DeviceRow(
                            device = d,
                            selected = d.key == state.selectedDeviceKey,
                            onClick = { controller.selectDevice(d.key) }
                        )
                        Spacer(Modifier.height(6.dp))
                    }
                }
                Spacer(Modifier.height(4.dp))
                val chosen = devices.firstOrNull { it.key == state.selectedDeviceKey } ?: devices.first()
                OutlineAction("连接 ${chosen.kind.displayName}", c.accentPrimary) { controller.connect() }
            }
        }

        if (state.connection == ConnectionState.Error) {
            Spacer(Modifier.height(6.dp))
            Text(
                if (state.connectionError == ConnectionError.SourceStartFailed) {
                    // 实测：驱动层报 errno=71 (EPROTO)——设备没有生效的 USB 配置，
                    // 这是上一次异常退出（拔线/崩溃）留下的状态，APP 内无法复位。
                    "设备停在异常状态（USB 无有效配置）。拔掉重插一次即可恢复；" +
                        "若反复出现，检查 OTG 供电与线材。"
                } else {
                    "检查 OTG 供电与 USB 权限。设备被占用时先关掉其它 SDR 应用。"
                },
                style = t.hint,
                color = c.textHint
            )
        }
    }
}

/** 一台候选设备。只收的源在右侧标出来，免得连上才发现发射按钮没了。 */
@Composable
private fun DeviceRow(device: UsbSourceDevice, selected: Boolean, onClick: () -> Unit) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                if (selected) c.accentPrimary.copy(alpha = 0.14f) else c.bgSurfaceRaised,
                RoundedCornerShape(8.dp)
            )
            .border(
                1.dp,
                if (selected) c.accentPrimary.copy(alpha = 0.8f) else c.borderDefault,
                RoundedCornerShape(8.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(device.kind.displayName, color = c.textPrimary, style = t.body)
            Text(
                "%04x:%04x".format(device.vendorId, device.productId),
                color = c.textHint,
                style = t.hint
            )
        }
        Text(
            if (device.kind.canTransmit) "收发" else "只收",
            color = if (device.kind.canTransmit) c.success else c.textTertiary,
            style = t.hint
        )
    }
}

private fun errorText(err: ConnectionError?): String = when (err) {
    ConnectionError.UsbPermissionDenied -> "USB 权限被拒绝"
    ConnectionError.NoDevice -> "没有找到 SDR 设备"
    ConnectionError.DeviceBusy -> "设备被占用"
    ConnectionError.SourceStartFailed -> "设备没有数据（起流失败）"
    ConnectionError.AudioFailure -> "音频输出失败"
    ConnectionError.NativeMissing -> "原生库未加载（APK 不完整）"
    ConnectionError.Unknown -> "打开失败"
    null -> "未连接"
}

@Composable
internal fun OutlineAction(text: String, color: androidx.compose.ui.graphics.Color, onClick: () -> Unit) {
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
    // 单行等宽：采样率是"选一个"的互斥选项，分两行会让 16M/20M 看起来像另一类参数，
    // 而且用户报的正是"16M/20M 跑到第二行"。6 档挤一行靠 weight 均分，不再换行。
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        rates.forEach { r ->
            Chip(
                label = FreqFormat.sampleRate(r).replace(" MS/s", "M"),
                active = r == current,
                enabled = enabled,
                modifier = Modifier.weight(1f),
                fillWidth = true
            ) { onSelect(r) }
        }
    }
}

/**
 * 选项较多、标签又不宜压缩时用的横向滚动 chip 行。
 *
 * 与 [ChipRow] 的分工：ChipRow 是"一条刻度尺"（等宽、不滚动），适合 4–6 档；
 * 这里用于 17 档这类放不下的情况——等宽会把 `1.75M` 压成 `1.7…`，
 * 换行则会把 Auto 和 28M 读成两组。滚动保持单一序列，也不丢字。
 */
@Composable
internal fun <T> ChipScrollRow(
    options: List<T>,
    current: T,
    labelOf: (T) -> String,
    enabled: Boolean = true,
    onSelect: (T) -> Unit
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
    ) {
        options.forEach { o ->
            Chip(label = labelOf(o), active = o == current, enabled = enabled) { onSelect(o) }
        }
    }
}

/**
 * 一组互斥选项的横向排列。
 *
 * 等宽的用途是让**同量纲选项**读成一条刻度尺（2M/4M/8M…、1024/2048/4096…）：
 * 六个宽窄不一的实心块会被读成"六个各自独立的按钮、可以多选"，等宽才读成"当前档 + 刻度"。
 * **词形标签不是刻度尺** —— Turbo / Viridis / GrayScale 是三个名词，不是三个刻度，
 * 强行等宽只会得到 `GrayScal…`，而截断比宽窄不一更糟。
 *
 * `≤5 字` 只是上面这条的**可执行代理**（够用的近似），不是判据本身：
 * 将来若出现 `16384k` 这种 6 字数字标签，按"同量纲"该等宽、按字数会被 wrap ——
 * 那时回头按这条原意改，别被 5 卡住。
 *
 * 判断放在组件内部而不是让每个调用点传 flag：少一个出错点，调用点也不会各写一套。
 */
@Composable
internal fun <T> ChipRow(
    options: List<T>,
    current: T,
    labelOf: (T) -> String,
    hint: String? = null,
    onSelect: (T) -> Unit
) {
    val fill = options.size >= 4 && options.maxOf { labelOf(it).length } <= 5
    Column {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            options.forEach { o ->
                Chip(
                    label = labelOf(o),
                    active = o == current,
                    modifier = if (fill) Modifier.weight(1f) else Modifier,
                    fillWidth = fill
                ) { onSelect(o) }
            }
        }
        // hint 槽位与 ValueSlider 对齐（chips 下方 4dp）：标题、控件、说明三档分开，
        // 说明不再塞进标题的括号里——那会让标题和说明又一次长在一起。
        if (hint != null) {
            Text(
                hint,
                style = SdrTheme.type.hint,
                color = SdrTheme.colors.textHint,
                modifier = Modifier.padding(start = 12.dp, top = 4.dp)
            )
        }
    }
}

/**
 * 选择项 chip。
 *
 * 视觉 32dp 高，命中区 48dp（Material 最小触摸目标）。两层 Box：
 * 外层只负责点击，视觉层保持原配色尺寸不变，列表密度不受影响。
 *
 * [fillWidth]：让视觉块撑满所在槽位（等宽）。用途不是"对齐好看"，而是让**同量纲选项**
 * 读成一条刻度尺 —— 6 个宽窄不一的实心块会被读成"6 个各自独立的按钮（可以多选）"。
 * 词形标签（色图名）不适用；≤3 项也不适用（会变成两三个巨型块），由 [ChipRow] 判定。
 *
 * 数字用等宽字体：采样率/FFT 点数的位数会变，比例字体下每档宽度不一致，看着像没对齐。
 */
@Composable
internal fun Chip(
    label: String,
    active: Boolean,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    fillWidth: Boolean = false,
    onClick: () -> Unit
) {
    val c = SdrTheme.colors
    Box(
        modifier = modifier
            .height(48.dp)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .then(if (fillWidth) Modifier.fillMaxWidth() else Modifier)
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
                // 等宽填充时内边距 10dp → 4dp。注意 padding 在这里是**最小值**：
                // 内容居中分配余量，短标签的视觉间距一点没变（`16M` 在 49.83dp 槽里
                // 仍是每侧 13.2dp）；4dp 只在文字长到快贴边时才生效。
                // 所以这不是"为塞下而牺牲留白"，是取消一个会误杀长标签的下限。
                //
                // chip 槽宽必须按**实际内容宽**重算，不能直接套 411dp 的数
                // （抽屉 = 屏宽×0.86，内容 = 抽屉−24，12sp 等宽每字 7.2dp）：
                //   采样率 6 档：411→槽 49.9 文字位 39.9 vs `16M` 21.6 ✓；360→42.6 / 32.6 ✓
                //   FFT  5 档：411→61.1 / 51.1 vs `16384` 36.0 ✓；360→52.3 / 42.3 ✓
                //   色图  4 档：411→77.9 / 67.9 vs `GrayScale` 64.8 ✓；360→66.9 / 56.9 ✗
                // 最后一行就是色图必须 wrap 的原因（10dp 内边距时 360dp 上采样率
                // 只剩 20.6dp < 21.6、FFT 只剩 30.3 < 36.0，同样会截断）。
                .padding(horizontal = if (fillWidth) 4.dp else 10.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                label,
                color = when {
                    !enabled -> c.textDisabled
                    active -> c.accentPrimary
                    else -> c.textSecondary
                },
                fontSize = 12.sp,
                fontFamily = NumericFontFamily,
                // 字重恒定：选中若加粗，文字会瞬时宽 1–2dp，等宽槽里看得出跳动。
                // 选中态只靠底色 accentSubtle + 1dp accentPrimary 边 + 文字变色区分。
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
internal fun ToggleLine(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit
) {
    val c = SdrTheme.colors
    Row(
        // 整行可点：之前只有右侧那个 Switch 能点，标题区按下去没反应，
        // 和面板里其它开关行（噪声抑制等）的行为不一致。
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onChange(!checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = if (enabled) c.textPrimary else c.textDisabled, style = SdrTheme.type.body)
            // 副标题与滑块说明共用 hint 样式：两者字号相同、只是行高 14 vs 16、
            // 颜色差一点点——并排出现时"差一点点"就是显脏的根源，统一成一套。
            Text(subtitle, style = SdrTheme.type.hint, color = c.textHint)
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
