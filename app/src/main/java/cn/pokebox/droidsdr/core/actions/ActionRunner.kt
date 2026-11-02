package cn.pokebox.droidsdr.core.actions

import cn.pokebox.droidsdr.core.DemodMode
import cn.pokebox.droidsdr.core.STEP_STEPS_HZ
import cn.pokebox.droidsdr.core.SdrController
import cn.pokebox.droidsdr.core.VfoState
import kotlin.math.abs

/**
 * 把 [ActionCatalog] 里的动作 id 变成对 [SdrController] 的实际操作。
 *
 * 输入层只管"按了什么、推了多少"，所有幅度、方向、边界的决定都在这里，
 * 这样蓝牙键、键盘、摇杆对同一动作表现一致。
 *
 * 方向约定：正值 = 频率升高 / 视图右移 / 放大量增大。
 */
class ActionRunner(private val c: SdrController) {

    private fun vfo(): VfoState? = c.uiState.value.selectedVfo

    /**
     * 按键类：一次触发。
     *
     * 幅度与方向**只由绑定里的数值决定**：正值 = 频率升高 / 视图右移，
     * 负值反之。这里不再乘任何 sign——两处各取一次反是方向错乱的最常见来源。
     *
     * @param hold true 时取长按幅度，false 取短按幅度
     */
    fun trigger(actionId: String, b: InputBinding, hold: Boolean = false) {
        val v = if (hold && b.hold != 0f) b.hold else b.tap

        when (actionId) {
            "tune.step" -> {
                val vf = vfo() ?: return
                val n = if (b.step == 0) 1 else b.step
                val signed = if (v < 0f) -n else n
                c.stepVfo(vf.id, vf.stepHz * signed)
            }

            "tune.pan" -> {
                val vf = vfo() ?: return
                if (v == 0f) return
                c.tuneVfoByFraction(vf.id, v)
                c.endTuneGesture()
            }

            // panByFraction 内部是"视图中心 -= span*fraction"，取反后正值才是向右
            "view.pan" -> if (v != 0f) c.panByFraction(-v)

            // 缩放因子直接用绑定值：1.5 = 放大 1.5 倍，0.67 = 缩小
            "view.zoom" -> {
                val anchor = vfo()?.freqHz ?: c.uiState.value.view.centerHz
                val f = if (v > 0f) v else 1.5f
                c.zoomBy(f, anchor)
            }

            "view.reset" -> c.resetZoom()

            "channel.freq" -> {
                val vf = vfo() ?: return
                if (v == 0f) return
                c.tuneVfoByFraction(vf.id, v)
                c.endTuneGesture()
            }

            "channel.bw" -> {
                val vf = vfo() ?: return
                val f = if (v < 0f) 1f / 1.5f else 1.5f
                val target = (vf.bandwidthHz * f).toInt().coerceIn(vf.mode.minBw, vf.mode.maxBw)
                if (target != vf.bandwidthHz) c.setVfoBandwidth(vf.id, target)
            }

            "channel.mode.cycle" -> {
                val vf = vfo() ?: return
                val modes = DemodMode.entries
                val next = modes[(modes.indexOf(vf.mode) + 1) % modes.size]
                c.setVfoMode(vf.id, next)
            }

            "channel.step.cycle" -> {
                val vf = vfo() ?: return
                val i = STEP_STEPS_HZ.indexOf(vf.stepHz)
                val next = STEP_STEPS_HZ[(i + 1).mod(STEP_STEPS_HZ.size)]
                c.setVfoStep(vf.id, next)
            }

            "channel.next", "channel.prev" -> {
                val st = c.uiState.value
                if (st.vfos.size < 2) return
                val i = st.vfos.indexOfFirst { it.id == st.selectedVfoId }.coerceAtLeast(0)
                val n = st.vfos.size
                val step = if (actionId == "channel.next") 1 else n - 1
                c.selectVfo(st.vfos[(i + step) % n].id)
            }

            "channel.mute.toggle" -> {
                val vf = vfo() ?: return
                c.setVfoMuted(vf.id, !vf.muted)
            }

            "audio.volume.up", "audio.volume.down" -> {
                val vf = vfo() ?: return
                val d = if (actionId == "audio.volume.up") 0.05f else -0.05f
                c.setVfoVolume(vf.id, (vf.volume + d).coerceIn(0f, 1f))
            }

            "rec.audio.toggle" -> c.toggleChannelRecording()

            "mode.scanner.toggle" -> {
                if (c.uiState.value.scan.running) c.stopScan() else c.startScan()
            }

            "mode.adsb.toggle" -> c.setAdsbEnabled(!c.uiState.value.adsbMode)

            "tune.band.next", "tune.band.prev" -> {
                val vf = vfo() ?: return
                val band = nextBand(vf.freqHz, actionId == "tune.band.next") ?: return
                c.setVfoFreq(vf.id, band)
            }

            else -> Unit
        }
    }

    /**
     * 摇杆类：连续调用，[dtMs] 为距上次调用时间。
     *
     * 只有声明了 `analog` 的动作进这里；[v] 已由 [InputBinding.shape] 整形到 -1..1。
     */
    fun analog(actionId: String, b: InputBinding, v: Float, dtMs: Long) {
        if (v == 0f) return
        val dt = (dtMs.coerceIn(1, 100)) / 1000f

        when (actionId) {
            "tune.pan", "channel.freq" -> {
                val vf = vfo() ?: return
                // maxRate 表示"满偏时每秒平移多少个屏宽"
                val ratio = v * b.maxRate * dt * if (b.invert) -1f else 1f
                if (abs(ratio) < 0.0005f) return
                c.tuneVfoByFraction(vf.id, ratio)
            }

            "view.pan" -> {
                val ratio = v * b.maxRate * dt * if (b.invert) -1f else 1f
                if (abs(ratio) < 0.0005f) return
                c.panByFraction(-ratio)
            }

            "view.zoom" -> {
                // 每帧缩放因子接近 1，避免视觉跳变；满偏一秒约 3 倍
                val f = 1f + v * 1.5f * dt
                if (abs(f - 1f) < 0.002f) return
                val anchor = vfo()?.freqHz ?: c.uiState.value.view.centerHz
                c.zoomBy(if (b.invert) 1f / f else f, anchor)
            }

            "channel.bw" -> {
                val vf = vfo() ?: return
                val f = 1f + v * 1.5f * dt
                if (abs(f - 1f) < 0.002f) return
                val target = (vf.bandwidthHz * f).toInt().coerceIn(vf.mode.minBw, vf.mode.maxBw)
                if (target != vf.bandwidthHz) c.setVfoBandwidth(vf.id, target)
            }

            "tune.step" -> {
                // 步进类摇杆按"累积到一格才动"处理，避免每帧都跳
                accum += v * b.maxRate * dt
                val steps = accum.toInt()
                if (steps == 0) return
                accum -= steps
                val vf = vfo() ?: return
                c.stepVfo(vf.id, vf.stepHz * steps)
            }

            "audio.volume.up", "audio.volume.down" -> {
                val vf = vfo() ?: return
                c.setVfoVolume(vf.id, (vf.volume + v * 0.5f * dt).coerceIn(0f, 1f))
            }
        }
    }

    /** 步进动作的累积量（摇杆半格时不丢）。 */
    private var accum = 0f

    /** 跳到相邻频段的中心频率。 */
    private fun nextBand(hz: Long, forward: Boolean): Long? {
        val bands = cn.pokebox.droidsdr.core.BandPlan.bands()
        if (bands.isEmpty()) return null
        val idx = bands.indexOfFirst { hz >= it.startHz && hz < it.endHz }
        val target = when {
            idx < 0 -> bands.firstOrNull { if (forward) it.startHz > hz else it.endHz < hz }
            else -> bands[(idx + if (forward) 1 else bands.size - 1) % bands.size]
        } ?: return null
        return (target.startHz + target.endHz) / 2
    }
}
