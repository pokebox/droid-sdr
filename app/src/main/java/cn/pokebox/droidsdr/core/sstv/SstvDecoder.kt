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

        /**
         * 瀑布模式：刚画完一行（[row] 是它在帧缓冲里的行号）。
         *
         * 滚屏是显示层的事，解码器只负责"这一行好了"。帧模式下这个回调不触发。
         */
        fun onLine(mode: SstvMode, image: SstvImage, row: Int) {}
    }

    companion object {
        /** 环形缓冲时长：要盖住最长的一行（Scottie DX 1050 ms）再留一倍余量。 */
        private const val RING_SECONDS = 3.0

        /**
         * freeRun 的静噪门限（平均绝对值，约 -66 dBFS）。
         *
         * 只用来挡住"完全没有信号"——免得麦克风底噪被当成同步脉冲画出一堆噪点行。
         * 解码本身的频率估值对幅度不敏感，所以这个门限可以开得极低，
         * 弱信号照解不误。
         */
        private const val SYNC_SQUELCH = 3.0e-4

        /**
         * 未确认模式时的同步脉冲宽度接受窗口（毫秒）。
         *
         * 取全模式通用的绝对范围：最窄的 Martin 同步 4.86 ms，最宽的 PD 20 ms，
         * 上界还得容下"VIS 停止位 + 首行同步"连成的 30~50 ms。
         * 具体是哪个模式，交给 [SstvModeEstimator] 按宽度分档去判。
         */
        /**
         * 同步判定：控制通道频率偏差（Hz）+ 能量占比门限。
         *
         * 频率偏差是主判据：混到 1200 后真同步是直流，数据段是 300~1100 Hz 拍频。
         * 能量占比只用来挡"什么都没有"的空档（纯噪声时窄带只有带内噪声）。
         * 两个量都跟信号强弱无关，这是弱信号能解出来的关键。
         */
        private const val SYNC_HZ_ON = 90.0
        private const val SYNC_HZ_OFF = 140.0
        private const val SYNC_RATIO_ON = 0.10
        private const val SYNC_RATIO_OFF = 0.05

        private const val MIN_SYNC_MS = 2.5
        private const val MAX_SYNC_MS = 60.0

        /** 数据通道低通截止。解析信号下没有镜像约束，取宽一点换取时间分辨率。 */
        private const val DDC_CUTOFF = 1800.0

        /** 同步判决门限：同步 1200、黑电平 1500，中间取 1340/1420 做迟滞。 */
        // 同步判定已改用 1200 Hz 能量比（见 SYNC_RATIO_ON），
        // 原来的"瞬时频率 < 1340 Hz"判据在低信噪比下会把脉冲切成碎片，已弃用。

        /** VIS 里 1300/1100 的判决点，正好在两者的中点。 */
        private const val VIS_ONE = 1200.0

        /**
         * 后沿补偿（毫秒）：低通把跳变拖后，过门限的时刻比真实后沿晚这么多。
         * 这个值由往返测试标定（Martin M1 / PD 120 的最佳横向偏移为 0），
         * 换滤波器阶数要重测。
         */
        // 同步后沿的位置补偿。原来按"宽带瞬时频率过门限"标定是 -0.2；
        // 改用 1200 Hz 控制通道后，4 级一极点（单级 1000 Hz）的群延迟约 0.64 ms，
        // 后沿整体后移，补偿值要跟着加回来：-0.2 + 0.64 ≈ 0.44。
        private const val SYNC_EDGE_COMP_MS = 0.44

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

    /**
     * 持续解码：不等 VIS，按当前模式一直解。
     *
     * 半途开始听（错过前导码）、或者前导码被噪声吃掉时，靠这个还能把后面的行解出来。
     * 代价是模式只能靠猜——猜错就是满屏噪点，所以配合 [autoDetect] 用。
     */
    var freeRun: Boolean = false
        private set

    /**
     * 自动识别模式：VIS 没收到时，用**相邻同步脉冲的间隔**反推扫描行长度。
     *
     * 每个模式的行时长是固定的（Martin M1 446.9 ms、Robot 36 150 ms…），
     * 量出间隔就能对上号——robot36 的 scanline estimator 就是这么做的。
     * 模式表里最近的一对是 PD 90(703.0) 与 Wraase(711.0)，相差 1.1%，
     * 所以判据是"最优误差 < 0.8% 且比次优好 0.4% 以上"，宁可认不出也不乱认。
     */
    var autoDetect: Boolean = true

    /** freeRun 起步用的模式（面板上选的那个）。 */
    var fallback: SstvMode = SstvMode.default
        private set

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

    // ── 控制通道（1200 Hz 窄带）──────────────────────────────────────────
    //
    // 同步脉冲的判定**不能用宽带瞬时频率**。噪声一进来，相邻样本的相位差估计就乱跳，
    // 9 ms 的 1200 Hz 脉冲会被打成几段短的，宽度检查一看太短就整段丢掉——
    // 表现就是"信噪比稍微低一点，图像完全不动"，而人耳明明还能听见。
    //
    // robot36 的做法是在 1200 Hz 上单开一路窄带滤波器，用"1200 Hz 能量占宽带能量的
    // 比例"来判同步。这是个与幅度无关的量：有 1200 单音时比例趋近 1，
    // 纯噪声时只有 250/1800 左右，信噪比再差也不会像瞬时频率那样崩掉。
    private val cntCosStep = Math.cos(2.0 * PI * 1200.0 / rate)
    private val cntSinStep = Math.sin(2.0 * PI * 1200.0 / rate)
    private var cntNcoC = 1.0
    private var cntNcoS = 0.0
    // 4 级一极点级联：单级 1000 Hz → 整体 -3dB 约 435 Hz，建立时间约 0.6 ms。
    //
    // 为什么不做得更窄：9 ms 的同步脉冲经不起长建立。250 Hz 那版建立要 7 ms，
    // 脉冲还没等滤波器稳定就结束了，实测**干净信号**都只能解出七成行。
    // 选频不靠带宽靠频率——数据段（1500 Hz 起）混下来是 300 Hz 以上的拍频，
    // 由 cntHz 判据挡掉，所以通带放宽不会引入误判。
    private val cntA = 1.0 / (1.0 + rate / (2.0 * PI * 1000.0))
    private var c1 = 0.0; private var c2 = 0.0; private var c3 = 0.0; private var c4 = 0.0
    private var s1 = 0.0; private var s2 = 0.0; private var s3 = 0.0; private var s4 = 0.0

    /** 1200 Hz 频段能量 / 宽带能量。同步判定用它做功率门限。 */
    internal var cntRatio = 0.0
        private set

    /**
     * 控制通道的瞬时频率，**相对 1200 Hz 的偏差**（Hz）。
     *
     * 这才是真正的判据：控制通道混到 1200 之后，真的同步音就是直流（偏差≈0），
     * 而数据段（1500~2300 Hz）会变成 300~1100 Hz 的拍频，一眼就能分开。
     * 单看能量比不行——数据段最低的 1500 Hz 离 1200 只有 300 Hz，
     * 窄带滤波器做不到那么陡，实测 60% 的时间都会误判成同步。
     * 而窄带（250 Hz）的相位比宽带（1.8 kHz）干净得多，低信噪比下也不乱跳。
     */
    internal var cntHz = 0.0
        private set

    private var cPrev = 0.0
    private var sPrev = 0.0
    private var havePrevCnt = false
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

    /**
     * VIS 判据专用的平滑频率。
     *
     * VIS 里每个音至少 30 ms，没必要用逐样本的瞬时频率——那东西在低信噪比下
     * 抖得厉害，引导音稍微跳出容差 `leaderRun` 就清零，整段头永远认不全。
     * 实测 30 dB（其实已经很干净）下四次里三次认不到 VIS，图像直接空白。
     * 平滑到 ~1 ms 后，噪声被压掉一个数量级，而 30 ms 的音长完全不受影响。
     */
    private var visFreq = SstvMode.FREQ_LEADER
    private val visFreqA = 1.0 / 48.0     // ≈1 ms

    // 自动识别
    /** 宽度分档 + 间隔统计的模式估计器，见 [SstvModeEstimator]。 */
    private val estimator = SstvModeEstimator(rate)

    /** 最近一个被接受的同步脉冲宽度（毫秒），标定档位用。 */
    internal var lastSyncWidthMs: Double = 0.0
        private set

    /** 检出的同步脉冲数（排查用）：不发散、不打印，只是计数。 */
    var syncPulses: Int = 0
        private set

    /** 因为"太早"被判掉、既不算行也不算过期的脉冲数。 */
    var syncDroppedEarly: Int = 0
        private set

    /** 一共开了几张画面（诊断用）。 */
    var imageStarts: Int = 0
        private set

    /**
     * 连续被"太早"判掉了多少个脉冲。
     *
     * 一个假脉冲是噪声，**一串**就不是了：那是换了一幅图，多半还换了模式。
     * 新模式更短的时候（Scottie DX 1050 ms → Robot 36 150 ms），新同步全部
     * 早于旧行长的 0.85 倍，会被一个个丢掉，估计器根本收不到脉冲——
     * 于是永远认不出新模式，图像就一直卡在旧的那一幅上。
     * robot36 在同一个位置也是数到 5 就放弃当前行重新同步。
     */
    private var tooEarlyRun = 0

    /**
     * 瀑布模式：一行一行往上滚，永不判帧边界（robot36 的显示方式）。
     *
     * 帧模式下 `vpos` 到顶就停、等下一幅；瀑布模式下 `vpos` 回绕，
     * 行号只用来告诉显示层"这一行写到哪了"。
     */
    private var roll = false

    /** 瀑布模式累计解出多少行（用于进度显示）。 */
    private var rollLines = 0

    /** 瀑布模式：最近一个**被接受**的同步位置，用来挡行中间的假脉冲。 */
    private var rollLastSync = -1L

    /** 上一次估计器给出的、与当前模式不同的候选（要连续两次才认）。 */
    private var pendingGuess: SstvMode? = null


    /** 测试用：每认出一个同步脉冲回调一次（宽度毫秒，后沿位置）。 */
    internal var syncProbe: ((Double, Long) -> Unit)? = null

    /** 当前这幅图是不是 VIS（或手动指定）确认过的；false = 猜的。 */
    var modeConfirmed: Boolean = false
        private set

    /** freeRun 下这一幅已经收满，等下一个"断档"把画面换掉。 */
    private var awaitRestart = false

    /**
     * 同步已锁定：间隔和模式对上了，可以往画面里写。
     *
     * 没有锁的时候只量间隔、不画。麦克风底噪里随机出现的 1200 Hz 抖动
     * 也会满足"脉冲宽度"这一条——实测 3 秒就能刷出 27 行彩色噪点。
     */
    private var syncLocked = false

    /** 持续解码但不自动识别时，连续多少个间隔与 lineMs 吻合。 */
    private var lockRun = 0

    init {
        forcedMode?.let { beginImage(it, confirmed = true) }
    }

    fun reset() {
        pos = 0
        lastFreq = 1900f
        ncoC = 1.0; ncoS = 0.0
        cntNcoC = 1.0; cntNcoS = 0.0
        c1 = 0.0; c2 = 0.0; c3 = 0.0; c4 = 0.0
        s1 = 0.0; s2 = 0.0; s3 = 0.0; s4 = 0.0
        cntRatio = 0.0
        cntHz = 0.0
        visFreq = SstvMode.FREQ_LEADER
        cPrev = 0.0; sPrev = 0.0; havePrevCnt = false
        i1 = 0.0; i2 = 0.0; i3 = 0.0; i4 = 0.0
        q1 = 0.0; q2 = 0.0; q3 = 0.0; q4 = 0.0
        iPrev = 0.0; qPrev = 0.0; havePrev = false
        visState = VIS_IDLE
        leaderRun = 0
        visBits = 0
        visValue = 0
        inSync = false
        pendingSync = -1L
        rowsDone = 0
        lastNotifyRow = -1
        mode = null
        image = null
        yP = null; uP = null; vP = null
        estimator.reset()
        lockRun = 0
        syncLocked = false
        modeConfirmed = false
        awaitRestart = false
        if (freeRun) beginImage(fallback, confirmed = false) else forcedMode?.let { beginImage(it, confirmed = true) }
    }

    /** 面板上换模式：freeRun 时立即按新模式重开一张（否则只是记住，下次用）。 */
    fun setFallback(m: SstvMode) {
        fallback = m
        if (!freeRun || mode == m) return
        estimator.reset()
        lockRun = 0
        beginImage(m, confirmed = false)
    }

    /** 手动指定模式（面板上选"强制解码"时用），会立即开始一张新图。 */
    fun selectMode(m: SstvMode) {
        forcedMode = m
        beginImage(m, confirmed = true)
    }

    /**
     * 面板上的两个开关（持续解码 / 自动识别）。可以在监听过程中改，改完立刻生效。
     *
     * 四个组合都成立：
     *  - 全关：只认 VIS 前导码，和最早的行为一致；
     *  - 只持续解码：按面板选的模式硬解，用间隔确认收到真信号后开画；
     *  - 只自动识别：不硬解，等估计器认出模式再开画（不产生"猜错模式"的画面）；
     *  - 全开：先按选定模式硬解，识别出来后自动改判。
     *
     * 关掉持续解码时会丢掉"猜出来的"那幅图（它不是被 VIS 确认的），
     * 免得用户看到一张半截的图却不知道它是怎么来的。
     */
    fun configure(
        freeRun: Boolean,
        autoDetect: Boolean,
        fallback: SstvMode,
        roll: Boolean = false
    ) {
        this.freeRun = freeRun
        this.autoDetect = autoDetect
        this.fallback = fallback
        setRoll(roll)
        if (freeRun) {
            if (mode == null) beginImage(fallback, confirmed = false)
        } else if (mode != null && !modeConfirmed) {
            mode = null
            image = null
            yP = null; uP = null; vP = null
            vpos = 0
            rowsDone = 0
            pendingSync = -1
            inSync = false
            awaitRestart = false
            syncLocked = false
        }
    }

    /**
     * 输入结束（WAV 读完 / 停止监听）：把还挂着的那一行解出来。
     *
     * 实时监听时不必调用——下一幅的第一行同步会把它顶掉。
     */
    fun flush() {
        val m = mode ?: return
        if (!syncLocked) return
        val p = pendingSync
        if (p < 0) return
        // 判据是"这一行的最后一段已经进来了"，不是"整整一个 lineMs 过去了"。
        // Scottie 的同步在行中间、R 段在同步后 347 ms 就结束，可 lineMs 有 1050 ms
        // （DX）——按 lineMs 判的话，发射方一松 PTT，最后一行就永远等不到解码时刻。
        val lastEnd = m.segments.lastOrNull()?.endMs ?: m.lineMs
        if (msToSamples(lastEnd) <= pos - p) {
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
            // 排程时间到 = 这一行的最后一个像素已经进过环形缓冲，可以画了。
            // 同步没锁定时不画：那时候的 1200 Hz 抖动全是底噪。
            val m = mode
            if (m != null) {
                if (roll) {
                    // 瀑布模式：**由游标驱动，不等同步**。
                    // 只要到了"该下一行"的时刻就解一行——没有同步也算一行，
                    // 解出来是噪声（雪花）。这正是 robot36 的行为：信号丢了画面
                    // 也不会停，一直往下滚。
                    if (pendingSync < 0) pendingSync = pos
                    val lineS = msToSamples(m.lineMs)
                    var guard = 0
                    while (pendingSync >= 0 && pos >= pendingSync + lineS && guard++ < 8) {
                        decodeLine(pendingSync, m)
                        pendingSync += lineS
                    }
                    // 落后太多就重新对齐：允许的最大滞后是一行 + 300 ms，
                    // 再大就会读到环形缓冲外面的旧数据（缓冲只留 2.1 s）。
                    if (pendingSync >= 0 && pos - pendingSync > lineS + msToSamples(300.0)) {
                        pendingSync = pos
                    }
                } else {
                    val p = pendingSync
                    if (syncLocked && p >= 0 && pos >= pendingDecodeAt) {
                        decodeLine(p, m)
                        pendingSync = -1
                    }
                }
            }
            // 找同步。三种情况都要跑：
            //   1) 已经有画面（VIS 刚确认 / 自动识别已锁定）——否则一行都解不出来；
            //   2) 持续解码开着——按选定模式硬解；
            //   3) 自动识别开着——还没有模式时也要能量间隔。
            // 早先只写了 2)、3)，结果"只等 VIS"这条路上 VIS 认出来之后没人解行，
            // 图像永远空白。
            if (mode != null || freeRun || autoDetect) trackSync()
            // 只在"还没有画面"或"这一幅已经收完"时找 VIS。
            // 解码途中不能找：Robot 36/PD 的扫描段里有一段灰阶正好落在 1900 Hz，
            // 连成 150 ms 以上的引导音并不稀奇，认出来就会把好图清掉重画。
            //
            // 猜模式时例外：一旦真的收到 VIS 就应该以它为准（猜只是"猜"，VIS 才是权威）。
            // 但**锁上之后就不再听 VIS**：底噪里凑出一个通过偶校验的假 VIS
            // 概率不算低（1/30 量级），而那时画面已经是可信的了，
            // 为它冒"整幅被清掉"的风险不值得。
            val cur = mode
            // 瀑布模式**始终**扫 VIS：robot36 的主循环就是每帧都跑 cal_header，
            // 换编码完全靠 VIS 头识别。我们原来滚屏时不扫 VIS，所以对方换模式
            // 永远发现不了，只能靠估计器猜——而估计器会被图像内容骗（Robot 36 → PD 90）。
            val wantVis = when {
                roll -> true
                freeRun || autoDetect -> cur == null || !syncLocked
                else -> cur == null || vpos >= cur.height
            }
            if (wantVis) trackVis()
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

        // 控制通道：同一个解析信号再混一次，本振落在 1200 Hz
        val cc = cntNcoC * cntCosStep - cntNcoS * cntSinStep
        val cs = cntNcoS * cntCosStep + cntNcoC * cntSinStep
        cntNcoC = cc
        cntNcoS = cs
        val pi2 = i * cc + q * cs
        val pq2 = q * cc - i * cs
        c1 += cntA * (pi2 - c1); c2 += cntA * (c1 - c2)
        c3 += cntA * (c2 - c3); c4 += cntA * (c3 - c4)
        s1 += cntA * (pq2 - s1); s2 += cntA * (s1 - s2)
        s3 += cntA * (s2 - s3); s4 += cntA * (s3 - s4)
        val cntPow = c4 * c4 + s4 * s4
        val datPow = i4 * i4 + q4 * q4
        cntRatio = if (datPow > 1e-12) cntPow / datPow else 0.0
        if (havePrevCnt) {
            val crossC = cPrev * s4 - c4 * sPrev
            val dotC = c4 * cPrev + s4 * sPrev
            cntHz = atan2(crossC, dotC) * rate / (2.0 * PI)
        }
        cPrev = c4; sPrev = s4; havePrevCnt = true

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
        visFreq += visFreqA * (f - visFreq)
    }

    /** 测试用：读某个位置上的瞬时频率估计（Hz）。 */
    internal fun debugFreq(p: Long): Float = freqAt(p)

    private fun freqAt(p: Long): Float {
        if (p < 0) return SstvMode.FREQ_BLACK.toFloat()
        return freqRing[(p and ringMask.toLong()).toInt()]
    }

    // ---------------------------------------------------------------- VIS

    private fun trackVis() {
        val f = visFreq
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
        beginImage(detected, confirmed = true)
        // 停止位本身就是 1200 Hz，别把它当同步脉冲
        pendingSync = -1
        inSync = false
    }

    /**
     * 监听途中切换瀑布/整幅模式。
     *
     * 开关必须能即时生效，不能等到下次 startRx——那正是"按了没反应"的原因。
     * 关掉瀑布（回整幅）时把行游标归零，从第 0 行重新刷一张。
     */
    fun setRoll(on: Boolean) {
        if (roll == on) return
        roll = on
        if (!on) {
            vpos = 0
            rowsDone = 0
            lastNotifyRow = -1
            pendingSync = -1
            pendingDecodeAt = 0
            awaitRestart = false
        } else {
            // 进瀑布：游标从当前位置接上，画面不清
            pendingSync = -1
            rollLastSync = -1
            rollLines = rowsDone
        }
    }

    internal fun beginImage(m: SstvMode, confirmed: Boolean) {
        // 瀑布模式下换模式**不清屏**：用户要的是"一直往同一个缓冲区顶上顶"，
        // 编码变了就接着按新几何往上解。只有尺寸变了（320×256 → 640×496）
        // 才不得不重建缓冲，那时也把旧内容搬过去，视觉上不断档。
        val keep = roll && image != null && image!!.width == m.width && image!!.height == m.height
        // 瀑布模式下同一个模式再"开一次"（VIS 复述、估计器确认）什么都不做：
        // 画面不清、游标不动、也不通知显示层。否则噪声里冒出的假 VIS 会一直重开。
        if (keep && mode != null && mode!!.id == m.id) {
            modeConfirmed = modeConfirmed || confirmed
            return
        }
        imageStarts++
        modeConfirmed = confirmed
        mode = m
        if (keep) {
            // 画面/游标保持不动，但**平面要按新家族重建**。
            // Scottie(RGB) → PD(YUV) 时 yP 本来是 null，不重建的话
            // decodeLine 里 `val y = yP ?: return` 直接返回——一行都不解，
            // 现象就是"切过去了但瀑布停了"。
            if (m.family != SstvFamily.RGB) {
                val n = m.width * m.height
                yP = ShortArray(n); uP = ShortArray(n); vP = ShortArray(n)
            } else {
                yP = null; uP = null; vP = null
            }
            syncLocked = confirmed
            tooEarlyRun = 0
            rollLastSync = -1
            pendingGuess = null
            if (confirmed) estimator.reset()
            // 总是通知：界面的"收 xxx"标签要跟着变，否则用户以为没切成功
            listener?.onMode(m, image!!)
            return
        }
        val img = SstvImage(m.width, m.height)
        // 尺寸变了：把能对上的部分搬过去（左上角对齐），别让画面突然全黑
        if (roll) {
            val old = image
            if (old != null) {
                val w = minOf(old.width, m.width)
                val h = minOf(old.height, m.height)
                for (y in 0 until h) {
                    System.arraycopy(old.argb, y * old.width, img.argb, y * m.width, w)
                }
                // 行游标按比例带过去，视觉上接着滚
                vpos = (vpos * m.height / old.height).coerceIn(0, m.height - 1)
            }
        } else {
            vpos = 0
        }
        image = img
        if (m.family != SstvFamily.RGB) {
            val n = m.width * m.height
            yP = ShortArray(n)
            uP = ShortArray(n)
            vP = ShortArray(n)
        } else {
            yP = null; uP = null; vP = null
        }
        rowsDone = 0
        lastNotifyRow = -1
        pendingSync = -1
        awaitRestart = false
        // 被 VIS（或手动指定）确认的模式立刻可信；猜的模式要等证据（见 syncLocked）
        syncLocked = confirmed
        lockRun = 0
        tooEarlyRun = 0
        rollLastSync = -1
        pendingGuess = null
        if (confirmed) estimator.reset()
        listener?.onMode(m, img)
    }

    // ---------------------------------------------------------------- 同步与行

    private fun trackSync() {
        // 模式还没被 VIS/手动确认时，静噪期间麦克风底噪会被当成同步脉冲，
        // 画出一堆噪点行。这里加一道很低的门限（约 -66 dBFS），只为挡住"没有信号"。
        if (!modeConfirmed && levelEma < SYNC_SQUELCH) {
            inSync = false
            return
        }
        val m = mode

        // 同步脉冲宽度的接受窗口。
        //
        // 模式已被确认时按该模式的标称值给（0.45~20 倍，上界见下面的注释）；
        // 模式还是"猜的"或压根没有时**不能**用某个模式当尺子，
        // 否则猜 Robot 36(9 ms) 去听 PD(20 ms) 会被下界直接卡死（4.05 ms 以上才收），
        // 连同步都收不到，自动识别就永远没机会纠正这个猜测。
        // 所以未确认时改用全模式通用的绝对窗口，宽度的区分交给估计器。
        val lo: Long
        val hi: Long
        if (modeConfirmed && m != null) {
            lo = (msToSamples(m.syncMs) * 0.45).toLong()
            hi = msToSamples(m.syncMs) * 20
        } else {
            lo = msToSamples(MIN_SYNC_MS)
            hi = msToSamples(MAX_SYNC_MS)
        }

        // 同步判定：控制通道"相对 1200 Hz 的偏差"够小 + 功率够大。
        // 带宽按回滞放宽（起判 90 Hz、维持 140 Hz），避免门限上反复抖动把脉冲切碎。
        val syncTrig = abs(cntHz) < SYNC_HZ_ON && cntRatio > SYNC_RATIO_ON
        val syncHold = abs(cntHz) < SYNC_HZ_OFF && cntRatio > SYNC_RATIO_OFF

        if (!inSync) {
            if (syncTrig) {
                inSync = true
                syncStart = pos
            }
            return
        }

        if (syncHold) {
            // 压得太久不是同步（掉进静噪、或整段都是 1200）
            if (pos - syncStart > hi) inSync = false
            return
        }

        inSync = false
        val dur = pos - syncStart
        // 下界：短于此是噪声。
        // 上界必须放到 20 倍：VIS 的校验位/停止位（1100/1200 Hz）与首行的同步脉冲
        // 同频，会连成一段 30~50 ms 的长脉冲——Martin M1 的同步只有 4.86 ms，
        // 合并后是 10 倍。卡在 1.35 倍就把首行同步整个丢掉，
        // 现象是整幅图向上错一行、最后一行永远空着。
        if (dur < lo || dur > hi) return

        // 只认**后沿**：同步前后都是 1200→1500 这一个跳变，与图像内容无关。
        // 用中点（前后沿取平均）会引入随内容变化的偏差——前沿之前的电平是上一行的
        // 最后一个像素，可能从 1500 也可能从 2300 掉下来，过门限的时刻因此差 1~3 ms，
        // 在 640 像素的 PD 上就是十几像素的横向抖动，整行颜色都跟着错位。
        val ref = pos - edgeDelaySamples
        val widthMs = dur * 1000.0 / rate
        lastSyncWidthMs = widthMs
        syncPulses++
        syncProbe?.invoke(widthMs, ref)

        // ── 过早的同步不是同步 ───────────────────────────────────────────
        // 抄 robot36 的 `if (hpos < minimum_length)`：已经知道行长了，比 0.95 倍
        // 还早就到来的脉冲只可能是噪声或图像内容（深色块被失真压到 1200 Hz 附近）。
        // 不丢掉它的话，一个假脉冲就会把 1050 ms 的一行切成 700 ms，
        // 于是 Scottie DX 被判成 PD 90——这正是用户碰到的那个 bug。
        // 瀑布模式：用"距上一个被接受的同步"来挡行中间的假脉冲。
        //
        // 不能拿游标 pendingSync 比——游标一直在往前走，真同步会正好落在它脚下，
        // 每个都会被误判成"太早"。但也不能完全不挡：图像里的深色块会掉到 1200 Hz
        // 附近，凑出 20 ms 宽的假脉冲，攒够 4 个 ~700 ms 的间隔就把 Robot 36
        // 判成 PD 90（用户实测就是这样）。
        if (roll && m != null && rollLastSync >= 0) {
            if (ref - rollLastSync < msToSamples(m.lineMs * 0.6)) {
                syncDroppedEarly++
                return
            }
        }
        if (roll) rollLastSync = ref

        if (!roll && syncLocked && m != null && pendingSync >= 0) {
            if (ref - pendingSync < msToSamples(m.lineMs * 0.85)) {
                syncDroppedEarly++
                if (++tooEarlyRun < 5) return
                // 连续 5 个"太早"：这是换了一幅图，不是噪声。
                // 重开一张干净的画面，并放开同步锁让估计器按新节拍重新量。
                tooEarlyRun = 0
                estimator.reset()
                beginImage(m, confirmed = modeConfirmed)
                pendingSync = -1
                // 落到下面：把这个脉冲当成新一幅的第一个同步
            } else {
                tooEarlyRun = 0
            }
        }

        // ── 自动识别：宽度分档 + 4 个间隔的均值/方差 ──────────────────────
        // 瀑布模式不猜模式——上游 robot36 压根没有这层，模式只认 VIS。
        // 猜错的代价是整幅图按错误几何解，比"慢一点发现"严重得多。
        if (autoDetect && !modeConfirmed && !roll) {
            val guess = estimator.onSync(widthMs, ref)
            if (guess != null) {
                // 已经有模式时，改判要**连续两次**都指向同一模式才动手：
                // 一次误判就把整幅图换掉太贵了（用户看到的"Robot 36 变成 PD 90"）。
                if (guess != mode) {
                    if (pendingGuess?.id == guess.id) {
                        pendingGuess = null
                        estimator.reset()
                        estimator.onSync(widthMs, ref)
                        beginImage(guess, confirmed = false)
                        syncLocked = true
                    } else {
                        pendingGuess = guess   // 第一次：先记下，不动画面
                    }
                } else if (!syncLocked) {
                    beginImage(guess, confirmed = false)
                    syncLocked = true
                }
            }
        }

        val cur = mode

        // 断档：同一幅里相邻同步的间隔恒等于 lineMs，突然跳到 1.6 倍以上就说明
        // 发射方停过（换了张图、或者手动停了再发）。
        //
        // 这里**只松开同步锁、不清屏**。先前的写法是直接 beginImage：
        // 结果收完一幅之后，底噪里随便一个抖动被当成同步、和上一个真同步之间的
        // 间隔自然很大，"断档"成立——刚收好的图被当场抹成黑的（实测 240 行全丢）。
        // 现在改成等新的一幅真正锁上再换画面。
        if ((freeRun || autoDetect) && awaitRestart && cur != null) {
            val prevSync = pendingSync
            val gap = if (prevSync < 0) Long.MAX_VALUE else ref - prevSync
            if (gap > msToSamples(cur.lineMs * 1.6)) {
                syncLocked = false
                lockRun = 0
                awaitRestart = false
                estimator.reset()
                pendingSync = -1
                inSync = false
                return
            }
        }

        // ── 持续解码：按选定模式硬解，间隔连中三个就开画 ──────────────────
        // 这条**不**受自动识别开关影响，它是保底：估计器要 4 个间隔才给结论，
        // 中途还可能因为抖动退回 null；只靠它的话，两个开关都开反而一行都解不出来。
        // 自动识别在上面，认出别的模式就改判，认不出就按这里先解着。
        if (freeRun && !syncLocked && cur != null && pendingSync >= 0) {
            val want = msToSamples(cur.lineMs)
            val gap = (ref - pendingSync).toDouble()
            lockRun = if (want > 0 && abs(gap - want) <= want * 0.02) lockRun + 1 else 0
            if (lockRun >= 3) {
                // 顺序不能反：beginImage 里会按 confirmed 重置 syncLocked，
                // 先置 true 再 beginImage 会被它改回 false，永远锁不上。
                beginImage(cur, confirmed = false)
                syncLocked = true
            }
        }

        // 一个同步只对应一行：到点就画，不等下一个脉冲。
        // 早先的写法是"下一个同步来了再画上一行"，丢一个脉冲就两行错位，
        // 而且末行永远等不到触发点——现象是图越往下越花、最后一行空白。
        val after = mode
        if (roll) {
            // 瀑布模式：同步只用来**慢慢纠正**游标，不能每来一个就硬跳。
            // 硬跳会让"这一行"的间隔忽长忽短，肉眼就是滚速时快时慢——
            // 尤其丢了一个同步再补回来的时候，会明显顿一下。
            val m2 = after
            if (m2 != null && pendingSync >= 0) {
                val lineS = msToSamples(m2.lineMs)
                val err = ref - pendingSync
                if (abs(err) > lineS / 2) {
                    pendingSync = ref                       // 差得太多，重新捕获
                } else {
                    pendingSync += err / 4                  // 每行最多纠 1/4，平滑收敛
                }
            } else {
                pendingSync = ref
            }
        } else {
            if (syncLocked && after != null && pendingSync >= 0) decodeLine(pendingSync, after)
            pendingSync = ref
            pendingDecodeAt = ref + msToSamples(after?.lineMs ?: 0.0)
        }
    }

    private fun decodeLine(syncPos: Long, m: SstvMode) {
        // 已经收满就丢掉后续的行：传输末尾常有一个收尾同步，
        // 照着它再画一行会滚回第 0 行、把整幅好图冲掉（现象是"收完变全黑"）。
        // freeRun 下留个记号，等同步间隔断档（下一幅真的开始了）再重开画面。
        if (vpos >= m.height) {
            // 瀑布模式 vpos 会回绕，正常走不到这里；帧模式收满就等下一幅
            if (!roll && (freeRun || autoDetect)) awaitRestart = true
            return
        }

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
                advance(m)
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
                advance(m)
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
                advance(m)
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
                advance(m, 2)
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

    /**
     * 通知进度。**必须在 vpos 自增之后调用**。
     *
     * PD 家族一次同步要写两行（vpos += 2），早先写成 `rowsDone = vpos + 1` 就永远少一行：
     * 496 行的 PD 120 报到 495 就算完，`onComplete` 因此从不触发——
     * 自动保存只能靠"3 秒不长"那条超时兜底，收满一幅也不会立刻落盘。
     */
    /**
     * 一行（PD 是两行）画完之后推进游标。
     *
     * 帧模式：vpos 自增 + 合并上报进度（每 4 行）。
     * 瀑布模式：逐行回调给显示层滚屏，vpos 回绕，永不 onComplete。
     */
    private fun advance(m: SstvMode, step: Int = 1) {
        val img = image
        // 显示层统一走逐行回调：两种模式都是"从下往上出图"，
        // 差别只在解满之后——瀑布模式回绕继续，整幅模式停住等下一幅。
        if (img != null) {
            for (k in 0 until step) {
                if (!roll && vpos + k >= m.height) break
                listener?.onLine(m, img, (vpos + k) % m.height)
            }
        }
        rollLines += step
        if (roll) {
            vpos = (vpos + step) % m.height
            rowsDone = rollLines.coerceAtMost(m.height)
        } else {
            vpos += step
            notifyRows(m)
        }
    }

    private fun notifyRows(m: SstvMode) {
        rowsDone = vpos.coerceAtMost(m.height)
        // 每 4 行通知一次：640×496 是 248 次同步，全通知会让 UI 每秒重组几十次
        if (rowsDone - lastNotifyRow >= 4) {
            lastNotifyRow = rowsDone
            listener?.onProgress(m, image ?: return, rowsDone)
        }
        if (rowsDone >= m.height) {
            // freeRun 下没有 VIS 告诉我们"下一幅从哪开始"，靠收满之后的同步断档判断。
            // 这里就置位：编码器发的最后一帧后面只有静音，不会再有同步脉冲来触发。
            if (freeRun || autoDetect) awaitRestart = true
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
