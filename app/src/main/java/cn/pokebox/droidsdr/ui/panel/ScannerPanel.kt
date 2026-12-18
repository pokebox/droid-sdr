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
import cn.pokebox.droidsdr.core.i18n.tr

/**
 * 扫描器。
 *
 * 参数：Start/Stop/Interval/Passband Ratio/Tuning Time/Linger Time/Level，
 * 外加状态显示（Idle / Scanning / Receiving / Tuning）。
 *
 * 约束：**只在可见跨度内扫**。电平取自 FFT 数据，可见带外根本没有数据；
 * 所以区间在一开始就夹进视图，并在 UI 上写明。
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
    PanelSection(tr("扫描器")) {
        val status = when {
            !scan.running -> tr("空闲")
            scan.tuning -> tr("调谐中 · {freq}", "freq" to FreqFormat.compact(scan.currentHz, 4))
            scan.receiving -> tr("停留 · {freq}（已命中 {n} 次）", "freq" to FreqFormat.compact(scan.currentHz, 4), "n" to scan.hits)
            else -> tr("扫描中 · {freq}", "freq" to FreqFormat.compact(scan.currentHz, 4))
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
            tr("仅在当前可见跨度内扫描。") +
                tr("命中后停留；电平低于门限超过停留时间后继续。"),
            style = t.hint,
            color = c.textHint
        )

        Spacer(Modifier.height(8.dp))
        val s0 = if (sc.startHz in vStart..vEnd) sc.startHz else vStart
        val e0 = if (sc.endHz in vStart..vEnd) sc.endHz else vEnd
        ValueSlider(
            title = tr("起始"),
            value = s0.toFloat(),
            range = vStart.toFloat()..vEnd.toFloat(),
            step = 100_000f,
            label = FreqFormat.compact(s0, 4),
            enabled = !scan.running,
            disabledHint = tr("扫描中不可修改"),
            onChange = { controller.setScanStart(it.toLong()) }
        )
        Spacer(Modifier.height(12.dp))
        ValueSlider(
            title = tr("结束"),
            value = e0.toFloat(),
            range = vStart.toFloat()..vEnd.toFloat(),
            step = 100_000f,
            label = FreqFormat.compact(e0, 4),
            enabled = !scan.running,
            disabledHint = tr("扫描中不可修改"),
            onChange = { controller.setScanEnd(it.toLong()) }
        )

        Spacer(Modifier.height(8.dp))
        Text(tr("步进"), style = t.controlLabel, color = c.textPrimary)
        ChipScrollRow(
            options = SCAN_STEPS,
            current = sc.stepHz,
            labelOf = { stepLabel(it) },
            enabled = !scan.running
        ) { controller.setScanStep(it) }

        Spacer(Modifier.height(8.dp))
        ValueSlider(
            title = tr("通带比"),
            value = sc.passbandPercent.toFloat(),
            range = 1f..100f,
            step = 1f,
            label = "${sc.passbandPercent} %",
            hint = tr("电平测量取通道带宽 × 该比例"),
            onChange = { controller.setScanPassband(it.toInt()) }
        )
        Spacer(Modifier.height(12.dp))
        ValueSlider(
            title = tr("调谐等待"),
            value = sc.tuningMs.toFloat(),
            range = 100f..3_000f,
            step = 50f,
            label = "${sc.tuningMs} ms",
            hint = tr("改频后等待再测量的时间"),
            onChange = { controller.setScanTuning(it.toInt()) }
        )
        Spacer(Modifier.height(12.dp))
        ValueSlider(
            title = tr("停留"),
            value = sc.lingerMs.toFloat(),
            range = 100f..10_000f,
            step = 100f,
            label = "${sc.lingerMs} ms",
            hint = tr("信号消失后保持停留的时间"),
            onChange = { controller.setScanLinger(it.toInt()) }
        )
        Spacer(Modifier.height(12.dp))
        ValueSlider(
            title = tr("门限"),
            value = sc.levelDb,
            range = -150f..0f,
            step = 1f,
            label = "${sc.levelDb.toInt()} dBFS",
            hint = tr("绝对电平（非信噪比）；高于底噪 6–10 dB 即可"),
            onChange = { controller.setScanLevel(it) }
        )

        Spacer(Modifier.height(10.dp))
        if (scan.running) {
            OutlineAction(tr("停止扫描"), c.danger) { controller.stopScan() }
        } else {
            OutlineAction(tr("开始扫描"), c.accentPrimary) { controller.startScan() }
        }
        if (!connected) {
            Text(tr("未连接，扫描不可用"), style = t.hint, color = c.textHint)
        }
    }
    }
}
