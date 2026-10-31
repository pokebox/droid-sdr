package cn.pokebox.droidsdr.ui.panel

import cn.pokebox.droidsdr.ui.map.LocalProjector
import cn.pokebox.droidsdr.ui.map.pickLabelPlate
import cn.pokebox.droidsdr.ui.map.screenRotationDeg
import cn.pokebox.droidsdr.ui.map.solveAffine

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * 距离圈标签的落点选择。
 *
 * 回归点：标签早先固定挂在圆的正北顶点，圆心或顶点滑出屏幕（拖动、放大）后标签就没了，
 * 屏幕上只剩几条分不清距离的圈。现在要求"屏幕里看得见的圈都必须带标签"。
 */
class RingLabelTest {

    private val w = 1000f
    private val h = 1000f
    private val bw = 80f
    private val bh = 30f
    private val pad = 10f

    /** 生成一个圆的屏幕采样点：t=0 在正上方，顺时针。 */
    private fun circle(cx: Float, cy: Float, r: Float, n: Int = 48): Pair<FloatArray, FloatArray> {
        val xs = FloatArray(n)
        val ys = FloatArray(n)
        for (i in 0 until n) {
            val t = Math.toRadians(i * 360.0 / n)
            xs[i] = cx + (r * sin(t)).toFloat()
            ys[i] = cy - (r * cos(t)).toFloat()
        }
        return xs to ys
    }

    private fun plate(xs: FloatArray, ys: FloatArray, avoid: List<Rect> = emptyList()) =
        pickLabelPlate(xs, ys, w, h, bw, bh, pad, avoid)

    /** 整圈可见：牌子压在圆顶上方，水平居中 —— 与旧观感一致。 */
    @Test
    fun `整圈可见时标在圆顶`() {
        val (xs, ys) = circle(500f, 500f, 300f)
        val p = plate(xs, ys)!!
        assertEquals(500f - bw / 2f, p.left, 0.01f)   // 水平居中
        assertEquals(200f - bh - 2f, p.top, 0.01f)    // 圆顶 y=200 再上移一个牌高
        assertTrue(p.right <= w - pad)
    }

    /**
     * 圆心在屏幕上方之外、只有下半弧可见（拖动/放大后的常见情况）：
     * 正北顶点在 y=-900，早就出屏了，标签必须挂到仍然可见的弧上。
     */
    @Test
    fun `圆心出屏时标签仍落在可见弧上`() {
        val (xs, ys) = circle(500f, -400f, 500f)   // 圆底 y=100，是唯一入屏的一段
        val p = plate(xs, ys)!!
        assertTrue("牌子必须完整落在屏幕内", p.top >= pad && p.bottom <= h - pad)
        assertTrue(p.left >= pad && p.right <= w - pad)
        // 牌子应贴着那段弧（圆底 y≈100 附近），而不是被夹到屏幕顶端
        assertTrue("牌子应靠近可见弧 y≈100，实际 top=${p.top}", p.bottom <= 140f)
    }

    /** 圆完全在屏幕外：不能把牌子夹在屏幕边缘糊弄 —— 那和实物对不上。 */
    @Test
    fun `圆完全出屏时不标`() {
        val (xs, ys) = circle(5000f, 500f, 300f)
        assertNull(plate(xs, ys))
    }

    /** 圆顶已经被上一圈的牌子占了：换到下一个锚点，两块牌子不叠。 */
    @Test
    fun `避开已占用的牌子位置`() {
        val (xs, ys) = circle(500f, 500f, 300f)
        val top = plate(xs, ys)!!
        val taken = Rect(top.left - 4f, top.top - 4f, top.right + 4f, top.bottom + 4f)
        val second = plate(xs, ys, listOf(taken))
        assertNotNull(second)
        assertTrue("新牌子不应与已有牌子重叠", !second!!.overlaps(taken))
        assertTrue(second.top >= pad && second.bottom <= h - pad)
    }
}
