package cn.pokebox.droidsdr.core

import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 瀑布图环形缓冲。
 *
 * 刻意不走 Flow / State：瀑布每秒写 20–30 行、每行 1024–16384 字节，
 * 每行都触发一次状态更新会让 Compose 把整棵树重组 20 次/秒。
 * 这里用「共享可变缓冲 + 绘制循环主动拉取」的模型。
 */
class WaterfallBuffer(val bins: Int, val maxRows: Int) {

    private val rows = Array(maxRows) { ByteArray(bins) }
    /**
     * 每行的墙钟时间（epoch ms）。
     *
     * 时间刻度必须按"这一行是什么时候产生的"来标，而不是用"行号 ÷ 当前速率"倒推：
     * 速率抖一下，标签就会相对图像漂移，看着像瀑布上的信号和标签对不齐。
     */
    private val times = LongArray(maxRows)
    /**
     * 每行写入时使用的 dB 量程。
     *
     * 像素字节是按当时的 floor/ceil 归一化的；只存字节的话，用户之后拖 Min/Max
     * 就只能影响新行，历史瀑布亮度不会跟着变。
     * 记住每行原有量程，就能在绘制时把历史行重新映射到当前量程。
     */
    private val floors = FloatArray(maxRows)
    private val ceils = FloatArray(maxRows)
    private var head = 0
    private var filled = 0

    /** 累积行计数，UI 用它判断是否有新数据需要滚动。 */
    @Volatile
    var totalPushed: Long = 0L
        private set

    @Synchronized
    fun push(line: ByteArray, floorDb: Float, ceilingDb: Float) {
        val dst = rows[head]
        val n = min(line.size, bins)
        System.arraycopy(line, 0, dst, 0, n)
        if (n < bins) java.util.Arrays.fill(dst, n, bins, 0.toByte())
        times[head] = System.currentTimeMillis()
        floors[head] = floorDb
        ceils[head] = ceilingDb
        head = (head + 1) % maxRows
        if (filled < maxRows) filled++
        totalPushed++
    }

    @Synchronized
    fun rowCount(): Int = filled

    /**
     * 取第 index 行（0 = 最旧，rowCount-1 = 最新）。
     * 返回内部数组引用以保证零分配；调用方必须在同一帧内用完。
     */
    @Synchronized
    fun row(index: Int): ByteArray {
        require(index in 0 until filled) { "row $index out of range $filled" }
        val start = if (filled < maxRows) 0 else head
        return rows[(start + index) % maxRows]
    }

    /** 第 index 行的推送时间（与 [row] 同一套下标：0 = 最旧）。 */
    @Synchronized
    fun timeAt(index: Int): Long {
        if (filled <= 0) return 0L
        val start = if (filled < maxRows) 0 else head
        return times[(start + index) % maxRows]
    }

    /**
     * 把第 [index] 行重新映射到当前量程，并按组取最大值压到 [out]。
     *
     * 这一步是历史瀑布跟随 Min/Max 变化的关键：原始像素先还原成写入时的 dB，
     * 再用当前 floor/ceil 量化。这样不必保存原始 float FFT，
     * 内存只有字节缓冲加每行两个 float。
     *
     * 调用方持锁期间完成，避免环形缓冲刚好回绕时读到另一行的量程。
     */
    @Synchronized
    fun renderLine(
        index: Int,
        group: Int,
        targetFloorDb: Float,
        targetCeilDb: Float,
        out: ByteArray
    ) {
        require(index in 0 until filled) { "row $index out of range $filled" }
        val start = if (filled < maxRows) 0 else head
        val slot = (start + index) % maxRows
        val src = rows[slot]
        val srcFloor = floors[slot]
        val srcCeil = ceils[slot]
        val targetSpan = (targetCeilDb - targetFloorDb).coerceAtLeast(1f)
        val sameScale = kotlin.math.abs(srcFloor - targetFloorDb) < 0.01f &&
            kotlin.math.abs(srcCeil - targetCeilDb) < 0.01f
        val cols = out.size

        if (group <= 1 && cols >= bins) {
            if (sameScale) {
                System.arraycopy(src, 0, out, 0, bins)
                return
            }
            for (i in 0 until bins) {
                out[i] = remapByte(src[i], srcFloor, srcCeil, targetFloorDb, targetSpan)
            }
            return
        }

        for (j in 0 until cols) {
            val from = (j.toLong() * bins / cols).toInt()
            val to = (((j + 1).toLong() * bins / cols).toInt()).coerceAtLeast(from + 1)
                .coerceAtMost(bins)
            var best = 0
            for (i in from until to) {
                val v = if (sameScale) {
                    src[i].toInt() and 0xFF
                } else {
                    remapByte(src[i], srcFloor, srcCeil, targetFloorDb, targetSpan).toInt() and 0xFF
                }
                if (v > best) best = v
            }
            out[j] = best.toByte()
        }
    }

    private fun remapByte(
        value: Byte,
        srcFloor: Float,
        srcCeil: Float,
        targetFloor: Float,
        targetSpan: Float
    ): Byte {
        val oldDb = srcFloor + (value.toInt() and 0xFF) / 255f * (srcCeil - srcFloor)
        val v = ((oldDb - targetFloor) / targetSpan * 255f).roundToInt().coerceIn(0, 255)
        return v.toByte()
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
 * dB → 瀑布灰度。
 *
 * 映射区间必须与频谱曲线共用同一组 floor/ceil，否则同一条信号在曲线上是"强"、
 * 在瀑布上却是"弱"，用户无法用它判断信号。
 */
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

    /**
     * 把 [frame]（bins 个点）压成 [out]（更少的列），每组取**最大值**。
     *
     * 取最大而不是平均：平均会把窄带信号摊薄，瀑布上一条 12.5 kHz 的载波
     * 压成 2048 列后就只剩一层淡影。
     */
    fun lineDown(frame: FloatArray, floorDb: Float, ceilingDb: Float, out: ByteArray): ByteArray {
        val n = out.size
        if (n <= 0) return out
        if (frame.size <= n) {
            for (i in frame.indices) out[i] = toByte(frame[i], floorDb, ceilingDb)
            return out
        }
        for (j in 0 until n) {
            val from = (j.toLong() * frame.size / n).toInt()
            val to = (((j + 1).toLong() * frame.size / n).toInt()).coerceAtLeast(from + 1)
                .coerceAtMost(frame.size)
            var m = -Float.MAX_VALUE
            for (i in from until to) if (frame[i] > m) m = frame[i]
            out[j] = toByte(m, floorDb, ceilingDb)
        }
        return out
    }
}

/** 供 UI 显示信号强度用的峰值提取。 */
fun peakDb(frame: FloatArray, from: Int = 0, to: Int = frame.size): Float {
    var m = -Float.MAX_VALUE
    for (i in from until min(to, frame.size)) if (frame[i] > m) m = frame[i]
    return if (m == -Float.MAX_VALUE) -140f else m
}

/** 线性幅度 → dB。 */
fun linearToDb(v: Float): Float = if (v <= 0f) -140f else (20.0 * ln(v.toDouble()) / ln(10.0)).toFloat()

/** 把 dB 归一化到 0..1，用于电平条。 */
fun normalizeDb(db: Float, floorDb: Float, ceilingDb: Float): Float =
    ((db - floorDb) / (ceilingDb - floorDb)).coerceIn(0f, 1f)

/** 自动量程的安全边界。 */
private const val AUTO_FLOOR_MIN = -170f
private const val AUTO_FLOOR_MAX = -15f
private const val AUTO_CEIL_MAX = 15f
private const val AUTO_MIN_SPAN_DB = 30f
private const val AUTO_MAX_SPAN_DB = 90f

/**
 * 自动量程的结果。
 *
 * 除了边界还带出曲线的最高/最低点：调用方要靠 [peakDb] 判断信号是否已经
 * 顶出上边界（这时要立刻扩量程），靠 [lowDb] 判断是否掉出下边界。
 */
data class AutoRange(
    val floorDb: Float,
    val ceilDb: Float,
    val peakDb: Float,
    val lowDb: Float
)

/**
 * 自动量程：底边贴着曲线上最低处，顶边取最高峰之上 [headroomDb]。
 *
 * 固定上下限（比如 0…−80）时噪声只占中间窄窄一条，上下各空一大截，
 * 弱信号在瀑布上就分不出来。这里让量程跟着内容走。
 *
 * **统计范围是整个采样带宽，不是可见视图**：缩放只是为了放大看细节，
 * 量程若跟着视图变，一放大画面就整体变亮、缩回去又变暗，
 * 等于把"放大"偷偷变成了"改对比度"。
 *
 * **必须按"每列最大值"来算**，不能用原始 bin 的分位数：曲线是逐列取 max 后的折线，
 * 一个屏幕列通常压着几十个 bin，列最大值比 bin 中位数高出十几 dB。
 * 拿 bin 分位数定底边，曲线就会被压到屏幕下方三分之一处甚至贴底。
 */
fun autoRangeDb(
    frame: FloatArray,
    columns: Int = 2048,
    headroomDb: Float = 10f,
    floorMarginDb: Float = 1.5f,
    minSpanDb: Float = AUTO_MIN_SPAN_DB,
    maxSpanDb: Float = AUTO_MAX_SPAN_DB
): AutoRange {
    val n = frame.size
    if (n < 2) return AutoRange(-100f, -20f, -100f, -100f)
    val width = n
    val cols = columns.coerceIn(2, width)

    // 按绘制时的同一规则压列：每列取 bin 最大值
    val colMax = FloatArray(cols)
    for (j in 0 until cols) {
        val a = (j.toLong() * width / cols).toInt()
        val b = ((j + 1).toLong() * width / cols).toInt()
            .coerceAtLeast(a + 1).coerceAtMost(n)
        var m = -Float.MAX_VALUE
        for (i in a until b) if (frame[i] > m) m = frame[i]
        colMax[j] = m
    }
    colMax.sort()

    val lo = colMax[(cols * 0.01f).toInt().coerceIn(0, cols - 1)]
    val hi = colMax[cols - 1]

    var floor = (lo - floorMarginDb).coerceIn(AUTO_FLOOR_MIN, AUTO_FLOOR_MAX)
    var ceil = hi + headroomDb

    // 跨度先按内容定，再夹到安全区间：优先抬顶边（底边要贴着最低信号）
    if (ceil - floor < minSpanDb) ceil = floor + minSpanDb
    if (ceil - floor > maxSpanDb) floor = ceil - maxSpanDb

    ceil = ceil.coerceAtMost(AUTO_CEIL_MAX)
    floor = floor.coerceAtLeast(AUTO_FLOOR_MIN)
    // 夹取之后可能又不够宽，用底边兜一次
    if (ceil - floor < minSpanDb) floor = ceil - minSpanDb
    return AutoRange(floor, ceil, hi, lo)
}

fun stepLabel(hz: Long): String = when {
    hz >= 1_000_000 -> "${hz / 1_000_000} MHz"
    hz >= 1_000 && hz % 1_000 == 0L -> "${hz / 1_000} kHz"
    // 12.5 kHz 这类档位必须保留小数，整除会显示成 12 kHz，误导用户
    hz >= 1_000 -> "${hz / 1_000.0} kHz"
    else -> "$hz Hz"
}

/** 把频率对齐到步进网格。 */
fun snapToStep(hz: Long, step: Long): Long = if (step <= 0) hz else (hz / step) * step

/**
 * 显示窗口跨度限制：最小 1 kHz，最大硬件带宽。
 *
 * 下限取 1 kHz：再小就只剩几个 FFT bin，曲线全是噪声起伏。
 * 下限若按 `max(2000, sr/512)` 取，在 20 MS/s 下会变成 39 kHz，
 * 即使用户把 FFT 调到 65536 也无法贴到载波上看。
 */
fun clampSpan(span: Long, sampleRate: Int): Long {
    val minSpan = 1_000L.coerceAtMost(sampleRate.toLong())
    return span.coerceIn(minSpan, sampleRate.toLong())
}

fun clampHz(hz: Long, lo: Long, hi: Long): Long = max(lo, min(hz, hi))
