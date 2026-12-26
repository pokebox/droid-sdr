package cn.pokebox.droidsdr.ui.drawer

import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cn.pokebox.droidsdr.BuildConfig
import cn.pokebox.droidsdr.MapRuntime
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
import cn.pokebox.droidsdr.ui.LicenseScreen
import cn.pokebox.droidsdr.ui.panel.PanelSection
import cn.pokebox.droidsdr.ui.panel.ValueSlider
import cn.pokebox.droidsdr.ui.theme.ColormapStyle
import cn.pokebox.droidsdr.ui.theme.NumericFontFamily
import cn.pokebox.droidsdr.ui.theme.SdrTheme
import cn.pokebox.droidsdr.core.i18n.AppLanguage
import cn.pokebox.droidsdr.core.i18n.I18n
import cn.pokebox.droidsdr.core.i18n.tr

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
 * 分区顺序：Source（设备参数）→ Display（频谱外观）→ About。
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
    onBandsReload: () -> Unit = {},
    /** 打开输入映射覆盖层。宿主在页面上渲染，按键事件才走得到 Activity。 */
    onOpenInputMapping: () -> Unit = {},
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    var showLicense by remember { mutableStateOf(false) }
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
            Text(tr("菜单"), color = c.textPrimary, style = t.title, modifier = Modifier.weight(1f))
            if (showClose) {
                IconButton(onClick = onClose) {
                    Icon(Icons.Default.Close, contentDescription = tr("关闭"), tint = c.textSecondary, modifier = Modifier.size(20.dp))
                }
            }
        }

        ConnectionBlock(state, controller)

        PanelSection(tr("采样率")) {
            // 档位跟着源走：HackRF 2–20M、RSP1 1.536–8M、RTL-SDR 1.024–3.2M、PlutoSDR 1–8M。
            // 不是"隐藏掉几个选项"，而是这几套硬件根本没有同一组速率。
            RateChooser(
                rates = state.source.kind.sampleRates,
                current = state.source.sampleRateHz,
                enabled = state.connection == ConnectionState.Connected
            ) { controller.setSampleRate(it) }
            Text(
                tr("切换后重建数据流，频谱跨度复位至全带宽。"),
                style = t.hint,
                color = c.textHint
            )

            Spacer(Modifier.height(12.dp))
            // 抽取：在 IQ 前端降低采样率。放着不动时是 1（不抽）。
            Text(tr("抽取"), style = t.controlLabel, color = c.textPrimary)
            ChipScrollRow(
                options = DECIMATIONS,
                current = state.source.decimation,
                labelOf = { if (it == 1) tr("关") else "${it}×" },
                enabled = state.connection == ConnectionState.Connected
            ) { controller.setDecimation(it) }
            Text(
                tr(
                    "抽取 {dec}× → 有效采样率 {rate}",
                    "dec" to state.source.decimation,
                    "rate" to FreqFormat.sampleRate(state.effectiveSampleRateHz)
                ),
                style = t.hint,
                color = c.textHint
            )

            Spacer(Modifier.height(12.dp))
            // LO 泄漏在 0 Hz 是一根尖峰，拨到硬件中心时最明显。各类零中频源都有这个问题
            // （零中频架构的通病），所以这一项不按源隐藏。
            ToggleLine(
                title = tr("IQ 校正（去直流）"),
                subtitle = tr("抑制 0 Hz 本振泄漏；截止约 50 Hz，近载波信号同步衰减"),
                checked = state.source.iqCorrection,
                enabled = state.connection == ConnectionState.Connected
            ) { controller.setIqCorrection(it) }

            Spacer(Modifier.height(12.dp))
            // 调谐偏移：变频器 / LNB 用户把中频换算成"真实频率"用。
            // 常用值做成 chip，不用键盘输入。
            Text(tr("调谐偏移"), style = t.controlLabel, color = c.textPrimary)
            ChipScrollRow(
                options = TUNING_OFFSETS,
                current = state.source.tuningOffsetHz,
                labelOf = { hz ->
                    when (hz) {
                        0L -> tr("关")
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
                    tr("未启用：硬件频率即显示频率。变频器/LNB 在此设本振偏移。")
                } else {
                    tr(
                        "硬件频率 {freq}；",
                        "freq" to FreqFormat.compact(state.hwCenterHz + state.source.tuningOffsetHz, 4)
                    ) + tr("界面仍显示真实频率")
                },
                style = t.hint,
                color = c.textHint
            )

            // 模拟带宽：RTL-SDR 没有这个旋钮（中频带宽由 tuner 与采样率决定），整段不显示——
            // 显示一个点了没反应的控件比不显示更糟。
            if (state.source.kind.basebandBws.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                Text(tr("模拟带宽"), style = t.controlLabel, color = c.textPrimary)
                ChipScrollRow(
                    options = state.source.kind.basebandBws,
                    current = state.source.basebandBwHz,
                    labelOf = { basebandBwLabel(it) },
                    enabled = state.connection == ConnectionState.Connected
                ) { controller.setBasebandBw(it) }
                Text(
                    when (state.source.kind) {
                        SourceKind.HACKRF -> tr("自动：按采样率确定；收窄抑制邻道。")
                        SourceKind.PLUTOSDR -> tr("AD9363 模拟低通；自动档跟随采样率。")
                        else -> tr("MSi001 八档带通；收窄抑制邻道强信号。")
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
                        tr(
                            "采样率 {rate} 超出 {max} 带宽：两侧各约 {edge} MHz 为滤波器滚降",
                            "rate" to FreqFormat.sampleRate(state.source.sampleRateHz),
                            "max" to basebandBwLabel(maxBw),
                            "edge" to "%.1f".format(edge)
                        ),
                        style = t.hint,
                        color = c.warning
                    )
                }
            }
        }

        PanelSection(tr("增益")) {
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
                        hint = tr("0–40 dB，步进 8 dB"),
                        enabled = state.connection == ConnectionState.Connected,
                        disabledHint = tr("连接设备后可调"),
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
                        hint = tr("0–62 dB，步进 2 dB"),
                        enabled = state.connection == ConnectionState.Connected,
                        disabledHint = tr("连接设备后可调"),
                        onChange = { controller.setVgaGain(it.toInt()) }
                    )
                    Spacer(Modifier.height(18.dp))
                    ToggleLine(
                        title = tr("RF 放大器（AMP，+14 dB）"),
                        subtitle = tr("抬高噪声底，弱信号时启用"),
                        checked = state.source.ampEnabled,
                        enabled = state.connection == ConnectionState.Connected
                    ) { controller.setAmpEnabled(it) }
                }

                SourceKind.RSP1 -> {
                    // MSi001 的增益链是 三段串联：LNA(+24) → 混频器(+19) → 基带(0–59)。
                    // 只有基带是连续的，前两段是"通/断"式衰减，所以做成开关而不是滑块。
                    ValueSlider(
                        title = tr("基带增益"),
                        value = state.source.rsp1BasebandGainDb.toFloat(),
                        range = 0f..59f,
                        step = 1f,
                        label = "${state.source.rsp1BasebandGainDb} dB",
                        hint = tr("0–59 dB；基带级增益，决定底噪"),
                        enabled = state.connection == ConnectionState.Connected,
                        disabledHint = tr("连接设备后可调"),
                        onChange = { controller.setRsp1Gain(basebandDb = it.toInt()) }
                    )
                    Spacer(Modifier.height(18.dp))
                    ToggleLine(
                        title = tr("LNA 衰减（-24 dB）"),
                        subtitle = tr("射频级；过载时启用，常态关闭为最高灵敏度"),
                        checked = state.source.rsp1LnaReduced,
                        enabled = state.connection == ConnectionState.Connected
                    ) { controller.setRsp1Gain(lnaReduced = it) }
                    ToggleLine(
                        title = tr("混频器衰减（-19 dB）"),
                        subtitle = tr("混频级；互调严重时启用，噪声系数变差"),
                        checked = state.source.rsp1MixerReduced,
                        enabled = state.connection == ConnectionState.Connected
                    ) { controller.setRsp1Gain(mixerReduced = it) }
                    Text(
                        tr("三级合计 0–102 dB；") +
                            tr("弱信号调 LNA，过载降基带。"),
                        style = t.hint,
                        color = c.textHint
                    )
                }

                SourceKind.RTLSDR -> {
                    // R820T 的增益是离散档（约 29 档），界面按 0.1 dB 给，
                    // 驱动会吸附到最接近且不超过的一档，返回值再覆盖回来。
                    ToggleLine(
                        title = tr("自动增益（tuner AGC）"),
                        subtitle = tr("R820T 内置 AGC；强弱台共存时手动更可控"),
                        checked = state.source.rtlGainAuto,
                        enabled = state.connection == ConnectionState.Connected
                    ) { controller.setRtlGainAuto(it) }
                    Spacer(Modifier.height(10.dp))
                    ValueSlider(
                        title = tr("tuner 增益"),
                        value = state.source.rtlTunerGainTenthDb / 10f,
                        range = 0f..49.6f,
                        step = 0.1f,
                        label = "%.1f dB".format(state.source.rtlTunerGainTenthDb / 10f),
                        hint = tr("0–49.6 dB；实际生效档位由驱动吸附"),
                        enabled = state.connection == ConnectionState.Connected && !state.source.rtlGainAuto,
                        disabledHint = if (state.source.rtlGainAuto) tr("自动增益下不可调") else tr("连接设备后可调"),
                        onChange = { controller.setRtlTunerGain((it * 10).toInt()) }
                    )
                }

                SourceKind.PLUTOSDR -> {
                    // AD9363 只有一级 RX 增益（hardwaregain）与一个 AGC 模式开关：
                    // slow_attack 时硬件增益不可写，切手动后滑块才生效。
                    ToggleLine(
                        title = tr("自动增益（slow_attack）"),
                        subtitle = tr("AD9363 片内 AGC；强信号过载时切手动"),
                        checked = state.source.plutoGainAuto,
                        enabled = state.connection == ConnectionState.Connected
                    ) { controller.setPlutoGainAuto(it) }
                    Spacer(Modifier.height(10.dp))
                    ValueSlider(
                        title = tr("硬件增益"),
                        value = state.source.plutoGainDb.toFloat(),
                        range = -10f..71f,
                        step = 1f,
                        label = "${state.source.plutoGainDb} dB",
                        hint = tr("-10–71 dB；AD9363 RX 硬件增益"),
                        enabled = state.connection == ConnectionState.Connected && !state.source.plutoGainAuto,
                        disabledHint = if (state.source.plutoGainAuto) tr("自动增益下不可调") else tr("连接设备后可调"),
                        onChange = { controller.setPlutoGain(kotlin.math.round(it).toInt()) }
                    )
                }
            }

            // 天线供电只对支持的硬件显示：HackRF 是 antenna enable，
            // RTL-SDR Blog 版是 GPIO 控制的 bias tee，RSP1 复刻版没有这一路。
            if (state.source.kind.hasBiasTee) {
                Spacer(Modifier.height(18.dp))
                ToggleLine(
                    title = tr("天线供电（Bias Tee）"),
                    subtitle = tr("为有源天线/前置放大器供电"),
                    checked = state.source.biasTee,
                    enabled = state.connection == ConnectionState.Connected
                ) { controller.setBiasTee(it) }
            }
        }

        PanelSection(tr("调谐")) {
            // 调谐模式（Center/Normal）。放侧栏而不是频率头：
            // 头部已经有步进、±、输入三组控件，再塞一个分段控件会挤到读不清频率。
            ChipRow(
                options = TuningMode.entries.toList(),
                current = state.tuningMode,
                labelOf = { if (it == TuningMode.CENTER) tr("中心") else tr("普通") },
                hint = if (state.tuningMode == TuningMode.CENTER)
                    tr("通道固定居中；调谐即移动硬件中心频率")
                else
                    tr("通道在视图内移动；越界平移视图，仍不足则移动中心")
            ) { controller.setTuningMode(it) }
        }

        SectionDivider()
        // 发射总开关。默认隐藏所有发射入口：无线电发射受管制，不该是一个
        // "打开 App 就能按"的按钮。打开必须先过一遍安全须知。
        //
        // 整个分区只在"已连上、且这台设备有发射链路"时出现：没连设备时它只是一行
        // 无处可用的开关；RSP1 / RTL-SDR 根本没有发射链路，连"发射"这个概念都不该露出来。
        if (state.connection == ConnectionState.Connected && state.source.canTransmit) {
            PanelSection(tr("发射")) {
                var showNotice by remember { mutableStateOf(false) }
                ToggleLine(
                    title = tr("发射功能总开关"),
                    subtitle = "",
                    checked = state.txEnabled,
                    onChange = { on ->
                        // 打开只是"请求打开"：真正置位在须知点同意之后
                        if (on) showNotice = true else controller.setTxEnabled(false)
                    }
                )
                if (state.txEnabled) {
                    Text(
                        tr("仅限已取得合法授权的频率与场景使用。"),
                        style = t.hint,
                        color = c.warning
                    )
                }
                if (showNotice) {
                    TxConsentDialog(
                        onAgree = {
                            controller.setTxEnabled(true)
                            showNotice = false
                        },
                        onDismiss = { showNotice = false }
                    )
                }
            }
            SectionDivider()
        }
        PanelSection(tr("控制映射")) {
            // 蓝牙媒体键 / 键盘 / 手柄 → 动作，一台设备一份配置
            TextButton(
                onClick = onOpenInputMapping,
                contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp)
            ) {
                Text(tr("打开输入映射"), style = t.label, color = c.accentPrimary)
            }
        }
        SectionDivider()
        // 卫星联动：Look4Sat 的「Radio → Network」按 rigctld 协议往 4532 端口写
        // `F <频率>`，默认每秒一次做多普勒补偿。这里只开接收侧控制。
        PanelSection(tr("卫星联动")) {
            ToggleLine(
                title = tr("rigctld 服务"),
                subtitle = when {
                    state.adsbMode -> tr("ADS-B 模式下不可用（整段带宽归解码器）")
                    state.rigServerOn -> {
                        val v = state.selectedVfo
                        tr("监听 0.0.0.0:4532 · ") + when {
                            state.connection != ConnectionState.Connected -> tr("未接设备，暂无可调通道")
                            v == null -> tr("当前无通道")
                            else -> tr("控制 {freq} {mode}", "freq" to FreqFormat.compact(v.freqHz, 3), "mode" to v.mode.label)
                        }
                    }
                    else -> tr("Look4Sat 里填 127.0.0.1 : 4532，即可用多普勒联动当前通道")
                },
                checked = state.rigServerOn,
                // 未连接也允许先开：跟踪软件可以一直推着，接上设备立刻生效
                enabled = !state.adsbMode
            ) { controller.setRigServerEnabled(it) }
        }
        SectionDivider()
        // 网页控制：一个端口同时跑 HTTP（页面/API）与 WebSocket（实时推送 + 命令）。
        // 手机开热点时另一台设备直接用 IP 访问，不需要装 ADB、不需要装 App。
        PanelSection(tr("网页控制")) {
            val ip = remember(state.webServerOn) { if (state.webServerOn) controller.localIpv4() else null }
            var showAuth by remember { mutableStateOf(false) }
            ToggleLine(
                title = tr("局域网网页控制"),
                subtitle = when {
                    !state.webServerOn -> tr("开启后用浏览器控制全部功能，重启应用会自动恢复")
                    ip == null -> tr("监听 0.0.0.0:{port} · 当前没有局域网地址（开热点或连 Wi-Fi）", "port" to state.webPort)
                    else -> "http://$ip:${state.webPort}" +
                        (if (controller.webAuthOn()) tr(" · 需要登录") else "") +
                        tr(" · 飞机数据 /data/aircraft.json")
                },
                checked = state.webServerOn
            ) { controller.setWebServerEnabled(it) }
            TextButton(
                onClick = { showAuth = true },
                contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp)
            ) {
                Text(
                    if (controller.webAuthOn()) tr("登录鉴权：已启用（点此查看/修改）") else tr("登录鉴权：未设置，当前不加密"),
                    style = t.label,
                    color = if (controller.webAuthOn()) c.accentPrimary else c.textSecondary
                )
            }
            if (showAuth) {
                WebAuthDialog(
                    initialUser = controller.webAuthUser(),
                    initialPass = controller.webAuthPass(),
                    onSave = { u, p ->
                        controller.setWebAuth(u, p)
                        showAuth = false
                    },
                    onDismiss = { showAuth = false }
                )
            }

            // 自定义前端：选一个文件夹，页面优先从那里读，改完刷新即可生效。
            val pickDir = rememberLauncherForActivityResult(
                ActivityResultContracts.OpenDocumentTree()
            ) { uri ->
                if (uri != null) {
                    controller.setWebUiTree(uri)
                    controller.toast(tr("自定义前端目录已设置，刷新网页生效"))
                }
            }
            TextButton(
                onClick = { pickDir.launch(null) },
                contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp)
            ) {
                Text(
                    tr("自定义前端：") + state.webUiTreeName.ifEmpty { tr("未选择（用内置页面）") },
                    style = t.label,
                    color = if (state.webUiTreeName.isEmpty()) c.textSecondary else c.accentPrimary
                )
            }
            if (state.webUiTreeName.isNotEmpty()) {
                TextButton(
                    onClick = {
                        val n = controller.exportWebTemplate()
                        controller.toast(
                            if (n > 0) tr("已导出 {n} 个文件，模板为 index.template.html", "n" to n)
                            else tr("导出失败：检查该目录的写入权限")
                        )
                    },
                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp)
                ) {
                    Text(tr("导出默认模板（index.template.html）"), style = t.label, color = c.accentPrimary)
                }
                TextButton(
                    onClick = { controller.clearWebUiTree() },
                    contentPadding = PaddingValues(horizontal = 0.dp, vertical = 2.dp)
                ) {
                    Text(tr("恢复内置页面"), style = t.label, color = c.textSecondary)
                }
            }
        }
        SectionDivider()
        BandPlanSection(onBandsReload)
        SectionDivider()
        // 地图瓦片缓存管理：仅在线瓦片底图（grid 版）需要，高德版由 SDK 自行管理。
        if (MapRuntime.hasTileCache) {
            MapCacheSection()
            SectionDivider()
        }
        // 语言入口：抽屉菜单底部，任何状态下都能调，不依赖硬件，也不占用功能标签页。
        // 语言较多（跟随系统 + 13 种），用一行当前值 + 弹窗单选列表，避免 chips 横向挤不下。
        PanelSection(tr("语言")) {
            val langCtx = LocalContext.current
            var pickerOpen by remember { mutableStateOf(false) }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { pickerOpen = true }
                    .padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    tr("界面语言"),
                    style = t.body,
                    color = c.textPrimary,
                    modifier = Modifier.weight(1f)
                )
                Text(I18n.mode.displayLabel, style = t.body, color = c.accentPrimary)
                Spacer(Modifier.width(6.dp))
                Text("▾", style = t.body, color = c.textSecondary)
            }
            if (pickerOpen) {
                LanguagePickerDialog(
                    current = I18n.mode,
                    onDismiss = { pickerOpen = false }
                ) { picked ->
                    I18n.setLanguage(langCtx, picked)
                    pickerOpen = false
                }
            }
        }
        SectionDivider()

        // 菜单底部：版本信息与许可证入口。
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 10.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                tr("版本 {ver} ({code})", "ver" to BuildConfig.VERSION_NAME, "code" to BuildConfig.VERSION_CODE),
                style = t.caption,
                color = c.textTertiary
            )
            Text("  ·  ", style = t.caption, color = c.textTertiary)
            Text(
                "LICENSE",
                style = t.caption.copy(fontWeight = FontWeight.SemiBold),
                color = c.accentPrimary,
                modifier = Modifier
                    .clickable(onClickLabel = tr("打开许可证页面")) { showLicense = true }
                    .padding(horizontal = 4.dp, vertical = 6.dp)
            )
        }
        if (showLicense) {
            LicenseScreen(onDismiss = { showLicense = false })
        }
        // native 加载失败是硬错误，不能因为底部只放版本与许可证入口就吞掉
        if (!SdrNative.available) {
            Text(
                tr("native 库加载失败：{err}", "err" to (SdrNative.loadError ?: "unknown")),
                style = t.caption,
                color = c.danger,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
            )
        }
        Spacer(Modifier.height(32.dp))
    }
}

/**
 * 侧栏大分区之间的分割线。
 *
 * 只用在「频率刻度」上下：它既是设置区与内容区的边界，也是内容区与关于页的边界。
 * 其余小节靠标题的字号与颜色区分，加线会让侧栏变成一堆横条。
 */
@Composable
private fun SectionDivider() {
    HorizontalDivider(
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
        thickness = 1.dp,
        color = SdrTheme.colors.borderSubtle
    )
}

@Composable
private fun BandPlanSection(onBandsReload: () -> Unit) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val ctx = LocalContext.current
    var label by remember(I18n.lang) { mutableStateOf(BandChart.sourceLabel(ctx)) }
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
            r.error != null -> tr("导入失败：{err}", "err" to r.error)
            r.skipped > 0 -> tr("已导入 {ok} 段，跳过 {skip} 行", "ok" to r.ok, "skip" to r.skipped)
            else -> tr("已导入 {ok} 段", "ok" to r.ok)
        }
        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
    }

    // 导出当前表（内置或自定义）：列定义写在文件头的注释里，界面上不再重复说明
    val exporter = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val ok = BandChart.exportCsv(ctx, uri)
        Toast.makeText(
            ctx,
            if (ok) tr("已导出 {n} 段", "n" to BandChart.load(ctx).size) else tr("导出失败"),
            Toast.LENGTH_SHORT
        ).show()
    }

    PanelSection(tr("频率刻度")) {
        Text(tr("当前频段表：{label}", "label" to label), style = t.body, color = c.textPrimary)
        Spacer(Modifier.height(4.dp))
        Text(
            tr("刻度条下方色带为频段标注；拖动刻度条平移频谱。"),
            style = t.hint,
            color = c.textHint
        )
        Spacer(Modifier.height(8.dp))
        // 三个动作在窄抽屉里可能放不下，整行可横向滑动而不是压窄按钮
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.horizontalScroll(rememberScrollState())
        ) {
            TextButton(onClick = {
                runCatching { picker.launch(arrayOf("text/*", "text/csv", "application/csv", "*/*")) }
                    .onFailure { Toast.makeText(ctx, tr("打不开文件选择器"), Toast.LENGTH_SHORT).show() }
            }) { Text(tr("导入 CSV")) }
            TextButton(onClick = {
                runCatching { exporter.launch("bandplan.csv") }
                    .onFailure { Toast.makeText(ctx, tr("打不开保存对话框"), Toast.LENGTH_SHORT).show() }
            }) { Text(tr("导出 CSV")) }
            if (custom) {
                TextButton(onClick = {
                    BandChart.resetToBuiltin(ctx)
                    label = BandChart.sourceLabel(ctx)
                    custom = false
                    onBandsReload()
                    Toast.makeText(ctx, tr("已恢复内置频段表"), Toast.LENGTH_SHORT).show()
                }) { Text(tr("恢复内置")) }
            }
        }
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

    PanelSection(tr("设备")) {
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
                    ConnectionState.Connected -> tr("已连接 · {name}", "name" to state.source.kind.displayName)
                    ConnectionState.Connecting -> tr("正在打开设备…")
                    ConnectionState.Scanning -> tr("正在查找设备…")
                    ConnectionState.Error -> errorText(state.connectionError)
                    ConnectionState.Disconnected -> tr("未连接")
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
                when {
                    state.source.kind.fullDuplexTx -> tr("全双工：发射期间接收继续")
                    state.source.kind.canTransmit -> tr("半双工：发射期间接收暂停")
                    else -> tr("仅接收设备：发射功能不可用")
                },
                style = t.hint,
                color = c.textHint
            )
            Spacer(Modifier.height(10.dp))
            OutlineAction(tr("断开设备"), c.danger) { controller.disconnect() }
        } else {
            val devices = state.devices
            if (devices.isEmpty()) {
                Text(
                    tr("未检测到设备。支持 HackRF、RSP1（含复刻版）、RTL-SDR、PlutoSDR；") +
                        tr("接入后重新扫描。"),
                    style = t.hint,
                    color = c.textHint
                )
                Spacer(Modifier.height(10.dp))
                OutlineAction(tr("重新扫描"), c.accentPrimary) { controller.refreshDevices() }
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
                OutlineAction(tr("连接 {name}", "name" to chosen.kind.displayName), c.accentPrimary) { controller.connect() }
            }
        }

        if (state.connection == ConnectionState.Error) {
            Spacer(Modifier.height(6.dp))
            Text(
                if (state.connectionError == ConnectionError.SourceStartFailed) {
                    // 实测：驱动层报 errno=71 (EPROTO)——设备没有生效的 USB 配置，
                    // 这是上一次异常退出（拔线/崩溃）留下的状态，APP 内无法复位。
                    tr("设备已复位（USB 配置失效）。重新连接即可恢复；") +
                        tr("仍失败时拔插一次，反复出现则检查 OTG 供电与线材。")
                } else {
                    tr("检查 OTG 供电与 USB 权限；设备被占用时关闭其它 SDR 应用。")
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
            if (device.kind.canTransmit) tr("收发") else tr("只收"),
            color = if (device.kind.canTransmit) c.success else c.textTertiary,
            style = t.hint
        )
    }
}

private fun errorText(err: ConnectionError?): String = when (err) {
    ConnectionError.UsbPermissionDenied -> tr("USB 权限被拒绝")
    ConnectionError.NoDevice -> tr("没有找到 SDR 设备")
    ConnectionError.DeviceBusy -> tr("设备被占用")
    ConnectionError.SourceStartFailed -> tr("设备没有数据（起流失败）")
    ConnectionError.AudioFailure -> tr("音频输出失败")
    ConnectionError.NativeMissing -> tr("原生库未加载（APK 不完整）")
    ConnectionError.Unknown -> tr("打开失败")
    null -> tr("未连接")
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
    // 档位标签长短不一（1.536M / 2.4M / 3.2M / 10M）。按容器宽度均分会把最长的
    // 压成 `1.…`——截断比"多滑一下"糟得多。这里 chip 按内容取宽，整行横向滚动，
    // 与「模拟带宽」「抽取」保持同一种交互。
    ChipScrollRow(
        options = rates,
        current = current,
        labelOf = { FreqFormat.sampleRate(it).replace(" MS/s", "M") },
        enabled = enabled,
        onSelect = onSelect
    )
}

/**
 * 选项较多、标签又不宜压缩时用的横向滚动 chip 行。
 *
 * 与 [ChipRow] 的分工：ChipRow 是"一条刻度尺"（等宽、不滚动），适合 4–6 档且标签很短；
 * 这里用于放不下的情况——等宽会把 `1.75M` 压成 `1.7…`，不滚动则整块被面板边缘裁掉。
 * 滚动保持单一序列，也不丢字。
 */
@Composable
internal fun <T> ChipScrollRow(
    options: List<T>,
    current: T,
    labelOf: (T) -> String,
    enabled: Boolean = true,
    hint: String? = null,
    onSelect: (T) -> Unit
) {
    val scroll = rememberScrollState()
    val density = LocalDensity.current
    // 选中项可能在屏幕外（FFT 的 65536 就是最后一个）。只在状态里选中而滚动位置不动时，
    // 右边缘只露出一个 "6"，看起来像标签被截断。
    // 每次选中变化按等宽档位粗略估算位置并滚过去；超出范围由 ScrollState 自己夹紧。
    LaunchedEffect(current, options.size) {
        val index = options.indexOf(current)
        if (index >= 0) {
            val stepPx = with(density) { 82.dp.toPx() }
            scroll.animateScrollTo((index * stepPx - stepPx).toInt().coerceAtLeast(0))
        }
    }
    Column {
        Row(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(scroll)
        ) {
            options.forEach { o ->
                Chip(label = labelOf(o), active = o == current, enabled = enabled) { onSelect(o) }
            }
        }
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
@OptIn(ExperimentalLayoutApi::class)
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
        // FlowRow：长语言（德/俄/泰…）下选项总宽超过屏幕时自动折行，
        // 而不是被 Row 直接裁掉导致后半截无法阅读。
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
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
            // 空字符串＝这一行不需要说明，不占高度。
            if (subtitle.isNotBlank()) {
                Text(subtitle, style = SdrTheme.type.hint, color = c.textHint)
            }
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

/**
 * 网页控制的登录鉴权设置。
 *
 * 密码**明文显示**：这是设备本地的局域网口令，忘了密码时打开这一页就能看到；
 * 能看到设置页的人已经解锁了设备，遮成圆点只剩"自己也看不见"的坏处。
 *
 * 用户名与密码都填才启用；任一留空 = 不加密（对话框里会直说"未加密"）。
 */
@Composable
private fun WebAuthDialog(
    initialUser: String,
    initialPass: String,
    onSave: (String, String) -> Unit,
    onDismiss: () -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    var user by remember { mutableStateOf(initialUser) }
    var pass by remember { mutableStateOf(initialPass) }
    val secured = initialUser.isNotEmpty() && initialPass.isNotEmpty()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("登录鉴权设置")) },
        text = {
            Column {
                Text(
                    if (secured) tr("当前已启用登录。密码以明文保存在本机，下面可以直接查看。")
                    else tr("当前未加密：同一局域网内任何人都能打开网页并控制这台设备，建议设置用户名和密码。"),
                    style = t.hint,
                    color = if (secured) c.textHint else c.accentPrimary
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = user,
                    onValueChange = { user = it.replace("\n", "").replace("\r", "").take(32) },
                    singleLine = true,
                    label = { Text(tr("用户名")) }
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = pass,
                    onValueChange = { pass = it.replace("\n", "").replace("\r", "").take(64) },
                    singleLine = true,
                    label = { Text(tr("密码（明文显示，留空 = 不加密）")) }
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    tr("两个都填才会要求登录。清空任意一项并保存即关闭鉴权。"),
                    style = t.caption,
                    color = c.textTertiary
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(user.trim(), pass) }) {
                Text(tr("保存"), color = c.accentPrimary)
            }
        },
        dismissButton = {
            TextButton(onClick = {
                user = ""
                pass = ""
                onSave("", "")
            }) { Text(tr("关闭鉴权"), color = c.textSecondary) }
        }
    )
}

/**
 * 语言单选弹窗：第一项为「跟随系统」（按当前语言显示），其后各语言始终用母语名。
 * 选中立即生效并关闭，切换只触发重组、不重建 Activity。
 */
/**
 * 地图瓦片缓存管理：显示当前磁盘占用与张数，支持一键清除。
 * 占用统计与清除都放在 IO 线程，避免大量文件遍历阻塞抽屉滚动。
 */
@Composable
private fun MapCacheSection() {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var stats by remember { mutableStateOf<Pair<Long, Int>?>(null) }
    var clearing by remember { mutableStateOf(false) }

    LaunchedEffect(refresh) {
        stats = withContext(Dispatchers.IO) {
            runCatching { MapRuntime.tileCacheStats(ctx) }.getOrDefault(0L to 0)
        }
    }

    PanelSection(tr("地图缓存")) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                stats?.let {
                    tr(
                        "已缓存 {n} 张瓦片 · {size}",
                        "n" to it.second,
                        "size" to formatCacheSize(it.first)
                    )
                } ?: tr("读取中…"),
                style = t.body,
                color = c.textPrimary,
                modifier = Modifier.weight(1f)
            )
        }
        TextButton(
            enabled = !clearing && (stats?.second ?: 0) > 0,
            onClick = {
                clearing = true
                scope.launch {
                    withContext(Dispatchers.IO) {
                        runCatching { MapRuntime.clearTileCache(ctx) }
                    }
                    stats = 0L to 0
                    refresh++
                    clearing = false
                    Toast.makeText(ctx, tr("地图缓存已清除"), Toast.LENGTH_SHORT).show()
                }
            },
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
        ) {
            Text(
                tr("清除地图缓存"),
                style = t.label,
                color = if ((stats?.second ?: 0) > 0) c.accentPrimary else c.textTertiary
            )
        }
    }
}

private fun formatCacheSize(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "%.2f GB".format(bytes / (1L shl 30).toDouble())
    bytes >= 1L shl 20 -> "%.1f MB".format(bytes / (1L shl 20).toDouble())
    bytes >= 1L shl 10 -> "%.1f KB".format(bytes / (1L shl 10).toDouble())
    else -> "$bytes B"
}

@Composable
private fun LanguagePickerDialog(
    current: AppLanguage,
    onDismiss: () -> Unit,
    onPick: (AppLanguage) -> Unit
) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = c.bgSurface,
        title = { Text(tr("语言"), style = t.title, color = c.textPrimary) },
        text = {
            val scroll = rememberScrollState()
            var viewportPx by remember { mutableIntStateOf(0) }
            var selectedTop by remember { mutableStateOf(-1f) }
            var selectedHeight by remember { mutableStateOf(0) }
            // 弹窗打开后把当前语言滚动到可视区域中央；只在首次布局/数据就绪时执行一次
            LaunchedEffect(scroll.maxValue, selectedTop, viewportPx) {
                val top = selectedTop
                if (scroll.maxValue <= 0 || top < 0f || viewportPx <= 0) return@LaunchedEffect
                val target = ((top + selectedHeight / 2f) - viewportPx / 2f)
                    .toInt()
                    .coerceIn(0, scroll.maxValue)
                scroll.scrollTo(target)
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .onSizeChanged { viewportPx = it.height }
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(scroll)
                        .padding(end = 12.dp)
                ) {
                    AppLanguage.entries.forEach { lang ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .onGloballyPositioned { coords ->
                                    if (lang == current) {
                                        selectedTop = coords.positionInParent().y
                                        selectedHeight = coords.size.height
                                    }
                                }
                                .clickable { onPick(lang) }
                                .padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = lang == current,
                                onClick = { onPick(lang) },
                                colors = RadioButtonDefaults.colors(
                                    selectedColor = c.accentPrimary,
                                    unselectedColor = c.textTertiary
                                )
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                lang.displayLabel,
                                style = t.body,
                                color = if (lang == current) c.accentPrimary else c.textPrimary
                            )
                        }
                    }
                }
                // 上下渐隐：还有内容的一侧露出渐隐带，提示可继续滚动
                if (scroll.value > 0) {
                    Box(
                        Modifier
                            .align(Alignment.TopCenter)
                            .fillMaxWidth()
                            .height(22.dp)
                            .background(
                                Brush.verticalGradient(
                                    listOf(c.bgSurface, c.bgSurface.copy(alpha = 0f))
                                )
                            )
                    )
                }
                if (scroll.value < scroll.maxValue) {
                    Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(22.dp)
                            .background(
                                Brush.verticalGradient(
                                    listOf(c.bgSurface.copy(alpha = 0f), c.bgSurface)
                                )
                            )
                    )
                }
                // 常显滚动条：轨道 + 按比例定位的滑块，让用户一眼看出还有更多语言
                if (scroll.maxValue > 0) {
                    Canvas(
                        modifier = Modifier
                            .matchParentSize()
                            .padding(horizontal = 3.dp, vertical = 2.dp)
                    ) {
                        val trackW = 3.dp.toPx()
                        val thumbW = 4.dp.toPx()
                        val viewport = size.height
                        val total = viewport + scroll.maxValue
                        val thumbH = (viewport * viewport / total).coerceAtLeast(28.dp.toPx())
                        drawRoundRect(
                            color = c.borderSubtle.copy(alpha = 0.55f),
                            topLeft = Offset(size.width - trackW, 0f),
                            size = Size(trackW, viewport),
                            cornerRadius = CornerRadius(trackW / 2f)
                        )
                        val frac = (scroll.value.toFloat() / scroll.maxValue).coerceIn(0f, 1f)
                        drawRoundRect(
                            color = c.textTertiary.copy(alpha = 0.8f),
                            topLeft = Offset(size.width - thumbW, (viewport - thumbH) * frac),
                            size = Size(thumbW, thumbH),
                            cornerRadius = CornerRadius(thumbW / 2f)
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(tr("取消"), color = c.textSecondary)
            }
        }
    )
}
