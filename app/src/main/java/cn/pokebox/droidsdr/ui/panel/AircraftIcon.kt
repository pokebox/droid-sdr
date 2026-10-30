package cn.pokebox.droidsdr.ui.panel

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import cn.pokebox.droidsdr.core.AircraftClass

/**
 * 按机型大类生成**实心俯视剪影**，机头朝上（-y 方向），[s] 是半翼展。
 *
 * 观感对齐 Flightradar24：整块实心、机头圆钝、后掠翼、尾部小翼，白色只做一圈
 * 极细的外描边用来和地图分离。发动机是压在翼前缘上的圆角短舱 —— 双发两根、
 * 四发四根、轻型机在机头 —— 这正是"一眼看出单发还是双发"的关键。
 *
 * 早前的两版都失败了：细笔画轮廓在浅色地图上和路网糊成一片；粗笔画拼装虽然有
 * 形，但接缝多、整体松，用户评价"还是太细太丑"。实心剪影的问题是
 * **面积大、颜色连续**，缩到 20 px 也不会散架。
 *
 * 所有子形状最后 union 成一个 Path：调用方只要先描白边再填色，就能得到
 * "白边只露在外圈"的效果，不会出现部件之间互相盖白缝。
 */
internal fun aircraftGlyph(cls: AircraftClass?, s: Float): Path = when (cls) {
    // 宽体：翼展略有富余、机身更粗、发动机更大 —— 和窄体的区别主要在这里
    AircraftClass.WIDE -> airliner(
        s, span = 1.10f, stabSpan = 0.43f,
        leRoot = -0.32f, leTip = 0.10f, chordRoot = 0.52f, chordTip = 0.22f,
        stabLe = 0.52f, stabChord = 0.15f,
        noseY = -0.96f, tailY = 0.92f,
        fuseFwd = 0.070f, fuseAft = 0.076f, tailHalf = 0.032f,
        engines = listOf(Nacelle(0.34f, 0.30f, 0.095f)),
    )

    AircraftClass.FOUR_ENGINE -> airliner(
        s, span = 1.10f, stabSpan = 0.43f,
        leRoot = -0.32f, leTip = 0.10f, chordRoot = 0.52f, chordTip = 0.22f,
        stabLe = 0.52f, stabChord = 0.15f,
        noseY = -0.96f, tailY = 0.92f,
        fuseFwd = 0.070f, fuseAft = 0.076f, tailHalf = 0.032f,
        engines = listOf(Nacelle(0.27f, 0.24f, 0.070f), Nacelle(0.58f, 0.24f, 0.070f)),
    )

    // 涡桨：机翼几乎平直（无明显后掠），翼上有短舱 —— 这是 ATR / Dash-8 的特征
    AircraftClass.TURBOPROP -> airliner(
        s, span = 0.96f, stabSpan = 0.37f,
        leRoot = -0.20f, leTip = -0.04f, chordRoot = 0.40f, chordTip = 0.18f,
        stabLe = 0.54f, stabChord = 0.13f,
        noseY = -0.92f, tailY = 0.90f,
        fuseFwd = 0.056f, fuseAft = 0.060f, tailHalf = 0.028f,
        engines = listOf(Nacelle(0.28f, 0.30f, 0.075f)),
    )

    // 轻型单发：平直高翼 + 机头整流罩，没有翼下短舱。
    // 机翼要比其他机型相对更"宽"（弦长大），否则小尺寸下只剩一个十字
    AircraftClass.LIGHT -> airliner(
        s, span = 0.92f, stabSpan = 0.35f,
        leRoot = -0.18f, leTip = -0.10f, chordRoot = 0.40f, chordTip = 0.20f,
        stabLe = 0.56f, stabChord = 0.13f,
        noseY = -0.92f, tailY = 0.88f,
        fuseFwd = 0.058f, fuseAft = 0.062f, tailHalf = 0.026f,
        engines = emptyList(),
        noseEngine = 0.18f,
    )

    AircraftClass.HELICOPTER -> helicopter(s)
    AircraftClass.FIGHTER -> fighter(s)

    AircraftClass.NARROW, null -> airliner(
        s, span = 1.00f, stabSpan = 0.40f,
        leRoot = -0.30f, leTip = 0.10f, chordRoot = 0.46f, chordTip = 0.20f,
        stabLe = 0.52f, stabChord = 0.14f,
        noseY = -0.94f, tailY = 0.92f,
        fuseFwd = 0.062f, fuseAft = 0.068f, tailHalf = 0.030f,
        engines = listOf(Nacelle(0.34f, 0.26f, 0.080f)),
    )
}

/** 翼下发动机短舱：[frac] 是翼展比例（0 翼根 → 1 翼尖），[h]/[w] 是短舱长宽。 */
private class Nacelle(val frac: Float, val h: Float, val w: Float)

/**
 * 固定翼通用轮廓。
 *
 * 右半边从机头沿机身、主翼、平尾一路画到机尾，再镜像闭合，天然左右对称。
 * 机翼前后缘都用 [leRoot]→[leTip] 与 [chordRoot]→[chordTip] 线性过渡，
 * 所以翼根到翼尖是一条直边 —— 真实客机的前缘也基本是直的。
 *
 * @param noseEngine 机头整流罩长度，>0 表示单发螺旋桨飞机
 */
private fun airliner(
    s: Float,
    span: Float, stabSpan: Float,
    leRoot: Float, leTip: Float, chordRoot: Float, chordTip: Float,
    stabLe: Float, stabChord: Float,
    noseY: Float, tailY: Float,
    fuseFwd: Float, fuseAft: Float, tailHalf: Float,
    engines: List<Nacelle>,
    noseEngine: Float = 0f,
): Path {
    fun leAt(f: Float) = leRoot + (leTip - leRoot) * f

    val teRoot = leRoot + chordRoot
    val stabTe = stabLe + stabChord

    // 右半轮廓：机头 → 机身 → 主翼 → 机身 → 平尾 → 尾锥
    val right = floatArrayOf(
        0f, noseY,
        0.024f, noseY + 0.032f,
        0.040f, noseY + 0.090f,
        fuseFwd, noseY + 0.190f,
        fuseFwd + 0.006f, leRoot,
        span, leTip,
        span, leTip + chordTip,
        fuseAft + 0.006f, teRoot,
        fuseAft, teRoot + 0.150f,
        fuseAft - 0.006f, stabLe,
        stabSpan, stabLe + stabChord * 0.84f,
        stabSpan, stabTe,
        tailHalf, stabTe + 0.070f,
        tailHalf * 0.62f, tailY - 0.075f,
        0f, tailY,
    )

    var p = mirrored(right, s)

    for (e in engines) {
        val cx = span * e.frac
        val cy = leAt(e.frac)
        // 短舱骑在翼前缘上：七成露在机翼前方，否则小尺寸下和机翼糊成一块、数不出几台发动机
        val top = cy - e.h * 0.72f
        val bottom = cy + e.h * 0.28f
        for (side in floatArrayOf(1f, -1f)) {
            val x = cx * side
            val nacelle = Path().apply {
                addRoundRect(
                    RoundRect(
                        Rect(x - e.w / 2f, top, x + e.w / 2f, bottom),
                        CornerRadius(e.w * 0.45f, e.w * 0.45f),
                    )
                )
            }
            p = union(p, nacelle)
        }
    }

    if (noseEngine > 0f) {
        // 整流罩要比机头略宽，否则在图上只是一条直线，看不出"单发"
        val r = 0.075f
        p = union(
            p,
            Path().apply {
                addRoundRect(
                    RoundRect(
                        Rect(-r, noseY + 0.03f, r, noseY + 0.03f + noseEngine),
                        CornerRadius(r, r),
                    )
                )
            }
        )
    }

    return p
}

/**
 * 直升机：水滴形机身 + 贯穿的主旋翼横杆 + 笔直尾梁 + 尾梁末端的小尾桨。
 *
 * 机身必须比固定翼明显粗，主旋翼必须比机翼细一倍 —— 否则侧面看是"十字"，
 * 和固定翼分不开。
 */
private fun helicopter(s: Float): Path {
    val bodyRight = floatArrayOf(
        0f, -0.66f,
        0.052f, -0.60f,
        0.078f, -0.40f,
        0.084f, -0.10f,
        0.072f, 0.18f,
        0.048f, 0.40f,
        0.026f, 0.56f,
        0f, 0.62f,
    )
    // 主旋翼：两端略收的细长横杆
    val rotor = floatArrayOf(
        0f, -0.345f,
        -0.94f, -0.38f,
        -1f, -0.30f,
        -0.94f, -0.22f,
        0f, -0.255f,
        0.94f, -0.22f,
        1f, -0.30f,
        0.94f, -0.38f,
    )
    // 尾梁：从机身尾部笔直向后，略微收细
    val boom = floatArrayOf(
        0.030f, 0.42f,
        0.026f, 0.90f,
        0f, 0.96f,
        -0.026f, 0.90f,
        -0.030f, 0.42f,
    )
    // 尾桨：尾梁末端的一根小横杆，两端收尖
    val tailRotor = floatArrayOf(
        -0.30f, 0.870f,
        -0.24f, 0.840f,
        0.24f, 0.840f,
        0.30f, 0.870f,
        0.24f, 0.900f,
        -0.24f, 0.900f,
    )

    var p = mirrored(bodyRight, s)
    p = union(p, ring(rotor, s))
    p = union(p, ring(boom, s))
    p = union(p, ring(tailRotor, s))
    return p
}

/** 战斗机：细长机身 + 大后掠三角翼 + 小平尾。 */
private fun fighter(s: Float): Path {
    val half = floatArrayOf(
        0f, -1.08f,
        0.020f, -0.92f,
        0.030f, -0.56f,
        0.040f, -0.44f,
        0.34f, 0.14f,
        0.90f, 0.44f,
        0.86f, 0.58f,
        0.28f, 0.60f,
        0.044f, 0.64f,
        0.040f, 0.76f,
        0.30f, 0.88f,
        0.28f, 0.97f,
        0.020f, 0.92f,
        0f, 1.02f,
    )
    return mirrored(half, s)
}

/**
 * 把"右半边轮廓"镜像成完整对称多边形。
 *
 * 传入点从机头（x=0）出发、沿右侧走到机尾（x=0），首尾都在中轴线上，
 * 所以镜像回程要跳过这两个点，否则会产生零长度边。
 */
private fun mirrored(half: FloatArray, s: Float): Path {
    val n = half.size / 2
    val p = Path()
    p.moveTo(half[0] * s, half[1] * s)
    for (i in 1 until n) p.lineTo(half[2 * i] * s, half[2 * i + 1] * s)
    for (i in n - 2 downTo 1) p.lineTo(-half[2 * i] * s, half[2 * i + 1] * s)
    p.close()
    return p
}

/** 已经左右对称的闭合轮廓（点按顺序整圈给出）。 */
private fun ring(pts: FloatArray, s: Float): Path {
    val p = Path()
    p.moveTo(pts[0] * s, pts[1] * s)
    for (i in 1 until pts.size / 2) p.lineTo(pts[2 * i] * s, pts[2 * i + 1] * s)
    p.close()
    return p
}

private fun union(a: Path, b: Path): Path = Path().also { it.op(a, b, PathOperation.Union) }
