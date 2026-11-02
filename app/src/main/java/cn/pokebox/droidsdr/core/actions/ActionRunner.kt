package cn.pokebox.droidsdr.core.actions

import cn.pokebox.droidsdr.core.DemodMode
import cn.pokebox.droidsdr.core.STEP_STEPS_HZ
import cn.pokebox.droidsdr.core.SdrController
import cn.pokebox.droidsdr.core.VfoState
import kotlin.math.abs

/**
 * 把 [ActionCatalog] 里的动作 id 变成对 [SdrController] 的实际操作。
 *
 * 两个约定：
 * 1. **方向由动作 id 决定**（`.left`/`.right`/`.in`/`.out`），绑定里的数值只表示幅度，
 *    一律取绝对值。同一个动作无论绑在按键还是摇杆上都只有一个方向。
 * 2. 摇杆的 + / − 是两个不同输入（`AXIS_12+` / `AXIS_12-`），各自独立绑定，
 *    因此一个轴可以同时承担"左推右移、右推左移"两套操作。
 */
class ActionRunner(private val c: SdrController) {

    private fun vfo(): VfoState? = c.uiState.value.selectedVfo

    /** 按键类：一次触发。[hold] 决定取长按幅度还是短按幅度。 */
    fun trigger(actionId: String, b: InputBinding, hold: Boolean = false) {
        val raw = if (hold && b.hold != 0f) b.hold else b.tap
        val mag = abs(raw).takeIf { it > 0f } ?: DEFAULT_RATIO
        val step = abs(b.step).coerceAtLeast(1)

        when (actionId) {
            "tune.step.next" -> vfo()?.let { c.stepVfo(it.id, it.stepHz * step) }
            "tune.step.prev" -> vfo()?.let { c.stepVfo(it.id, -it.stepHz * step) }

            "tune.band.next" -> vfo()?.let { vf ->
                nextBand(vf.freqHz, forward = true)?.let { c.setVfoFreq(vf.id, it) }
            }
            "tune.band.prev" -> vfo()?.let { vf ->
                nextBand(vf.freqHz, forward = false)?.let { c.setVfoFreq(vf.id, it) }
            }

            // panByFraction 内部是"中心 -= span*f"：正值向左，所以右移取负
            "view.pan.left" -> c.panByFraction(mag)
            "view.pan.right" -> c.panByFraction(-mag)

            "view.zoom.in" -> c.zoomBy(1f + mag * 0.5f, anchor())
            "view.zoom.out" -> c.zoomBy(1f / (1f + mag * 0.5f), anchor())
            "view.reset" -> c.resetZoom()

            "channel.freq.left" -> tune(-mag)
            "channel.freq.right" -> tune(mag)

            "channel.bw.up" -> scaleBw(1.5f)
            "channel.bw.down" -> scaleBw(1f / 1.5f)

            "channel.mode.cycle" -> vfo()?.let { vf ->
                val modes = DemodMode.entries
                c.setVfoMode(vf.id, modes[(modes.indexOf(vf.mode) + 1) % modes.size])
            }

            "channel.step.cycle" -> vfo()?.let { vf ->
                val i = STEP_STEPS_HZ.indexOf(vf.stepHz)
                c.setVfoStep(vf.id, STEP_STEPS_HZ[(i + 1).mod(STEP_STEPS_HZ.size)])
            }

            "channel.next", "channel.prev" -> {
                val st = c.uiState.value
                if (st.vfos.size < 2) return
                val i = st.vfos.indexOfFirst { it.id == st.selectedVfoId }.coerceAtLeast(0)
                val n = st.vfos.size
                val d = if (actionId == "channel.next") 1 else n - 1
                c.selectVfo(st.vfos[(i + d) % n].id)
            }

            "channel.mute.toggle" -> vfo()?.let { c.setVfoMuted(it.id, !it.muted) }

            "audio.volume.up" -> vfo()?.let { c.setVfoVolume(it.id, (it.volume + 0.05f).coerceIn(0f, 1f)) }
            "audio.volume.down" -> vfo()?.let { c.setVfoVolume(it.id, (it.volume - 0.05f).coerceIn(0f, 1f)) }

            "rec.audio.toggle" -> c.toggleChannelRecording()

            "mode.scanner.toggle" -> if (c.uiState.value.scan.running) c.stopScan() else c.startScan()
            "mode.adsb.toggle" -> c.setAdsbEnabled(!c.uiState.value.adsbMode)
        }
    }

    /**
     * 摇杆类：连续调用，[dtMs] 为距上次调用的时间。
     *
     * [magnitude] 是整形成 0..1 的幅度，**不带方向**——方向来自 [actionId]。
     */
    fun analog(actionId: String, b: InputBinding, magnitude: Float, dtMs: Long) {
        if (magnitude <= 0f) return
        val dt = (dtMs.coerceIn(1, 100)) / 1000f
        // maxRate = 满偏时每秒移动多少个屏宽
        val ratio = magnitude * b.maxRate * dt
        if (ratio <= 0f) return

        when (actionId) {
            "view.pan.left" -> c.panByFraction(ratio)
            "view.pan.right" -> c.panByFraction(-ratio)

            "channel.freq.left" -> tune(-ratio)
            "channel.freq.right" -> tune(ratio)

            "view.zoom.in" -> c.zoomBy(1f + magnitude * 1.5f * dt, anchor())
            "view.zoom.out" -> c.zoomBy(1f / (1f + magnitude * 1.5f * dt), anchor())

            "channel.bw.up" -> scaleBw(1f + magnitude * 1.5f * dt)
            "channel.bw.down" -> scaleBw(1f / (1f + magnitude * 1.5f * dt))

            "tune.step.next", "tune.step.prev" -> {
                // 步进类按"累积满一格才动"，避免每帧都跳
                accum += ratio
                val steps = accum.toInt()
                if (steps == 0) return
                accum -= steps
                val dir = if (actionId == "tune.step.next") 1 else -1
                vfo()?.let { c.stepVfo(it.id, it.stepHz * steps * dir) }
            }

            "audio.volume.up" ->
                vfo()?.let { c.setVfoVolume(it.id, (it.volume + magnitude * 0.5f * dt).coerceIn(0f, 1f)) }
            "audio.volume.down" ->
                vfo()?.let { c.setVfoVolume(it.id, (it.volume - magnitude * 0.5f * dt).coerceIn(0f, 1f)) }
        }
    }

    private fun tune(fraction: Float) {
        val vf = vfo() ?: return
        c.tuneVfoByFraction(vf.id, fraction)
    }

    private fun scaleBw(factor: Float) {
        val vf = vfo() ?: return
        val target = (vf.bandwidthHz * factor).toInt().coerceIn(vf.mode.minBw, vf.mode.maxBw)
        if (target != vf.bandwidthHz) c.setVfoBandwidth(vf.id, target)
    }

    private fun anchor(): Long = vfo()?.freqHz ?: c.uiState.value.view.centerHz

    /** 步进动作的累积量（摇杆半格不丢）。 */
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

    companion object {
        /** 按键未配置幅度时的默认值：屏宽的 15%。 */
        private const val DEFAULT_RATIO = 0.15f
    }
}
