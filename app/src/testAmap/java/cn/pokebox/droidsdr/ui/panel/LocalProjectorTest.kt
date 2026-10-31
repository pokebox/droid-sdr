package cn.pokebox.droidsdr.ui.panel

import androidx.compose.ui.geometry.Offset
import cn.pokebox.droidsdr.ui.map.LocalProjector
import cn.pokebox.droidsdr.ui.map.solveAffine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.abs

/**
 * 叠加层投影器的数学正确性。
 *
 * 这块是"旋转地图后坐标乱飞"那个 bug 的发生地，必须钉住：
 * 早先的实现把"屏幕向右"当成"地理向东"，地图一转 90° 就全错。
 * 下面用合成采样验证矩阵解算，不依赖 Android 的 Projection。
 */
class LocalProjectorTest {

    private fun assertOffset(expected: Offset, actual: Offset, tol: Float = 0.01f) {
        assertTrueK("x", expected.x, actual.x, tol)
        assertTrueK("y", expected.y, actual.y, tol)
    }

    private fun assertTrueK(axis: String, expected: Float, actual: Float, tol: Float) {
        assertTrueMsg(axis, abs(expected - actual) <= tol, "expected=$expected actual=$actual")
    }

    private fun assertTrueMsg(axis: String, ok: Boolean, msg: String) {
        if (!ok) throw AssertionError("$axis: $msg")
    }

    /** 无旋转：屏幕右 = 经度增大，屏幕下 = 纬度减小。 */
    @Test
    fun `未旋转地图的矩阵`() {
        // 右移 100px → 经度 +0.1，纬度不变
        // 下移 100px → 经度不变，纬度 -0.1
        val m = solveAffine(0.1, 0.0, 0.0, -0.1)!!
        assertEquals(1000.0, m[0], 1e-6)   // m11: 经度 → 屏幕 x
        assertEquals(0.0, m[1], 1e-6)      // m12
        assertEquals(0.0, m[2], 1e-6)      // m21
        assertEquals(-1000.0, m[3], 1e-6)  // m22: 纬度 → 屏幕 y（向北 y 减小，故为负）

        val p = LocalProjector(0.0, 0.0, 100f, 100f, m[0], m[1], m[2], m[3])
        // 经度 +0.05 → 右移 50px
        assertOffset(Offset(150f, 100f), p.toScreen(0.0, 0.05))
        // 纬度 +0.05 → 上移 50px（屏幕 y 减小）
        assertOffset(Offset(100f, 50f), p.toScreen(0.05, 0.0))
    }

    /**
     * 顺时针旋转 90°：屏幕右方向对应地理北方，屏幕下方向对应地理东方。
     *
     * 这正是旧实现崩掉的场景 —— 它会算出 dLon≈0，比例变成无穷大。
     */
    @Test
    fun `旋转 90 度后的矩阵`() {
        // 右移 100px → 纬度 +0.1（向北）
        // 下移 100px → 经度 +0.1（向东）
        val m = solveAffine(0.0, 0.1, 0.1, 0.0)!!

        val p = LocalProjector(0.0, 0.0, 100f, 100f, m[0], m[1], m[2], m[3])

        // 地理北 → 屏幕右
        assertOffset(Offset(150f, 100f), p.toScreen(0.05, 0.0))
        // 地理东 → 屏幕下
        assertOffset(Offset(100f, 150f), p.toScreen(0.0, 0.05))
    }

    /** 旋转 180°：北朝下、东朝左。 */
    @Test
    fun `旋转 180 度后的矩阵`() {
        // 右移 100px → 经度 -0.1（向西）；下移 100px → 纬度 +0.1（向北）
        val m = solveAffine(-0.1, 0.0, 0.0, 0.1)!!
        val p = LocalProjector(0.0, 0.0, 100f, 100f, m[0], m[1], m[2], m[3])

        assertOffset(Offset(50f, 100f), p.toScreen(0.0, 0.05))   // 东 → 左
        assertOffset(Offset(100f, 150f), p.toScreen(0.05, 0.0))  // 北 → 下
    }

    /** 采样共线时无解，必须返回 null 而不是产生 NaN。 */
    @Test
    fun `退化采样返回 null`() {
        assertNull(solveAffine(0.1, 0.1, 0.2, 0.2))
        assertNull(solveAffine(0.0, 0.0, 0.0, 0.0))
    }

    /**
     * 退化判断必须与缩放无关。
     *
     * `det` 的绝对值随缩放变化两个数量级以上：zoom 8 约 1e-6，zoom 18 约 1e-10，
     * 更近的层级到 1e-14。用固定阈值（曾经是 1e-15）在高缩放下会误判成退化，
     * 一旦返回 null，整层叠加物全部消失 —— 就是"中心点和圆圈莫名不见"。
     */
    @Test
    fun `各种缩放级别都能解出矩阵`() {
        // 100px 对应的经度增量，从省市级到街道级
        for (d in doubleArrayOf(1e-3, 1e-4, 1e-5, 1e-6, 1e-7)) {
            val m = solveAffine(d, 0.0, 0.0, -d)
            if (m == null) throw AssertionError("d=$d 被误判为退化")
            // 校验反解：经度 +d 应映射到屏幕 x = +100
            assertEquals(100.0, m[0] * d, 1e-9)
        }
    }

    /** 圆半径换算：旋转不改变半径的模长。 */
    @Test
    fun `旋转后半径模长不变`() {
        val plain = solveAffine(0.1, 0.0, 0.0, -0.1)!!
        val rotated = solveAffine(0.0, 0.1, 0.1, 0.0)!!
        val p1 = LocalProjector(0.0, 0.0, 0f, 0f, plain[0], plain[1], plain[2], plain[3])
        val p2 = LocalProjector(0.0, 0.0, 0f, 0f, rotated[0], rotated[1], rotated[2], rotated[3])
        assertEquals(p1.lonPxPerDeg(), p2.lonPxPerDeg(), 0.01f)
        assertEquals(
            p1.approxRadiusPx(0.05, 0.05),
            p2.approxRadiusPx(0.05, 0.05),
            0.5f
        )
    }
}
