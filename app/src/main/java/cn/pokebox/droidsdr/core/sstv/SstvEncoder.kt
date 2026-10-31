package cn.pokebox.droidsdr.core.sstv

import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 图像 → 音频（SSTV 发射信号）。**流式**：一次只产生调用方要的那一段。
 *
 * 不一次性生成整段是有原因的：Scottie DX 一幅要 4 分半，48 kHz 单声道 float
 * 是 52 MB；发射时按 20 ms 一块推给 native，根本没必要先落一整个大数组。
 * 同一份流既用于实时发射，也用于导出 WAV，两条路走的是一模一样的样本。
 *
 * 相位在整段传输里连续累加：分段切换只改频率、不改相位，
 * 否则每个像素边界都会"啪"一下，接收端把它当成噪声，行同步就废了。
 */
class SstvEncoder(
    val mode: SstvMode,
    private val image: SstvImage,
    val rate: Int = 48_000,
    private val amplitude: Float = 0.85f
) {

    companion object {
        /** 同步脉冲结束到下一行开始之间的余量：留一点尾巴，接收端不会把最后一像素截掉。 */
        private const val TAIL_MS = 300.0

        /**
         * 引导音时长：**标准值，不要改**。
         *
         * 这段和 VIS 头是整个 SSTV 的互通契约，与任何第三方解码器（MMSSTV、
         * 手机上的 SSTV Encoder、Robot36…）都按这个来。为了让本机自环好看一点
         * 而拉长它，等于把"能不能被别人收到"换掉，绝对不划算。
         *
         * 接收端的 AGC/降噪收敛问题只能在接收侧解决（增益、音源、缓冲），
         * 不能靠改发射格式。
         */
        private const val LEADER_MS = 300.0
        private const val BREAK_MS = 10.0
        private const val BIT_MS = 30.0

        /** 每个扫描段的样本数（按模式表算一次，之后全程复用）。 */
        fun segmentSamples(mode: SstvMode, rate: Int): IntArray =
            IntArray(mode.segments.size) {
                (mode.segments[it].durMs * rate / 1000.0).roundToInt().coerceAtLeast(1)
            }
    }

    private val segSamples = segmentSamples(mode, rate)

    // 下面这三个必须声明在 header 之前：Kotlin 按**声明顺序**初始化属性，
    // 而 buildHeader() 要用 inc、并且要把结束相位写回 phase。
    // 声明在后面的话，buildHeader 里读到的 inc 是 0，VIS 头会变成一整段静音
    // （听着像"没声音"，实际是频率增量恒为 0，sin 一直是 0）。
    private val inc = 2.0 * PI / rate
    private var phase = 0.0
    private val header: FloatArray = buildHeader()

    private val headerSamples get() = header.size
    private val bodySamples: Long =
        segSamples.sumOf { it.toLong() } * mode.syncsPerImage
    private val tailSamples: Int = (TAIL_MS * rate / 1000.0).roundToInt()

    val totalSamples: Long = headerSamples + bodySamples + tailSamples

    /** 空中时长（秒），面板上直接显示。 */
    val durationSec: Double get() = totalSamples.toDouble() / rate

    private var headerPos = 0
    private var line = 0
    private var seg = 0
    private var segPos = 0
    private var tailPos = 0


    /** 已经产出的样本数，用于进度。 */
    var produced: Long = 0
        private set

    fun reset() {
        headerPos = 0
        line = 0
        seg = 0
        segPos = 0
        tailPos = 0
        phase = 0.0
        produced = 0
    }

    /**
     * 把接下来的样本写进 [out]，返回写入个数；返回 0 表示整段发完了。
     */
    fun read(out: FloatArray, max: Int): Int {
        var n = 0
        while (n < max) {
            if (headerPos < header.size) {
                val take = minOf(max - n, header.size - headerPos)
                System.arraycopy(header, headerPos, out, n, take)
                headerPos += take
                n += take
                produced += take
                continue
            }
            if (line >= mode.syncsPerImage) {
                // 最后一行发完就静音收尾——标准发射就是这样，不额外补任何符号。
                // 末行靠接收侧的"排程解码"解出：同步之后 lineMs 到点即画，
                // 不需要再来一个同步脉冲（那是自创符号，会污染空中接口）。
                if (tailPos >= tailSamples) break
                val take = minOf(max - n, tailSamples - tailPos)
                java.util.Arrays.fill(out, n, n + take, 0f)
                tailPos += take
                n += take
                produced += take
                continue
            }

            val s = mode.segments[seg]
            val len = segSamples[seg]
            val remain = len - segPos
            val take = minOf(max - n, remain)

            if (!s.comp.isScan) {
                val f = when (s.comp) {
                    SstvComp.SYNC -> SstvMode.FREQ_SYNC
                    else -> SstvMode.FREQ_BLACK
                }
                emitTone(out, n, take, f)
            } else {
                // PD 一次同步发两行：行号 = line × 2 + row。
                // 写成 line + row 会让相邻两行重叠一行（0,1 / 1,2 / 2,3），
                // 整幅图纵向压扁一半——而每行内部完全正确，特别难看出来。
                val y = line * mode.linesPerSync + s.row
                val w = mode.width
                val f0 = SstvMode.FREQ_BLACK
                val span = SstvMode.FREQ_WHITE - f0
                for (i in 0 until take) {
                    val p = segPos + i
                    val x = (p.toLong() * w / len).toInt().coerceAtMost(w - 1)
                    val comp = component(s.comp, x, y.coerceAtMost(mode.height - 1))
                    emitTone(out, n + i, 1, f0 + comp * span / 255.0)
                }
            }

            n += take
            segPos += take
            produced += take
            if (segPos >= len) {
                segPos = 0
                seg++
                if (seg >= mode.segments.size) {
                    seg = 0
                    line++
                }
            }
        }
        return n
    }

    private fun emitTone(out: FloatArray, offset: Int, count: Int, freq: Double) {
        val step = freq * inc
        var p = phase
        for (i in 0 until count) {
            p += step
            if (p > 2.0 * PI) p -= 2.0 * PI
            out[offset + i] = (amplitude * sin(p)).toFloat()
        }
        phase = p
    }

    private fun component(comp: SstvComp, x: Int, y: Int): Int {
        val c = image.argb[y * mode.width + x]
        return when (comp) {
            SstvComp.RED -> (c shr 16) and 0xFF
            SstvComp.GREEN -> (c shr 8) and 0xFF
            SstvComp.BLUE -> c and 0xFF
            SstvComp.Y -> SstvImage.luma(c)
            SstvComp.U -> SstvImage.chromaU(c)
            SstvComp.V -> SstvImage.chromaV(c)
            // Robot 36：偶数行发 V、奇数行发 U（标准如此，接收端按行号配对）
            SstvComp.CHROMA -> if (y % 2 == 0) SstvImage.chromaV(c) else SstvImage.chromaU(c)
            else -> 0
        }
    }

    /**
     * VIS 头：1900 Hz 引导 → 1200 Hz 间隔 → 1900 Hz 引导 → 起始位 → 7 位数据 + 校验 → 停止位。
     *
     * 7 位是 LSB 先发，校验位是**偶校验**（含校验位在内 1 的个数为偶数）——
     * 这两点抄错任何一个，接收端都会"识别到模式但模式号不对"，比完全收不到更难查。
     */
    private fun buildHeader(): FloatArray {
        val samples = ArrayList<Float>(headerSamplesEstimate())
        var ph = 0.0
        fun tone(ms: Double, freq: Double) {
            val n = (ms * rate / 1000.0).roundToInt()
            val step = freq * inc
            repeat(n) {
                ph += step
                if (ph > 2.0 * PI) ph -= 2.0 * PI
                samples.add((amplitude * sin(ph)).toFloat())
            }
        }

        tone(LEADER_MS, SstvMode.FREQ_LEADER)
        tone(BREAK_MS, SstvMode.FREQ_SYNC)
        tone(LEADER_MS, SstvMode.FREQ_LEADER)
        tone(BIT_MS, SstvMode.FREQ_SYNC)          // 起始位恒为 1200

        var parity = 0
        for (i in 0 until 7) {
            val bit = (mode.vis shr i) and 1
            parity = parity xor bit
            tone(BIT_MS, if (bit == 1) SstvMode.FREQ_VIS_ONE else SstvMode.FREQ_VIS_ZERO)
        }
        tone(BIT_MS, if (parity == 1) SstvMode.FREQ_VIS_ONE else SstvMode.FREQ_VIS_ZERO)
        tone(BIT_MS, SstvMode.FREQ_SYNC)          // 停止位
        // 相位接着往下走：VIS 尾与第一行同步之间不留"复位点"
        phase = ph
        return samples.toFloatArray()
    }

    private fun headerSamplesEstimate(): Int =
        ((LEADER_MS * 2 + BREAK_MS + BIT_MS * 9) * rate / 1000.0).toInt() + 16
}
