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
    private var head = 0
    private var filled = 0

    /** 累积行计数，UI 用它判断是否有新数据需要滚动。 */
    @Volatile
    var totalPushed: Long = 0L
        private set

    @Synchronized
    fun push(line: ByteArray) {
        val dst = rows[head]
        val n = min(line.size, bins)
        System.arraycopy(line, 0, dst, 0, n)
        if (n < bins) java.util.Arrays.fill(dst, n, bins, 0.toByte())
        times[head] = System.currentTimeMillis()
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
     * 压成 2048 列后就只剩一层淡影。SDR++ 的 doZoom 同样取峰值。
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

/**
 * 估计噪声底：取 15% 分位。
 *
 * 用分位数而不是最小值：最小值会被单点毛刺拉低，均值又被强信号抬高。
 * 15% 分位在"有若干窄带信号 + 大部分是噪声"的典型场景下稳定。
 *
 * **按步长抽样**再排序：65536 点时原来要 copyOf 一份 256 KB 再整体排序，
 * 每秒两次的 256 KB 分配足够把 GC 叫起来，而 GC 停顿会让 IQ 队列溢出
 * （16 MS/s 下队列只有 0.125 s）。抽到 ~4096 个点，分位数估计几乎没有变化。
 */
fun estimateFloor(frame: FloatArray): Float {
    if (frame.isEmpty()) return -110f
    val stride = (frame.size / 4096).coerceAtLeast(1)
    val n = (frame.size + stride - 1) / stride
    val samples = FloatArray(n)
    var k = 0
    var i = 0
    while (i < frame.size) {
        samples[k++] = frame[i]
        i += stride
    }
    samples.sort()
    val idx = (samples.size * 0.15f).toInt().coerceIn(0, samples.size - 1)
    return samples[idx]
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

/** 显示窗口跨度限制：不小于一个 bin 的 8 倍，不大于硬件带宽。 */
fun clampSpan(span: Long, sampleRate: Int): Long {
    val minSpan = max(2_000L, sampleRate / 512L)
    return span.coerceIn(minSpan, sampleRate.toLong())
}

fun clampHz(hz: Long, lo: Long, hi: Long): Long = max(lo, min(hz, hi))
