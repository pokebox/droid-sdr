package org.sdrpp.nativeapp.core

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * 瀑布图环形缓冲。
 *
 * 刻意不走 Flow / State：瀑布每秒要写 30–60 行、每行 1024–4096 字节，
 * 如果每行都触发一次状态更新，Compose 会把整棵树重组 30 次/秒。
 * 这里用「共享可变缓冲 + 外部只读 + 由绘制循环主动拉取」的模型，
 * 与 native 侧的 direct ByteBuffer 行为保持一致，P2 接真实数据时替换 push() 的来源即可。
 */
class WaterfallBuffer(val bins: Int, val maxRows: Int) {

    private val rows = Array(maxRows) { ByteArray(bins) }
    private var head = 0
    private var filled = 0

    /** 累积的行计数，UI 用它判断是否有新数据需要重绘。 */
    @Volatile
    var totalPushed: Long = 0L
        private set

    @Synchronized
    fun push(line: ByteArray) {
        val dst = rows[head]
        val n = min(line.size, bins)
        System.arraycopy(line, 0, dst, 0, n)
        // 行长度不足时补零，避免上一行残留导致右侧出现鬼影
        if (n < bins) java.util.Arrays.fill(dst, n, bins, 0.toByte())
        head = (head + 1) % maxRows
        if (filled < maxRows) filled++
        totalPushed++
    }

    @Synchronized
    fun rowCount(): Int = filled

    /**
     * 取第 index 行（0 = 最旧，rowCount-1 = 最新）。
     * 直接返回内部数组引用以保证零分配；调用方必须在同一帧内用完，不可缓存。
     */
    @Synchronized
    fun row(index: Int): ByteArray {
        require(index in 0 until filled) { "row $index out of range $filled" }
        val start = if (filled < maxRows) 0 else head
        return rows[(start + index) % maxRows]
    }

    @Synchronized
    fun clear() {
        rows.forEach { java.util.Arrays.fill(it, 0.toByte()) }
        head = 0
        filled = 0
        totalPushed = 0
    }
}

/**
 * 频谱数据源。P1 用 [MockSpectrumProducer] 生成可信的假数据（噪声底 + 若干信号峰 + 缓慢游走），
 * P2 换成读 native direct buffer 的实现，接口不变。
 */
interface SpectrumProducer {
    val bins: Int
    /** 返回 dBFS 数组，长度 == bins；实现可以复用同一个数组以减少分配。 */
    fun next(): FloatArray
    /** 幅度范围，供 Y 轴标度使用。 */
    val floorDb: Float
    val ceilingDb: Float
}

/**
 * 假数据生成器。
 *
 * 生成模型刻意做得"像真的"：热噪声底 + 若干个带宽、强度、漂移各不相同的信号，
 * 外加一条缓慢起伏的基线。目的是让布局、配色、刻度、瀑布滚动速率都能被真实地评估，
 * 而不是看一条平的直线。
 */
class MockSpectrumProducer(
    override val bins: Int = 1024,
    override val floorDb: Float = -110f,
    override val ceilingDb: Float = -10f,
    private val seed: Long = 0x5D2A11L
) : SpectrumProducer {

    private val rnd = Random(seed)
    private val out = FloatArray(bins)
    private var t = 0f

    /** 固定的一组"信号"：中心位置(0..1)、相对强度(dB)、宽度(bins)、漂移速度 */
    private data class MockSignal(
        val pos: Float,
        val strength: Float,
        val width: Float,
        val drift: Float,
        val wobble: Float
    )

    private val signals = listOf(
        MockSignal(0.18f, 34f, 2.2f, 0.00003f, 0.4f),   // 窄带强信号，像对讲机
        MockSignal(0.34f, 22f, 9.0f, -0.00002f, 1.1f),  // 宽带中等信号，像 FM 广播
        MockSignal(0.52f, 12f, 26.0f, 0.00001f, 0.2f),  // 极宽的弱信号，像噪声带
        MockSignal(0.71f, 28f, 3.4f, 0.00004f, 0.7f),   // 中等窄带
        MockSignal(0.86f, 40f, 1.6f, -0.00003f, 0.3f)   // 强窄带，像信标
    )

    override fun next(): FloatArray {
        t += 0.016f
        val spanDb = ceilingDb - floorDb

        for (i in 0 until bins) {
            // 热噪声：均匀分布 + 一点高频抖动，避免出现过于规整的纹理
            var v = floorDb + rnd.nextFloat() * 6f + sin((i * 0.7f) + t * 3f) * 0.8f
            val norm = i.toFloat() / bins

            for (s in signals) {
                val center = s.pos + sin(t * s.wobble) * 0.004f + s.drift * t * 60f
                val d = abs(norm - center) / (s.width / bins)
                if (d < 6f) {
                    // 高斯裙边，d=0 时达到该信号峰值强度
                    v += s.strength * exp(-d * d * 0.85f)
                    // 窄带信号加一点随机起伏，看起来像有调制
                    if (s.width < 4f) v += rnd.nextFloat() * 4f
                }
            }

            out[i] = v.coerceIn(floorDb, ceilingDb)
        }

        // 归一化到 0..1 后再映射回 dB，保证整体不越界
        val minV = out.min()
        val maxV = out.max()
        if (maxV > minV) {
            for (i in 0 until bins) {
                out[i] = floorDb + (out[i] - minV) / (maxV - minV) * spanDb
            }
        }
        return out
    }
}

/**
 * 把 dBFS 映射成瀑布图的 0..255 强度。
 * 分离出来是为了让 native 侧（P2）与 mock 共用同一套标定，避免两边色阶不一致。
 */
/**
 * 频谱显示动态范围。
 *
 * 这不是"美化"，而是决定瀑布能不能看出波动：
 * HackRF 在常用增益下噪声底约 −85 dB、强信号 −42 dB，波动幅度约 ±5 dB。
 * 若映射到 120 dB 全程，这 5 dB 只占 4% → 颜色差 9 级，肉眼不可辨，
 * 整片瀑布就是一个颜色（表现为"一条竖线"）。
 * 收到 60 dB 后同样的波动占 8%，纹理才浮出来。
 *
 * 原版 SDR++ 的默认动态范围也是 60–70 dB 量级，并允许在 Display 菜单里调。
 */
const val SPECTRUM_FLOOR_DB = -100f
const val SPECTRUM_CEIL_DB = -40f

object WaterfallScale {
    fun toByte(db: Float, floorDb: Float, ceilingDb: Float): Byte {
        val t = (db - floorDb) / (ceilingDb - floorDb)
        val v = (t.coerceIn(0f, 1f) * 255f).roundToInt()
        return v.toByte()
    }

    fun line(frame: FloatArray, floorDb: Float, ceilingDb: Float, out: ByteArray): ByteArray {
        for (i in frame.indices) out[i] = toByte(frame[i], floorDb, ceilingDb)
        return out
    }
}

/** 供 UI 显示信号强度用的峰值提取。 */
fun peakDb(frame: FloatArray, from: Int = 0, to: Int = frame.size): Float {
    var m = -Float.MAX_VALUE
    for (i in from until min(to, frame.size)) if (frame[i] > m) m = frame[i]
    return if (m == -Float.MAX_VALUE) -120f else m
}

/** 线性幅度 → dB，供 waterfall 与电平表共用。P2 接 native 时可能直接给 dB。 */
fun linearToDb(v: Float): Float = if (v <= 0f) -120f else (20.0 * ln(v.toDouble()) / ln(10.0)).toFloat()

/** 把 dBFS 归一化到 0..1，用于音量条/电平表。 */
fun normalizeDb(db: Float, floorDb: Float, ceilingDb: Float): Float =
    ((db - floorDb) / (ceilingDb - floorDb)).coerceIn(0f, 1f)

internal fun FloatArray.min(): Float {
    var m = Float.MAX_VALUE
    for (v in this) if (v < m) m = v
    return m
}

internal fun FloatArray.max(): Float {
    var m = -Float.MAX_VALUE
    for (v in this) if (v > m) m = v
    return m
}

/** 取近似的中位噪声底，用于自动缩放与"噪声底"显示。 */
fun estimateFloor(frame: FloatArray): Float {
    if (frame.isEmpty()) return -110f
    val sorted = frame.copyOf()
    sorted.sort()
    return sorted[(sorted.size * 0.15f).toInt().coerceIn(0, sorted.size - 1)]
}

/** 频率步进的档位表，调谐条与设置共用。 */
val STEP_STEPS_HZ: List<Long> = listOf(
    1L, 10L, 100L, 1_000L, 5_000L, 10_000L, 12_500L, 25_000L,
    100_000L, 500_000L, 1_000_000L
)

fun stepLabel(hz: Long): String = when {
    hz >= 1_000_000 -> "${hz / 1_000_000} MHz"
    hz >= 1_000 -> "${hz / 1_000} kHz"
    else -> "$hz Hz"
}

/** 把频率对齐到步进网格。 */
fun snapToStep(hz: Long, step: Long): Long = if (step <= 0) hz else (hz / step) * step

/** 常用跨度预设。 */
val SPAN_PRESETS_HZ: List<Long> = listOf(
    50_000L, 200_000L, 500_000L, 1_000_000L, 2_400_000L,
    5_000_000L, 10_000_000L, 20_000_000L
)

internal fun clampSpan(span: Long): Long = max(1_000L, min(span, 40_000_000L))
