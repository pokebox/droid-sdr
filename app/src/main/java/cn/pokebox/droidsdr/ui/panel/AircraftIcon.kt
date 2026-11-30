package cn.pokebox.droidsdr.ui.panel

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import cn.pokebox.droidsdr.core.AircraftClass
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * 一型飞机的剪影。
 *
 * [main] 是实心本体；[soft] 是需要半透明叠上去的部分，目前只有直升机的旋翼：
 * 旋翼与机身用同一个实心色时，四片桨叶会盖住机身、整体读成一个星号；
 * 分成两层后机身压在上面、旋翼退成背景，形状才成立。
 */
internal class AircraftGlyph(val main: Path, val soft: Path? = null)

/** 旋翼/桨叶叠加时的透明度。地图与雷达两处绘制共用。 */
internal const val GLYPH_SOFT_ALPHA = 0.45f

/**
 * 按机型大类生成实心俯视剪影，机头朝上（-y 方向），[s] 是半翼展。
 *
 * 用实心而不是描边：底图是浅色路网，细笔画轮廓会糊在里面看不清；实心剪影
 * 面积大、颜色连续，缩到 20 px 也不散架。白色只做一圈极细的外描边用于分离。
 * 发动机画成压在翼前缘上的圆角短舱（双发两根、四发四根、轻型机在机头），
 * 这是小尺寸下分辨"单发还是双发"的主要线索。
 */
internal fun aircraftGlyph(cls: AircraftClass?, s: Float): AircraftGlyph = when (cls) {
    AircraftClass.HELICOPTER -> helicopter(s)
    else -> AircraftGlyph(solidPath(cls, s))
}

/** 除直升机外的单层剪影。所有子形状 union 成一个 Path，先描白边再填色不会露出白缝。 */
private fun solidPath(cls: AircraftClass?, s: Float): Path = when (cls) {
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

    // 滑翔机：翼展极长、弦长很窄、机身细，尾部是 T 型平尾，没有发动机短舱
    AircraftClass.GLIDER -> airliner(
        s, span = 1.18f, stabSpan = 0.22f,
        leRoot = -0.10f, leTip = -0.06f, chordRoot = 0.24f, chordTip = 0.11f,
        stabLe = 0.84f, stabChord = 0.10f,
        noseY = -0.98f, tailY = 1.00f,
        fuseFwd = 0.038f, fuseAft = 0.026f, tailHalf = 0.010f,
        engines = emptyList(),
    )

    // 无人机：平直长翼 + 粗机头（光电球）+ 细尾撑，看不出座舱段
    AircraftClass.UAV -> airliner(
        s, span = 1.10f, stabSpan = 0.26f,
        leRoot = -0.16f, leTip = -0.14f, chordRoot = 0.22f, chordTip = 0.12f,
        stabLe = 0.76f, stabChord = 0.10f,
        noseY = -0.90f, tailY = 0.98f,
        fuseFwd = 0.062f, fuseAft = 0.034f, tailHalf = 0.012f,
        engines = emptyList(),
        noseEngine = 0.22f,
    )

    AircraftClass.BALLOON -> balloon(s)
    AircraftClass.GROUND -> groundVehicle(s)

    AircraftClass.FIGHTER -> fighter(s)

    // NARROW 与 null（类别、机型都不知道）都画通用客机；直升机在上面单独走
    else -> airliner(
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
 * 直升机：细机身 + 细尾梁 + 十字尾桨 + 滑橇（实心），四片宽桨叶单独一层半透明。
 *
 * 桨叶根部宽度约为旋翼半径的 1/8：再窄就会被读成固定翼的机翼；而四片宽桨叶
 * 与机身同色时又会盖住机身、整体变成星号，所以旋翼放进 [AircraftGlyph.soft]，
 * 让机身压在上面。
 */
private fun helicopter(s: Float): AircraftGlyph {
    // 机身：细长、机头收尖
    val bodyRight = floatArrayOf(
        0f, -0.56f,
        0.040f, -0.52f,
        0.078f, -0.36f,
        0.092f, -0.06f,
        0.086f, 0.20f,
        0.052f, 0.40f,
        0.026f, 0.54f,
        0f, 0.60f,
    )
    var body = mirrored(bodyRight, s)

    // 尾梁：细长一条，末端略收
    body = union(body, bar(-0.020f, 0.50f, 0.020f, 0.95f, s))
    // 尾桨：末端一个十字（两片短桨），俯视能看出是尾桨而不是尾翼
    body = union(body, bar(-0.070f, 0.985f, 0.070f, 1.005f, s))
    body = union(body, bar(-0.012f, 0.940f, 0.012f, 1.050f, s))

    // 滑橇：机身两侧各一根，再加一根横撑连回机身
    for (side in floatArrayOf(1f, -1f)) {
        val x = side * 0.135f
        body = union(body, bar(x - 0.016f, -0.28f, x + 0.016f, 0.30f, s))
    }
    body = union(body, bar(-0.150f, -0.01f, 0.150f, 0.03f, s))

    // 旋翼：四片宽桨叶 + 旋翼轴，作为半透明层
    var rotor = blade(45f, root = 0.02f, len = 0.82f, wRoot = 0.105f, wTip = 0.040f, s = s)
    for (deg in floatArrayOf(135f, 225f, 315f)) {
        rotor = union(rotor, blade(deg, root = 0.02f, len = 0.82f, wRoot = 0.105f, wTip = 0.040f, s = s))
    }
    rotor = union(rotor, disc(0f, -0.04f, 0.070f, s))

    return AircraftGlyph(main = body, soft = rotor)
}

/** 轻于空气（飞艇/热气球）：一个球体 + 底部吊舱的小尾巴。 */
private fun balloon(s: Float): Path {
    val p = disc(0f, -0.08f, 0.62f, s)
    // 吊舱画成很短的一小截，太长会像机翼
    val basket = Path().apply {
        addRoundRect(
            RoundRect(
                Rect(-0.055f * s, 0.52f * s, 0.055f * s, 0.78f * s),
                CornerRadius(0.05f * s, 0.05f * s),
            )
        )
    }
    return union(p, basket)
}

/** 地面车辆：机场里的引导车、消防车也会广播 ADS-B，画成一辆带驾驶室的卡车。 */
private fun groundVehicle(s: Float): Path {
    // 车厢
    val box = Path().apply {
        addRoundRect(
            RoundRect(
                Rect(-0.22f * s, -0.10f * s, 0.22f * s, 0.50f * s),
                CornerRadius(0.04f * s, 0.04f * s),
            )
        )
    }
    // 驾驶室：比车厢窄一点、靠车头
    val cab = Path().apply {
        addRoundRect(
            RoundRect(
                Rect(-0.19f * s, -0.48f * s, 0.19f * s, -0.12f * s),
                CornerRadius(0.07f * s, 0.07f * s),
            )
        )
    }
    return union(box, cab)
}

/** 圆形（局部坐标，[r] 已归一化到与 s 同一量纲）。 */
private fun disc(cx: Float, cy: Float, r: Float, s: Float): Path = Path().apply {
    addOval(Rect((cx - r) * s, (cy - r) * s, (cx + r) * s, (cy + r) * s))
}

/** 轴对齐的圆角长条，用于尾梁与滑橇。 */
private fun bar(x0: Float, y0: Float, x1: Float, y1: Float, s: Float): Path {
    val r = minOf(abs(x1 - x0), abs(y1 - y0)) * 0.5f
    return Path().apply {
        addRoundRect(
            RoundRect(
                Rect(x0 * s, y0 * s, x1 * s, y1 * s),
                CornerRadius(r * s, r * s),
            )
        )
    }
}

/**
 * 一片桨叶：从 [root] 处的旋翼轴沿 [deg] 方向伸到 [len]，根部宽、尖部窄。
 * 四片叠起来就是直升机的旋翼盘。
 */
private fun blade(deg: Float, root: Float, len: Float, wRoot: Float, wTip: Float, s: Float): Path {
    val a = Math.toRadians(deg.toDouble())
    val ux = cos(a).toFloat()
    val uy = sin(a).toFloat()
    val px = -uy                      // 桨叶的横向单位向量
    val py = ux
    fun x(r: Float, w: Float) = (ux * r + px * w) * s
    fun y(r: Float, w: Float) = (uy * r + py * w) * s

    return Path().apply {
        moveTo(x(root, -wRoot), y(root, -wRoot))
        lineTo(x(len, -wTip), y(len, -wTip))
        lineTo(x(len, wTip), y(len, wTip))
        lineTo(x(root, wRoot), y(root, wRoot))
        close()
    }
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

private fun union(a: Path, b: Path): Path = Path().also { it.op(a, b, PathOperation.Union) }
