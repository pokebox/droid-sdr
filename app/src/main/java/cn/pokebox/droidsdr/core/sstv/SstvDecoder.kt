package cn.pokebox.droidsdr.core.sstv

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

/**
 * 音频 → 图像（SSTV 接收）。流式，来多少样本吃多少。
 *
 * 解调链（与 xdsopl/robot36 的 DDC+FMD 同路，但换成浮点标量实现）：
 *
 *   x[n] ──×──► I/Q 混频到 1900 Hz ──► 4 级 EMA 低通(800 Hz) ──► 相位差分 ──► 瞬时频率
 *
 * 为什么用"混频 + 低通 + 相位差分"而不是过零检测：过零点在有噪声时会多出/漏掉，
 * 一个像素里错两次就是一条亮线；相位差分是连续的，噪声只是让频率估计抖一点，
 * 而每个像素又要在窗口内平均十几个样本，抖动被摊平。
 *
 * 频率估值对**幅度不敏感**（除的是 |z|²），所以不需要 AGC，静噪门限也不会影响灰度。
 */
class SstvDecoder(
    private val rate: Int = 48_000,
    private val listener: Listener? = null
) {

    interface Listener {
        /** VIS 认出模式、准备开一张新图。 */
        fun onMode(mode: SstvMode, image: SstvImage) {}

        /** 解码进行中（每隔几行一次，不是每行）。 */
        fun onProgress(mode: SstvMode, image: SstvImage, rows: Int) {}

        /** 一幅收完。 */
        fun onComplete(mode: SstvMode, image: SstvImage) {}
    }

    companion object {
        /** 环形缓冲时长：要盖住最长的一行（Scottie DX 1050 ms）再留一倍余量。 */
        private const val RING_SECONDS = 3.0

        /** 数据通道低通截止。解析信号下没有镜像约束，取宽一点换取时间分辨率。 */
        private const val DDC_CUTOFF = 1800.0

        /** 同步判决门限：同步 1200、黑电平 1500，中间取 1340/1420 做迟滞。 */
        private const val SYNC_ON = 1340.0
        private const val SYNC_OFF = 1420.0

        /** VIS 里 1300/1100 的判决点，正好在两者的中点。 */
        private const val VIS_ONE = 1200.0

        /**
         * 后沿补偿（毫秒）：低通把跳变拖后，过门限的时刻比真实后沿晚这么多。
         * 这个值由往返测试标定（Martin M1 / PD 120 的最佳横向偏移为 0），
         * 换滤波器阶数要重测。
         */
        private const val SYNC_EDGE_COMP_MS = -0.2

        private const val VIS_LEADER_TOL = 180.0
        private const val VIS_LEADER_MIN_MS = 150.0
        private const val VIS_LEADER2_MIN_MS = 90.0

        private const val VIS_IDLE = 0
        private const val VIS_WAIT_BREAK = 1
        private const val VIS_WAIT_LEADER2 = 2
        private const val VIS_ARMED = 3
        private const val VIS_WAIT_START = 4
        private const val VIS_BITS = 5
    }

    /** 模式表里的 VIS 头已经由调用方指定（从 WAV 解码时用）。 */
    var forcedMode: SstvMode? = null

    var mode: SstvMode? = null
        private set

    var image: SstvImage? = null
        private set

    /** 已解出的行数（进度条用）。 */
    var rowsDone: Int = 0
        private set

    /** 输入电平（0..1，EMA），面板上的"有没有信号"。 */
    var level: Float = 0f
        private set

    // ---------------------------------------------------------------- 状态

    private val ringSize = nextPow2((rate * RING_SECONDS).toInt())
    private val ringMask = ringSize - 1
    private val freqRing = FloatArray(ringSize)

    private var pos = 0L
    private var lastFreq = 1900f

    // DDC 本振（复旋转，避免每样本两次三角函数）
    private val ncoCosStep = Math.cos(2.0 * PI * 1900.0 / rate)
    private val ncoSinStep = Math.sin(2.0 * PI * 1900.0 / rate)
    private var ncoC = 1.0
    private var ncoS = 0.0

    /** Hilbert FIR 抽头数（奇数）。越长镜像抑制越好，31 抽头约 -60 dB。 */
    private val HILBERT_TAPS = 63

    /** Hilbert 系数，中心抽头为 0；实部用等长的延迟线对齐。 */
    private val hilbertTaps = DoubleArray(HILBERT_TAPS)

    /**
     * 实部延迟线：长度 = 中心抽头 +1。
     *
     * 长度写成 HILBERT_TAPS 是错的——那样实部比虚部多延迟 32 个样本，
     * 相位差里会混进一个常数项，估计频率整体偏移几十 Hz，VIS 直接认不出来。
     */
    private val delayLine = FloatArray(HILBERT_TAPS / 2 + 1)
    private var delayPos = 0

    /** 分析信号的历史（卷积累加）。 */
    private val hilbertHist = FloatArray(HILBERT_TAPS)
    private var hilbertPos = 0

    init {
        val m = HILBERT_TAPS / 2
        for (k in 0 until HILBERT_TAPS) {
            val n = k - m
            val h = if (n == 0 || n % 2 == 0) 0.0 else -2.0 / (PI * n)
            // Hamming 窗：矩形窗的旁瓣会把 1100 Hz 附近的强音漏到 2300，
            // 加窗后阻带够用，通带纹波对频率估计影响小于 1 Hz
            val w = 0.54 - 0.46 * Math.cos(2.0 * PI * k / (HILBERT_TAPS - 1))
            hilbertTaps[k] = h * w
        }
    }

    private fun hilbert(x: Float): Float {
        hilbertHist[hilbertPos] = x
        hilbertPos++
        if (hilbertPos >= HILBERT_TAPS) hilbertPos = 0
        var acc = 0.0
        var idx = hilbertPos
        for (k in 0 until HILBERT_TAPS) {
            acc += hilbertTaps[k] * hilbertHist[idx]
            idx++
            if (idx >= HILBERT_TAPS) idx = 0
        }
        return acc.toFloat()
    }

    // 4 级 EMA 的系数
    private val emaA = 1.0 / (1.0 + rate / (2.0 * PI * DDC_CUTOFF))
    private var i1 = 0.0; private var i2 = 0.0; private var i3 = 0.0; private var i4 = 0.0
    private var q1 = 0.0; private var q2 = 0.0; private var q3 = 0.0; private var q4 = 0.0
    private var iPrev = 0.0
    private var qPrev = 0.0
    private var havePrev = false

    private var levelEma = 0.0

    // VIS 状态机
    private var visState = VIS_IDLE
    private var leaderRun = 0
    private var visStartBit = 0L
    private var visNextSample = 0L
    private var visBits = 0
    private var visValue = 0

    // 同步
    private val edgeDelaySamples =
        (SYNC_EDGE_COMP_MS * rate / 1000.0).toLong()

    private var inSync = false
    private var syncStart = 0L
    private var pendingSync = -1L
    private var pendingDecodeAt = 0L

    // 解码目标
    private var yP: ShortArray? = null
    private var uP: ShortArray? = null
    private var vP: ShortArray? = null
    private var vpos = 0
    private var lastNotifyRow = -1

    init {
        forcedMode?.let { beginImage(it) }
    }

    fun reset() {
        pos = 0
        lastFreq = 1900f
        ncoC = 1.0; ncoS = 0.0
        i1 = 0.0; i2 = 0.0; i3 = 0.0; i4 = 0.0
        q1 = 0.0; q2 = 0.0; q3 = 0.0; q4 = 0.0
        iPrev = 0.0; qPrev = 0.0; havePrev = false
        visState = VIS_IDLE
        leaderRun = 0
        visBits = 0
        visValue = 0
        inSync = false
        pendingSync = -1L
        vpos = 0
        rowsDone = 0
        lastNotifyRow = -1
        mode = null
        image = null
        yP = null; uP = null; vP = null
        forcedMode?.let { beginImage(it) }
    }

    /** 手动指定模式（面板上选"强制解码"时用），会立即开始一张新图。 */
    fun selectMode(m: SstvMode) {
        forcedMode = m
        beginImage(m)
    }

    /**
     * 输入结束（WAV 读完 / 停止监听）：把还挂着的那一行解出来。
     *
     * 实时监听时不必调用——下一幅的第一行同步会把它顶掉。
     */
    fun flush() {
        val m = mode ?: return
        val p = pendingSync
        if (p >= 0 && pos - p >= msToSamples(m.lineMs)) {
            decodeLine(p, m)
            pendingSync = -1
        }
    }

    fun feed(buf: FloatArray, count: Int) = feed(buf, 0, count)

    /** 从 [offset] 开始喂 [count] 个样本（解码整段 WAV 时省一次拷贝）。 */
    fun feed(buf: FloatArray, offset: Int, count: Int) {
        for (k in offset until offset + count) {
            // 顺序不能反：demodulate 把本样本的频率写进 freqRing[pos]，
            // 状态机必须读同一个下标。先自增就会读到还没写过的槽（0 Hz），
            // 表现为"引导音一进来就掉出容差"，VIS 永远认不出来。
            demodulate(buf[k])
            val m = mode
            if (m != null) {
                // 排程时间到 = 这一行的最后一个像素已经进过环形缓冲，可以画了
                val p = pendingSync
                if (p >= 0 && pos >= pendingDecodeAt) {
                    decodeLine(p, m)
                    pendingSync = -1
                }
                trackSync()
            }
            // 只在"还没有画面"或"这一幅已经收完"时找 VIS。
            // 解码途中不能找：Robot 36/PD 的扫描段里有一段灰阶正好落在 1900 Hz，
            // 连成 150 ms 以上的引导音并不稀奇，认出来就会把好图清掉重画。
            if (mode == null || vpos >= (mode?.height ?: 0)) trackVis()
            pos++
        }
    }

    // ---------------------------------------------------------------- 解调

    private fun demodulate(x: Float) {
        val nc = ncoC * ncoCosStep - ncoS * ncoSinStep
        val ns = ncoS * ncoCosStep + ncoC * ncoSinStep
        ncoC = nc
        ncoS = ns

        // Hilbert 解析信号：I 是延迟后的原信号，Q 是它的 90° 相移版本。
        // 有了它，"实信号混频会在 -2fc 处留一个镜像"这条约束就不存在了，
        // 低通可以开到 1.8 kHz —— 时间分辨率从 0.8 ms 提到 0.35 ms，
        // PD 120 的 640 像素才不会被抹成一片（这是 640 宽模式糊不糊的关键）。
        val q = hilbert(x)
        val i = delayLine[(delayPos + 1) % delayLine.size]
        delayLine[delayPos] = x
        delayPos = (delayPos + 1) % delayLine.size

        // z = (I + jQ)·e^{-jθ}
        val bi = i * ncoC + q * ncoS
        val bq = q * ncoC - i * ncoS

        i1 += emaA * (bi - i1); i2 += emaA * (i1 - i2)
        i3 += emaA * (i2 - i3); i4 += emaA * (i3 - i4)
        q1 += emaA * (bq - q1); q2 += emaA * (q1 - q2)
        q3 += emaA * (q2 - q3); q4 += emaA * (q3 - q4)

        levelEma += 0.0005 * (abs(x.toDouble()) - levelEma)
        level = (levelEma * 3.0).coerceIn(0.0, 1.0).toFloat()

        if (!havePrev) {
            iPrev = i4; qPrev = q4; havePrev = true
            return
        }
        val cross = iPrev * q4 - i4 * qPrev
        val dot = i4 * iPrev + q4 * qPrev
        val power = i4 * i4 + q4 * q4

        val f = if (power < 1e-10) {
            lastFreq
        } else {
            val dphi = atan2(cross, dot)
            (1900.0 + dphi * rate / (2.0 * PI)).toFloat()
        }
        lastFreq = f
        iPrev = i4
        qPrev = q4

        freqRing[(pos and ringMask.toLong()).toInt()] = f
    }

    /** 测试用：读某个位置上的瞬时频率估计（Hz）。 */
    internal fun debugFreq(p: Long): Float = freqAt(p)

    private fun freqAt(p: Long): Float {
        if (p < 0) return SstvMode.FREQ_BLACK.toFloat()
        return freqRing[(p and ringMask.toLong()).toInt()]
    }

    // ---------------------------------------------------------------- VIS

    private fun trackVis() {
        val f = freqRing[(pos and ringMask.toLong()).toInt()].toDouble()
        when (visState) {
            VIS_IDLE -> {
                if (abs(f - SstvMode.FREQ_LEADER) < VIS_LEADER_TOL) leaderRun++ else leaderRun = 0
                if (leaderRun > msToSamples(VIS_LEADER_MIN_MS)) {
                    visState = VIS_WAIT_BREAK
                }
            }

            VIS_WAIT_BREAK -> {
                // 10 ms 的 1200 Hz 间隔：它把两段引导音分开，是整段头里唯一确定的东西
                if (f < 1450.0) {
                    visState = VIS_WAIT_LEADER2
                    leaderRun = 0
                }
            }

            VIS_WAIT_LEADER2 -> {
                if (f > 1600.0) {
                    visState = VIS_ARMED
                    leaderRun = 0
                }
            }

            VIS_ARMED -> {
                if (abs(f - SstvMode.FREQ_LEADER) < VIS_LEADER_TOL) leaderRun++ else leaderRun = 0
                if (leaderRun > msToSamples(VIS_LEADER2_MIN_MS)) {
                    visState = VIS_WAIT_START
                }
            }

            VIS_WAIT_START -> {
                // 起始位：1200 Hz 的 30 ms。它的**前沿**是比特时钟的 0 点
                if (f < 1450.0) {
                    visStartBit = pos
                    visBits = 0
                    visValue = 0
                    visNextSample = pos + (1.5 * msToSamples(30.0)).toLong()
                    visState = VIS_BITS
                }
            }

            VIS_BITS -> {
                if (pos >= visNextSample) {
                    val bit = if (f > VIS_ONE) 1 else 0
                    if (visBits < 7) {
                        visValue = visValue or (bit shl visBits)
                    } else {
                        // 第 8 位是偶校验位
                        val ones = Integer.bitCount(visValue) + bit
                        if (ones % 2 != 0) {
                            visState = VIS_IDLE
                            leaderRun = 0
                            return
                        }
                    }
                    visBits++
                    if (visBits >= 8) {
                        finishVis()
                    } else {
                        visNextSample += msToSamples(30.0).toLong()
                    }
                }
            }
        }
    }

    private fun finishVis() {
        val detected = SstvMode.byVis(visValue)
        visState = VIS_IDLE
        leaderRun = 0
        if (detected == null) return
        beginImage(detected)
        // 停止位本身就是 1200 Hz，别把它当同步脉冲
        pendingSync = -1
        inSync = false
    }

    private fun beginImage(m: SstvMode) {
        mode = m
        val img = SstvImage(m.width, m.height)
        image = img
        if (m.family != SstvFamily.RGB) {
            val n = m.width * m.height
            yP = ShortArray(n)
            uP = ShortArray(n)
            vP = ShortArray(n)
        } else {
            yP = null; uP = null; vP = null
        }
        vpos = 0
        rowsDone = 0
        lastNotifyRow = -1
        pendingSync = -1
        listener?.onMode(m, img)
    }

    // ---------------------------------------------------------------- 同步与行

    private fun trackSync() {
        val m = mode ?: return
        val f = freqAt(pos).toDouble()
        val syncSamples = msToSamples(m.syncMs)

        if (!inSync) {
            if (f < SYNC_ON) {
                inSync = true
                syncStart = pos
            }
            return
        }

        if (f < SYNC_OFF) {
            // 压得太久不是同步（掉进静噪、或整段都是 1200）
            if (pos - syncStart > syncSamples * 20) inSync = false
            return
        }

        inSync = false
        val dur = pos - syncStart
        // 下界 0.45 倍：短于此是噪声。
        // 上界必须放到 20 倍：VIS 的校验位/停止位（1100/1200 Hz）与首行的同步脉冲
        // 同频，会连成一段 30~50 ms 的长脉冲——Martin M1 的同步只有 4.86 ms，
        // 合并后是 10 倍。卡在 1.35 倍就把首行同步整个丢掉，
        // 现象是整幅图向上错一行、最后一行永远空着。
        if (dur < syncSamples * 0.45 || dur > syncSamples * 20) return

        // 只认**后沿**：同步前后都是 1200→1500 这一个跳变，与图像内容无关。
        // 用中点（前后沿取平均）会引入随内容变化的偏差——前沿之前的电平是上一行的
        // 最后一个像素，可能从 1500 也可能从 2300 掉下来，过门限的时刻因此差 1~3 ms，
        // 在 640 像素的 PD 上就是十几像素的横向抖动，整行颜色都跟着错位。
        val ref = pos - edgeDelaySamples

        // 一个同步只对应一行：到点就画，不等下一个脉冲。
        // 早先的写法是"下一个同步来了再画上一行"，丢一个脉冲就两行错位，
        // 而且末行永远等不到触发点——现象是图越往下越花、最后一行空白。
        val prev = pendingSync
        if (prev >= 0) decodeLine(prev, m)
        pendingSync = ref
        pendingDecodeAt = ref + msToSamples(m.lineMs)
    }

    private fun decodeLine(syncPos: Long, m: SstvMode) {
        // 已经收满就丢掉后续的行：传输末尾常有一个收尾同步，
        // 照着它再画一行会滚回第 0 行、把整幅好图冲掉（现象是"收完变全黑"）。
        // 下一幅要重画，等它的 VIS 就行。
        if (vpos >= m.height) return

        when (m.family) {
            SstvFamily.RGB -> {
                val img = image ?: return
                for (seg in m.scanSegments) {
                    val dst = when (seg.comp) {
                        SstvComp.RED -> 0
                        SstvComp.GREEN -> 1
                        else -> 2
                    }
                    scanInto(seg, syncPos, m) { x, v ->
                        val i = vpos * m.width + x
                        val c = img.argb[i]
                        img.argb[i] = when (dst) {
                            0 -> (c and 0xFF00FFFF.toInt()) or (v shl 16)
                            1 -> (c and 0xFFFF00FF.toInt()) or (v shl 8)
                            else -> (c and 0xFFFFFF00.toInt()) or v
                        }
                    }
                }
                notifyRows(m)
                vpos++
            }

            SstvFamily.YUV -> {
                val y = yP ?: return
                val u = uP ?: return
                val v = vP ?: return
                for (seg in m.scanSegments) {
                    val plane = when (seg.comp) {
                        SstvComp.Y -> y
                        SstvComp.U -> u
                        else -> v
                    }
                    val base = vpos * m.width
                    scanInto(seg, syncPos, m) { x, val255 ->
                        plane[base + x] = val255.toShort()
                    }
                }
                emitYuvRow(vpos, m)
                notifyRows(m)
                vpos++
            }

            SstvFamily.ROBOT36 -> {
                val y = yP ?: return
                val u = uP ?: return
                val v = vP ?: return
                for (seg in m.scanSegments) {
                    val base = vpos * m.width
                    when (seg.comp) {
                        SstvComp.Y -> scanInto(seg, syncPos, m) { x, val255 ->
                            y[base + x] = val255.toShort()
                        }
                        // 偶数行 V、奇数行 U；同一对的两行共用这对色度
                        else -> {
                            val even = vpos % 2 == 0
                            val plane = if (even) v else u
                            scanInto(seg, syncPos, m) { x, val255 ->
                                plane[base + x] = val255.toShort()
                                val partner = (if (even) vpos + 1 else vpos - 1)
                                if (partner in 0 until m.height) {
                                    plane[partner * m.width + x] = val255.toShort()
                                }
                            }
                        }
                    }
                }
                // 色度齐了才出图：偶数行等右邻行的 U 到了再一起画
                if (vpos % 2 == 1) {
                    if (vpos - 1 >= 0) emitYuvRow(vpos - 1, m)
                    emitYuvRow(vpos, m)
                }
                notifyRows(m)
                vpos++
            }

            SstvFamily.PD -> {
                val y = yP ?: return
                val u = uP ?: return
                val v = vP ?: return
                for (seg in m.scanSegments) {
                    val row = (vpos + seg.row).coerceAtMost(m.height - 1)
                    val base = row * m.width
                    when (seg.comp) {
                        SstvComp.Y -> scanInto(seg, syncPos, m) { x, val255 ->
                            y[base + x] = val255.toShort()
                        }
                        else -> {
                            val plane = if (seg.comp == SstvComp.U) u else v
                            scanInto(seg, syncPos, m) { x, val255 ->
                                plane[base + x] = val255.toShort()
                                // 4:4:0：同一组的两行共用这一份色度
                                val partner = (if (seg.row == 0) row + 1 else row - 1)
                                if (partner in 0 until m.height) {
                                    plane[partner * m.width + x] = val255.toShort()
                                }
                            }
                        }
                    }
                }
                emitYuvRow(vpos, m)
                if (vpos + 1 < m.height) emitYuvRow(vpos + 1, m)
                notifyRows(m)
                vpos += 2
            }
        }
    }

    /**
     * 按段的绝对时间取一整行像素。
     *
     * 每个像素只在它自己的时间窗**中间一半**取平均：窗边是频率过渡，
     * 上一像素的白会漏进来，表现为整幅图有横向拖尾。
     */
    private inline fun scanInto(seg: SstvSegment, syncPos: Long, m: SstvMode, put: (Int, Int) -> Unit) {
        val startMs = seg.startMs
        val lenSamples = (seg.durMs * rate / 1000.0)
        val startPos = syncPos + (startMs * rate / 1000.0).toLong()
        val w = m.width
        for (x in 0 until w) {
            val a = startPos + (x * lenSamples / w).toLong()
            val b = startPos + ((x + 1) * lenSamples / w).toLong()
            val span = b - a
            val i0 = a + span / 4
            val i1 = if (span > 4) b - span / 4 else b
            var sum = 0f
            var n = 0
            var p = i0
            while (p < i1) {
                sum += freqAt(p)
                n++
                p++
            }
            val f = if (n > 0) sum / n else freqAt(a)
            val v = ((f - SstvMode.FREQ_BLACK) * 255.0 / (SstvMode.FREQ_WHITE - SstvMode.FREQ_BLACK))
                .roundToInt().coerceIn(0, 255)
            put(x, v)
        }
    }

    private fun emitYuvRow(y: Int, m: SstvMode) {
        val img = image ?: return
        val yp = yP ?: return
        val up = uP ?: return
        val vp = vP ?: return
        val base = y * m.width
        for (x in 0 until m.width) {
            val i = base + x
            img.argb[i] = SstvImage.yuvToArgb(
                yp[i].toInt() and 0xFF,
                up[i].toInt() and 0xFF,
                vp[i].toInt() and 0xFF
            )
        }
    }

    private fun notifyRows(m: SstvMode) {
        rowsDone = (vpos + 1).coerceAtMost(m.height)
        // 每 4 行通知一次：640×496 是 248 次同步，全通知会让 UI 每秒重组几十次
        if (rowsDone - lastNotifyRow >= 4) {
            lastNotifyRow = rowsDone
            listener?.onProgress(m, image ?: return, rowsDone)
        }
        if (rowsDone >= m.height) {
            listener?.onComplete(m, image ?: return)
            lastNotifyRow = -1
        }
    }

    private fun msToSamples(ms: Double): Long = (ms * rate / 1000.0).toLong()

    private fun nextPow2(v: Int): Int {
        var n = 1
        while (n < v) n = n shl 1
        return n
    }
}
