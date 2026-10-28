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
import cn.pokebox.droidsdr.core.ConnectionState
import cn.pokebox.droidsdr.core.SCAN_STEPS
import cn.pokebox.droidsdr.core.FreqFormat
import cn.pokebox.droidsdr.core.SdrController
import cn.pokebox.droidsdr.core.SdrUiState
import cn.pokebox.droidsdr.core.stepLabel
import cn.pokebox.droidsdr.ui.drawer.ChipRow
import cn.pokebox.droidsdr.ui.drawer.ChipScrollRow
import cn.pokebox.droidsdr.ui.drawer.OutlineAction
import cn.pokebox.droidsdr.ui.theme.SdrTheme

/**
 * 扫描器。
 *
 * 逐项对应上游 `misc_modules/scanner`：Start/Stop/Interval/Passband Ratio/Tuning Time/
 * Linger Time/Level，外加状态显示（Idle / Scanning / Receiving / Tuning）。
 *
 * 与上游同样的约束：**只在可见跨度内扫**。上游是从 waterfall 的 FFT 里取数据，
 * 可见带外根本没有数据；这里也在一开始就把区间夹进视图，并在 UI 上写明。
 */
@Composable
fun ScannerPanel(state: SdrUiState, controller: SdrController, modifier: Modifier = Modifier) {
    val c = SdrTheme.colors
    val t = SdrTheme.type
    val scan = state.scan
    val sc = state.scanner
    val connected = state.connection == ConnectionState.Connected
    val vStart = state.view.startHz
    val vEnd = state.view.endHz

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
    PanelSection("扫描器") {
        val status = when {
            !scan.running -> "空闲"
            scan.tuning -> "调谐中 · ${FreqFormat.compact(scan.currentHz, 4)}"
            scan.receiving -> "停留 · ${FreqFormat.compact(scan.currentHz, 4)}（已命中 ${scan.hits} 次）"
            else -> "扫描中 · ${FreqFormat.compact(scan.currentHz, 4)}"
        }
        Text(
            status,
            style = t.controlValue,
            color = when {
                !scan.running -> c.textSecondary
                scan.receiving -> c.success
                else -> c.accentPrimary
            }
        )
        Text(
            "只在当前可见跨度内扫描（上游也是从可见频谱取数据）。" +
                "扫到信号就停下，电平跌破门限超过「停留」时间才继续。",
            style = t.hint,
            color = c.textHint
        )

        Spacer(Modifier.height(8.dp))
        val s0 = if (sc.startHz in vStart..vEnd) sc.startHz else vStart
        val e0 = if (sc.endHz in vStart..vEnd) sc.endHz else vEnd
        ValueSlider(
            title = "起始",
            value = s0.toFloat(),
            range = vStart.toFloat()..vEnd.toFloat(),
            step = 100_000f,
            label = FreqFormat.compact(s0, 4),
            enabled = !scan.running,
            disabledHint = "扫描中不能改",
            onChange = { controller.setScanStart(it.toLong()) }
        )
        Spacer(Modifier.height(12.dp))
        ValueSlider(
            title = "结束",
            value = e0.toFloat(),
            range = vStart.toFloat()..vEnd.toFloat(),
            step = 100_000f,
            label = FreqFormat.compact(e0, 4),
            enabled = !scan.running,
            disabledHint = "扫描中不能改",
            onChange = { controller.setScanEnd(it.toLong()) }
        )

        Spacer(Modifier.height(8.dp))
        Text("步进", style = t.controlLabel, color = c.textPrimary)
        ChipScrollRow(
            options = SCAN_STEPS,
            current = sc.stepHz,
            labelOf = { stepLabel(it) },
            enabled = !scan.running
        ) { controller.setScanStep(it) }

        Spacer(Modifier.height(8.dp))
        ValueSlider(
            title = "通带比",
            value = sc.passbandPercent.toFloat(),
            range = 1f..100f,
            step = 1f,
            label = "${sc.passbandPercent} %",
            hint = "测电平时取「通道带宽 × 这个百分比」",
            onChange = { controller.setScanPassband(it.toInt()) }
        )
        Spacer(Modifier.height(12.dp))
        ValueSlider(
            title = "调谐等待",
            value = sc.tuningMs.toFloat(),
            range = 100f..3_000f,
            step = 50f,
            label = "${sc.tuningMs} ms",
            hint = "改频后等多久再测",
            onChange = { controller.setScanTuning(it.toInt()) }
        )
        Spacer(Modifier.height(12.dp))
        ValueSlider(
            title = "停留",
            value = sc.lingerMs.toFloat(),
            range = 100f..10_000f,
            step = 100f,
            label = "${sc.lingerMs} ms",
            hint = "信号消失后还停多久",
            onChange = { controller.setScanLinger(it.toInt()) }
        )
        Spacer(Modifier.height(12.dp))
        ValueSlider(
            title = "门限",
            value = sc.levelDb,
            range = -150f..0f,
            step = 1f,
            label = "${sc.levelDb.toInt()} dBFS",
            hint = "绝对电平，不是信噪比；比噪声底高 6–10 dB 一般够用",
            onChange = { controller.setScanLevel(it) }
        )

        Spacer(Modifier.height(10.dp))
        if (scan.running) {
            OutlineAction("停止扫描", c.danger) { controller.stopScan() }
        } else {
            OutlineAction("开始扫描", c.accentPrimary) { controller.startScan() }
        }
        if (!connected) {
            Text("未连接，开始扫描不会生效", style = t.hint, color = c.textHint)
        }
    }
    }
}
