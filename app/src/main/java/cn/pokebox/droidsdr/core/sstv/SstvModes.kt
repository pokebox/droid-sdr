package cn.pokebox.droidsdr.core.sstv

/**
 * SSTV 模式表。
 *
 * 所有模式都能拆成同一件事：**一行 = 若干段，每段是固定音或扫描音**。
 * 时间以「同步脉冲结束那一刻」为 0 点（Scottie 的 G/B 在同步之前，所以是负的），
 * 因为同步脉冲的**后沿**是全表里最好认的基准——前沿前面可能是上一行的任意颜色。
 *
 * 编码按列表顺序发（列表本身就是传输顺序），解码则按绝对偏移取像素，
 * 两个方向共用同一张表，不会出现"能发的模式解不回来"。
 *
 * 时间参数来源：
 *  - J. L. Barber《Proposal for SSTV Mode Specifications》(Dayton, 2000)
 *  - olgamiller/SSTVEncoder2（Apache-2.0）各模式实现的逐段时长
 *  - xdsopl/robot36（0BSD）modes.rsh 的扫描行长度与偏移
 * 三者互相吻合的部分直接采用；PD160/PD290 的扫描行长度在 Dayton 表里写作
 * 804.416/937.28 ms，这里按同一算式（同步+前廊+4×扫描）反算，避免抄错。
 */
enum class SstvComp {
    /** 1200 Hz，行同步。 */
    SYNC,

    /** 1500 Hz，前廊（同步与扫描之间的黑电平）。 */
    PORCH,

    /** 1500 Hz，色分量之间的分隔。 */
    SEPARATOR,

    RED, GREEN, BLUE,

    /** 亮度。 */
    Y,

    /** 色度 R-Y。 */
    V,

    /** 色度 B-Y。 */
    U,

    /** Robot 36 的色度：偶数行发 V、奇数行发 U。 */
    CHROMA;

    val isScan: Boolean
        get() = this == RED || this == GREEN || this == BLUE ||
            this == Y || this == V || this == U || this == CHROMA
}

/**
 * 一个传输模式的扫描结构。
 *
 * `U`/`V`/`CHROMA` 的语义按 [family] 决定：
 *  - [SstvFamily.YUV]：一行一次同步，Y/V/U 三段；
 *  - [SstvFamily.ROBOT36]：一行一次同步，Y + 一个色分量（隔行交替）；
 *  - [SstvFamily.PD]：一次同步两行，Y/V/U/Y，色度纵向共用。
 */
enum class SstvFamily {
    /** Martin / Scottie / Wraase：逐行 RGB。 */
    RGB,

    /** Robot 72：逐行 YUV（4:4:0）。 */
    YUV,

    /** Robot 36：亮度每行、色度隔行。 */
    ROBOT36,

    /** PD 系：两行一组，色度纵向 2:1。 */
    PD
}

data class SstvSegment(
    val comp: SstvComp,
    /** 相对「同步结束」的起始毫秒数，可为负。 */
    val startMs: Double,
    val durMs: Double,
    /** PD 里第二个 Y 属于下一行。 */
    val row: Int = 0
) {
    val endMs: Double get() = startMs + durMs
}

data class SstvMode(
    val id: String,
    val label: String,
    val vis: Int,
    val width: Int,
    val height: Int,
    val family: SstvFamily,
    /** 一行（PD 为两行）占用的毫秒数。 */
    val lineMs: Double,
    val syncMs: Double,
    val segments: List<SstvSegment>
) {
    /** 一行里最早的符号时刻（Scottie 为负）。 */
    val lineStartMs: Double = segments.minOf { it.startMs }

    val scanSegments: List<SstvSegment> = segments.filter { it.comp.isScan }

    val linesPerSync: Int = if (family == SstvFamily.PD) 2 else 1

    val syncsPerImage: Int = height / linesPerSync

    /** 整幅图像的空中时间（不含 VIS 头）。 */
    val imageMs: Double = lineMs * syncsPerImage

    override fun toString(): String = label

    companion object {
        /** Robot 36 / 72 的行高是 240；其余 256（PD160 400、PD290 616）。 */
        private const val SYNC_MARTIN = 4.862
        private const val SYNC_SCOTTIE = 9.0
        private const val SYNC_PD = 20.0
        private const val SYNC_ROBOT = 9.0
        private const val SYNC_WRAASE = 5.5225

        private data class P(val comp: SstvComp, val durMs: Double, val row: Int = 0)

        /** 从 [startMs] 起依次排布，返回带绝对时间的段列表。 */
        private fun seq(startMs: Double, vararg parts: P): List<SstvSegment> {
            var t = startMs
            val out = ArrayList<SstvSegment>(parts.size)
            for (p in parts) {
                out += SstvSegment(p.comp, t, p.durMs, p.row)
                t += p.durMs
            }
            return out
        }

        private fun total(parts: List<SstvSegment>): Double =
            parts.maxOf { it.endMs } - parts.minOf { it.startMs }

        /** Martin：同步 → 前廊 → G → 分隔 → B → 分隔 → R → 尾分隔。 */
        private fun martin(id: String, label: String, vis: Int, scanMs: Double): SstvMode {
            val porch = 0.572
            val sep = 0.572
            val segs = seq(
                -SYNC_MARTIN,
                P(SstvComp.SYNC, SYNC_MARTIN),
                P(SstvComp.PORCH, porch),
                P(SstvComp.GREEN, scanMs), P(SstvComp.SEPARATOR, sep),
                P(SstvComp.BLUE, scanMs), P(SstvComp.SEPARATOR, sep),
                P(SstvComp.RED, scanMs), P(SstvComp.SEPARATOR, sep)
            )
            return SstvMode(id, label, vis, 320, 256, SstvFamily.RGB, total(segs), SYNC_MARTIN, segs)
        }

        /** Scottie：分隔 → G → 分隔 → B → **同步** → 前廊 → R（同步夹在行中间）。 */
        private fun scottie(id: String, label: String, vis: Int, scanMs: Double): SstvMode {
            val porch = 1.5
            val sep = 1.5
            val start = -(sep + scanMs + sep + scanMs + SYNC_SCOTTIE)
            val segs = seq(
                start,
                P(SstvComp.SEPARATOR, sep),
                P(SstvComp.GREEN, scanMs),
                P(SstvComp.SEPARATOR, sep),
                P(SstvComp.BLUE, scanMs),
                P(SstvComp.SYNC, SYNC_SCOTTIE),
                P(SstvComp.PORCH, porch),
                P(SstvComp.RED, scanMs)
            )
            return SstvMode(id, label, vis, 320, 256, SstvFamily.RGB, total(segs), SYNC_SCOTTIE, segs)
        }

        /** Robot 72：同步 → 前廊 → Y → 分隔 → 前廊 → V → 分隔 → 前廊 → U。 */
        private fun robot72(): SstvMode {
            val porch = 3.0
            val sep = 4.5
            val sepPorch = 1.5
            val y = 138.0
            val c = 69.0
            val segs = seq(
                -SYNC_ROBOT,
                P(SstvComp.SYNC, SYNC_ROBOT),
                P(SstvComp.PORCH, porch),
                P(SstvComp.Y, y),
                P(SstvComp.SEPARATOR, sep), P(SstvComp.PORCH, sepPorch),
                P(SstvComp.V, c),
                P(SstvComp.SEPARATOR, sep), P(SstvComp.PORCH, sepPorch),
                P(SstvComp.U, c)
            )
            return SstvMode("robot72", "Robot 72", 12, 320, 240, SstvFamily.YUV, total(segs), SYNC_ROBOT, segs)
        }

        /** Robot 36：同步 → 前廊 → Y → 分隔 → 前廊 → 色度（隔行 V/U）。 */
        private fun robot36(): SstvMode {
            val segs = seq(
                -SYNC_ROBOT,
                P(SstvComp.SYNC, SYNC_ROBOT),
                P(SstvComp.PORCH, 3.0),
                P(SstvComp.Y, 88.0),
                P(SstvComp.SEPARATOR, 4.5),
                P(SstvComp.PORCH, 1.5),
                P(SstvComp.CHROMA, 44.0)
            )
            return SstvMode("robot36", "Robot 36", 8, 320, 240, SstvFamily.ROBOT36, total(segs), SYNC_ROBOT, segs)
        }

        /** PD 系：同步 → 前廊 → Y(偶) → V → U → Y(奇)。 */
        private fun pd(id: String, label: String, vis: Int, w: Int, h: Int, scanMs: Double): SstvMode {
            val segs = seq(
                -SYNC_PD,
                P(SstvComp.SYNC, SYNC_PD),
                P(SstvComp.PORCH, 2.08),
                P(SstvComp.Y, scanMs, row = 0),
                P(SstvComp.V, scanMs),
                P(SstvComp.U, scanMs),
                P(SstvComp.Y, scanMs, row = 1)
            )
            return SstvMode(id, label, vis, w, h, SstvFamily.PD, total(segs), SYNC_PD, segs)
        }

        /** Wraase SC2-180：同步 → 前廊 → R → G → B（段间无分隔）。 */
        private fun wraase(): SstvMode {
            val segs = seq(
                -SYNC_WRAASE,
                P(SstvComp.SYNC, SYNC_WRAASE),
                P(SstvComp.PORCH, 0.5),
                P(SstvComp.RED, 235.0),
                P(SstvComp.GREEN, 235.0),
                P(SstvComp.BLUE, 235.0)
            )
            return SstvMode("wraase180", "Wraase SC2-180", 55, 320, 256, SstvFamily.RGB, total(segs), SYNC_WRAASE, segs)
        }

        val MARTIN_M1 = martin("martin1", "Martin M1", 44, 146.432)
        val MARTIN_M2 = martin("martin2", "Martin M2", 40, 73.216)
        val SCOTTIE_S1 = scottie("scottie1", "Scottie S1", 60, 138.24)
        val SCOTTIE_S2 = scottie("scottie2", "Scottie S2", 56, 88.064)
        val SCOTTIE_DX = scottie("scottieDX", "Scottie DX", 76, 345.6)
        val ROBOT_36 = robot36()
        val ROBOT_72 = robot72()
        val PD_50 = pd("pd50", "PD 50", 93, 320, 256, 91.52)
        val PD_90 = pd("pd90", "PD 90", 99, 320, 256, 170.24)
        val PD_120 = pd("pd120", "PD 120", 95, 640, 496, 121.6)
        val PD_160 = pd("pd160", "PD 160", 98, 512, 400, 195.584)
        val PD_180 = pd("pd180", "PD 180", 96, 640, 496, 183.04)
        val PD_240 = pd("pd240", "PD 240", 97, 640, 496, 244.48)
        val PD_290 = pd("pd290", "PD 290", 94, 800, 616, 228.8)
        val WRAASE_180 = wraase()

        /** 顺序即面板上的排列顺序：常用在前（M1 是事实上的通用默认）。 */
        val all: List<SstvMode> = listOf(
            MARTIN_M1, MARTIN_M2,
            SCOTTIE_S1, SCOTTIE_S2, SCOTTIE_DX,
            ROBOT_36, ROBOT_72,
            PD_50, PD_90, PD_120, PD_160, PD_180, PD_240, PD_290,
            WRAASE_180
        )

        val default: SstvMode = MARTIN_M1

        fun byVis(vis: Int): SstvMode? = all.firstOrNull { it.vis == vis }

        fun byId(id: String): SstvMode? = all.firstOrNull { it.id == id }

        /** 黑电平与白电平：SSTV 的灰度就是这两个频率之间的线性插值。 */
        const val FREQ_BLACK = 1500.0
        const val FREQ_WHITE = 2300.0
        const val FREQ_SYNC = 1200.0

        /** VIS 头里的游标频率。 */
        const val FREQ_LEADER = 1900.0
        const val FREQ_VIS_ONE = 1300.0
        const val FREQ_VIS_ZERO = 1100.0
    }
}
