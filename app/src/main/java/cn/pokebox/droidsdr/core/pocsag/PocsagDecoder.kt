package cn.pokebox.droidsdr.core.pocsag

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 一条解出来的 POCSAG 消息。
 *
 * [address] 是 21 位 CAP code（寻呼号）；[function] 是地址码里的 2 位功能位，
 * 寻呼台常用它区分"只响/数字/文字"。同一寻呼号可能连发多条，按时间顺序列。
 */
data class PocsagMessage(
    val timestampMs: Long,
    val address: Int,
    val function: Int,
    val text: String,
    /** true = BCD 数字寻呼，false = 7bit ASCII 文字。 */
    val numeric: Boolean,
    val baud: Int,
    /** 铁路 LBJ 报文解析结果；普通寻呼为 null。 */
    val railway: RailwayInfo? = null,
    /**
     * 载荷的十六进制（按字符归一后的逻辑值），排查格式用。
     *
     * 线上每个 4 bit 字符是**低位先行**发送的，这里已折成正常的 nibble 值，
     * 所以 `D` 表示字符值 13，而不是线上看到的 `B`。
     */
    val rawHex: String = ""
)

/**
 * POCSAG 解码器。
 *
 * 输入是 NFM 解调后的音频（48 kHz 单声道取左声道），输出是解出来的消息。
 *
 * 处理分三段：
 * 1. 突发检测：按块算 RMS，高于噪声底就攒进缓冲，静音超过 120 ms 认为一次发射结束；
 * 2. 位同步：POCSAG 是 NRZ，按 512/1200/2400 三种速率、每个亚样本相位各切一遍，
 *    在切出的位流里找同步字；找到就用 BCH 校验兜底，避免相位猜错时误判；
 * 3. 码字解码：BCH(31,21) + 偶校验，允许纠正 2 bit，再按地址码/消息码拼内容。
 *
 * 不做实时流式跟踪：一次发射最多几秒，攒完再解，实现简单且不受时钟漂移影响
 * （晶振差几 ppm 在 2 秒内远小于半位）。
 */
class PocsagDecoder(private val sampleRate: Int = 48000) {

    companion object {
        /** 同步码字，每个 batch 开头一个。 */
        const val SYNC = 0x7CD215D8.toInt()
        const val IDLE = 0x7A89C197.toInt()

        /** BCH(31,21) 生成多项式 x^10+x^9+x^8+x^6+x^5+x^3+1。 */
        private const val GENERATOR = 0x769

        /** 三种标准速率，先试常用的 1200。 */
        val BAUDS = intArrayOf(1200, 512, 2400)

        /** 数字寻呼字符表（下标 = 归一后的字符值）。0xC 是空格，0xD 是"未知"横线。 */
        const val NUMERIC = "0123456789*U -]["

        private const val HEX = "0123456789ABCDEF"

        /** 一次发射最长记 3 秒（1200 bps 下约 3600 bit，远超一条消息）。 */
        private const val MAX_SECONDS = 3.0
        /** 静音多久算一次发射结束。 */
        private const val QUIET_MS = 120
        /** 突发阈值下限（int16 幅度），低于它当噪声。 */
        private const val MIN_PEAK = 260.0
    }

    /** 采集缓冲（已转成 float，去掉直流）。 */
    private val buf = FloatArray((sampleRate * MAX_SECONDS).toInt())
    private var len = 0
    private var quietSamples = 0
    private var noise = 0.0
    private var active = false

    /** 最近一次解码使用的速率，界面显示用。 */
    var lastBaud: Int = 0
        private set

    fun reset() {
        len = 0
        quietSamples = 0
        active = false
    }

    /**
     * 喂一块音频（交错立体声 int16，取左声道）。
     * 解出新消息就追加到 [out]，返回是否有新增。
     */
    fun feed(pcm: ShortArray, frames: Int, out: MutableList<PocsagMessage>): Boolean {
        if (frames <= 0) { return false }
        var produced = false

        var sum = 0.0
        for (i in 0 until frames) {
            val v = pcm[2 * i].toDouble()
            sum += v * v
        }
        val rms = sqrt(sum / frames)

        val quietLimit = (sampleRate * QUIET_MS / 1000.0).toInt()
        val threshold = maxOf(noise * 3.0, MIN_PEAK)

        if (rms < threshold) {
            // 静音：更新噪声底，若正在收就累计静音时长
            noise = noise * 0.95 + rms * 0.05
            if (active) {
                quietSamples += frames
                append(pcm, frames)
                if (quietSamples >= quietLimit) {
                    produced = decodeSegment(out)
                    reset()
                }
            }
            return produced
        }

        if (!active) { active = true; len = 0; quietSamples = 0 }
        append(pcm, frames)
        // 收太长（比如信道一直有噪声）就截断，避免缓冲溢出
        if (len >= buf.size) {
            produced = decodeSegment(out) || produced
            reset()
        }
        return produced
    }

    private fun append(pcm: ShortArray, frames: Int) {
        val n = minOf(frames, buf.size - len)
        if (n <= 0) { return }
        for (i in 0 until n) { buf[len + i] = pcm[2 * i].toFloat() }
        len += n
    }

    // ---------------------------------------------------------------- 解码

    private fun decodeSegment(out: MutableList<PocsagMessage>): Boolean {
        if (len < (sampleRate * 0.05).toInt()) { return false }

        // 直流用均值去掉：NRZ 的 0/1 大致平衡，均值就是判决门限
        var sum = 0.0
        for (i in 0 until len) { sum += buf[i] }
        val thr = (sum / len).toFloat()

        var found = false
        for (baud in BAUDS) {
            val sps = sampleRate.toDouble() / baud
            val phases = sps.roundToInt().coerceAtLeast(1)
            val bits = IntArray((len / sps).toInt() + 8)
            for (invert in intArrayOf(0, 1)) {
                var hit = false
                for (phase in 0 until phases) {
                    val n = sliceBits(phase.toDouble(), sps, thr, bits, invert == 1)
                    val at = findSync(bits, n)
                    if (at < 0) { continue }
                    val msgs = decodeFrom(bits, n, at, baud)
                    if (msgs.isEmpty()) { continue }
                    out.addAll(msgs)
                    lastBaud = baud
                    found = true
                    hit = true
                    break   // 这个速率已对上，不用再试其它相位
                }
                if (hit) { break }
            }
        }
        return found
    }

    /**
     * 按给定相位与每比特样本数切出位流，返回位数。
     *
     * [invert] 处理极性：标准里逻辑 0 是正频偏，但鉴频器最终输出到音频的
     * 极性取决于整条链路（USB 采样、解调器实现），实际可能反相。两种都试。
     */
    private fun sliceBits(phase: Double, sps: Double, thr: Float, bits: IntArray, invert: Boolean): Int {
        var n = 0
        var pos = phase
        while (pos < len - 1 && n < bits.size) {
            val idx = pos.toInt()
            val one = buf[idx] > thr
            bits[n++] = if (one != invert) 1 else 0
            pos += sps
        }
        return n
    }

    /** 在位流里找同步字，允许 1 bit 误差；返回同步字结束后的位置，找不到返回 -1。 */
    private fun findSync(bits: IntArray, n: Int): Int {
        if (n < 32) { return -1 }
        var w = 0
        for (i in 0 until 32) { w = (w shl 1) or bits[i] }
        var best = -1
        var bestDist = 3
        for (i in 32 until n) {
            if (w == SYNC) { return i }
            val d = Integer.bitCount(w xor SYNC)
            if (d < bestDist) { bestDist = d; best = i }
            w = (w shl 1) or bits[i]
            if (w == SYNC) { return i + 1 }
        }
        // 只认 1 bit 误差：再多基本是噪声凑巧撞上的
        return if (bestDist <= 1 && best > 0) best else -1
    }

    /**
     * 从同步字之后开始解 batch。
     *
     * 一个 batch = 16 个码字（8 帧 × 2）；后面紧跟的如果还是同步字就继续下一个 batch。
     */
    private fun decodeFrom(bits: IntArray, n: Int, syncEnd: Int, baud: Int): List<PocsagMessage> {
        val result = mutableListOf<PocsagMessage>()
        var pos = syncEnd
        var address = -1
        var function = 0
        val payload = StringBuilder()

        fun flush() {
            if (address < 0 || payload.isEmpty()) { address = -1; payload.setLength(0); return }
            val hex = payload.toString()
            // 铁路寻呼号一律按数字解：它们的载荷就是 BCD 文本，
            // 交给"可打印字符够多就当 ASCII"的启发式判断只会把数字串读成乱码。
            val text = decodeText(hex, RailwayLbj.isRailway(address))
            result.add(
                PocsagMessage(
                    timestampMs = System.currentTimeMillis(),
                    address = address,
                    function = function,
                    text = text.text,
                    numeric = text.numeric,
                    baud = baud,
                    railway = RailwayLbj.parse(address, hex, text.text),
                    rawHex = hex
                )
            )
            payload.setLength(0)
        }

        var guard = 0
        // 码字在 batch 里的槽位（0..15）：地址的低 3 位就是"帧号 = 槽位 / 2"
        var slot = 0
        while (pos + 32 <= n && guard++ < 64) {
            val raw = readWord(bits, pos)
            pos += 32

            if (raw == SYNC) { slot = 0; continue }
            if (raw == IDLE) { flush(); address = -1; slot++; continue }

            val cw = correct(raw) ?: run {
                // 纠不动的码字：多半是误锁，收尾退出
                flush(); address = -1
                return result
            }

            if ((cw ushr 31) == 0) {
                // 地址码：18 位地址 + 2 位功能；低 3 位由它在 batch 里的帧号补上
                flush()
                val frame = (slot % 16) / 2
                address = (((cw ushr 13) and 0x3FFFF) shl 3) or frame
                function = (cw ushr 11) and 0x3
            } else {
                if (address >= 0) {
                    // 20 bit 数据段按 5 个 4 bit 字符发送，每个字符**低位先行**。
                    // 按 MSB 直接切 nibble 会把每个字符的比特顺序弄反：
                    // "----- --- -----" 会读成 "BBBBB3BBB3BBBBB"，一位都不对。
                    payload.append(logicalChars(cw ushr 11))
                }
            }
            slot++
        }
        flush()
        return result
    }

    private fun readWord(bits: IntArray, at: Int): Int {
        var w = 0
        for (i in 0 until 32) { w = (w shl 1) or bits[at + i] }
        return w
    }

    /** 纠最多 2 bit 错误；纠不动返回 null。 */
    private fun correct(raw: Int): Int? {
        if (valid(raw)) { return raw }
        for (a in 1..31) {
            val w = raw xor (1 shl a)
            if (valid(w)) { return w }
        }
        for (a in 1..31) {
            for (b in (a + 1)..31) {
                val w = raw xor (1 shl a) xor (1 shl b)
                if (valid(w)) { return w }
            }
        }
        return null
    }

    /** 偶校验 + BCH 余数都为 0 才算合法。 */
    private fun valid(w: Int): Boolean {
        var ones = 0
        for (i in 1..31) { if ((w ushr i) and 1 == 1) { ones++ } }
        if (ones and 1 != (w and 1)) { return false }

        var rem = (w ushr 11) and 0x1FFFFF      // 21 位信息
        rem = rem shl 10
        for (i in 30 downTo 10) {
            if ((rem ushr i) and 1 == 1) { rem = rem xor (GENERATOR shl (i - 10)) }
        }
        return (rem and 0x3FF) == ((w ushr 1) and 0x3FF)
    }

    /**
     * 把一个码字的 20 bit 数据段折成 5 个字符值（nibble），按字符归一。
     *
     * 每个字符 4 bit 低位先行，所以线上最先到达的那一位是这个字符的最低位。
     * 归一后 `D` 才是字符值 13（数字寻呼里表示"未知"的横线）。
     */
    internal fun logicalChars(data: Int): String {
        val sb = StringBuilder(5)
        for (g in 0 until 5) {
            val top = 19 - g * 4
            var v = 0
            for (b in 0 until 4) { v = v or (((data ushr (top - b)) and 1) shl b) }
            sb.append(HEX[v])
        }
        return sb.toString()
    }

    /**
     * 载荷解码。
     *
     * 数字与文字两种格式没有标志位区分，只能靠内容判断，而且两边都"能解"：
     * 数字载荷按文字解会得到几个零散字母（`8881234` → `1H!L`），文字载荷按数字解
     * 会掺进括号和点。所以不只看可打印比例，而是比较两种结果的自洽程度：
     * 数字报文只会出现数字、空格和横线；一旦出现括号/点/紧急符，就说明它其实
     * 是文字被当成数字读了。
     */
    private fun decodeText(hex: String, numericOnly: Boolean): DecodedText {
        if (hex.isEmpty()) { return DecodedText("", true) }

        val num = numericText(hex)
        if (numericOnly) { return DecodedText(num, true) }

        val alpha = alphaText(hex)
        val letters = alpha.count { it in 'A'..'Z' || it in 'a'..'z' }
        val alphaScore = (letters + alpha.count { it == ' ' }).toFloat() / alpha.length.coerceAtLeast(1)
        val numJunk = num.any { it == '*' || it == ']' || it == '[' || it == 'U' }

        // 四个以上字母且以字母/空格为主，基本就是文字报文；
        // 字母少但数字结果里混进了括号和点，那也是文字被当成数字读了。
        val alphaLike = (letters >= 4 && alphaScore >= 0.6f) ||
            (letters > 0 && numJunk && alphaScore >= 0.5f)
        return if (alphaLike) DecodedText(alpha, false) else DecodedText(num, true)
    }

    /** 数字寻呼字符表：0-9 数字，0xA '.', 0xB 紧急 U，0xC 空格，0xD 横线，0xE/0xF 括号。 */
    private fun numericText(hex: String): String {
        val sb = StringBuilder(hex.length)
        for (ch in hex) { sb.append(NUMERIC[Character.digit(ch, 16)]) }
        return sb.toString().trim()
    }

    /** 7 bit ASCII，同样是字符低位先行，且可跨码字边界。控制字符直接丢掉。 */
    private fun alphaText(hex: String): String {
        val sb = StringBuilder(hex.length)
        var acc = 0
        var accBits = 0
        for (ch in hex) {
            val v = Character.digit(ch, 16)
            for (b in 0 until 4) {
                acc = acc or (((v ushr b) and 1) shl accBits)
                if (++accBits == 7) {
                    val c = acc and 0x7F
                    acc = 0
                    accBits = 0
                    if (c == 0x04) { return sb.toString().trim() }   // EOT
                    if (c in 0x20..0x7E) { sb.append(c.toChar()) }
                }
            }
        }
        return sb.toString().trim()
    }

    private data class DecodedText(val text: String, val numeric: Boolean)
}

/**
 * 一次发射的快速探测：给录音回放/离线分析用。
 * 返回解出的消息，不改动内部状态。
 */
fun decodePocsagBuffer(pcm: ShortArray, frames: Int, sampleRate: Int = 48000): List<PocsagMessage> {
    val d = PocsagDecoder(sampleRate)
    val out = mutableListOf<PocsagMessage>()
    var i = 0
    val chunk = 2048
    while (i < frames) {
        val n = minOf(chunk, frames - i)
        val slice = ShortArray(n * 2)
        System.arraycopy(pcm, i * 2, slice, 0, n * 2)
        d.feed(slice, n, out)
        i += n
    }
    // 收尾：补够 120 ms 以上的静音才会触发解码
    val tail = ShortArray(4096)
    repeat(4) { d.feed(tail, 2048, out) }
    return out
}
