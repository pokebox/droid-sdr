package cn.pokebox.droidsdr.ui.panel

import cn.pokebox.droidsdr.ui.map.LocalProjector
import cn.pokebox.droidsdr.ui.map.screenRotationDeg
import cn.pokebox.droidsdr.ui.map.solveAffine

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/**
 * 叠加层朝向角度的符号约定。
 *
 * 这块错过一次：地图用 `bearing - heading`，箭头在"北朝上、手机朝东"时指向了西边。
 * 错误只在 bearing ≠ heading 时显现，而"跟随朝向"模式恰好把 bearing 设成 heading，
 * 误差恒为 0° —— 于是真机上看上去完全正常，很难靠肉眼定位。
 *
 * 下面把角度一路算到"机头指向哪个屏幕方向"，钉住整条链路：
 * 方位角（0=北、顺时针）→ 屏幕旋转角 → 机头向量。
 */
class MapRotationTest {

    /**
     * 机头向量在屏幕上的方向。
     *
     * 图标机头朝 -y（正上方）；Compose 的 `rotate` 正角度在屏幕坐标系
     * （y 轴向下）里是顺时针，等价于对向量做 (x, y) → (x·cosθ - y·sinθ,
     * x·sinθ + y·cosθ)。代入机头 (0, -1) 得 (sinθ, -cosθ)：
     * θ=0 朝上、θ=90 朝右、θ=180 朝下、θ=-90 朝左。
     */
    private fun noseDir(deg: Float): Pair<Float, Float> {
        val r = Math.toRadians(deg.toDouble())
        return sin(r).toFloat() to -cos(r).toFloat()
    }

    private fun assertDir(expected: Pair<Float, Float>, actual: Pair<Float, Float>) {
        assertEquals("x", expected.first, actual.first, 1e-4f)
        assertEquals("y", expected.second, actual.second, 1e-4f)
    }

    /** 北朝上时，箭头应指向手机朝向本身。 */
    @Test
    fun `北朝上时箭头跟随方位角`() {
        // 朝北 → 朝上
        assertDir(0f to -1f, noseDir(screenRotationDeg(0f, 0f)))
        // 朝东 → 朝右（回归点：旧实现 `bearing - heading` 会算成朝左）
        assertDir(1f to 0f, noseDir(screenRotationDeg(90f, 0f)))
        // 朝南 → 朝下
        assertDir(0f to 1f, noseDir(screenRotationDeg(180f, 0f)))
        // 朝西 → 朝左
        assertDir(-1f to 0f, noseDir(screenRotationDeg(270f, 0f)))
    }

    /** 地图转过之后，箭头仍指向同一个地理方位 —— 屏幕角度要减去 bearing。 */
    @Test
    fun `地图旋转后箭头仍指向地理方位`() {
        // bearing=90：屏幕上方是东，于是北在屏幕左侧
        val north = noseDir(screenRotationDeg(0f, 90f))
        assertDir(-1f to 0f, north)
        // 此时朝东（屏幕上方）的箭头应朝上
        assertDir(0f to -1f, noseDir(screenRotationDeg(90f, 90f)))
        // bearing=45：屏幕上方是东北，正北落在左上 45°
        assertDir(-0.70710678f to -0.70710678f, noseDir(screenRotationDeg(0f, 45f)))
    }

    /** 跟随朝向模式：bearing 由 heading 驱动，箭头必须朝上（这是它"看起来正常"的原因）。 */
    @Test
    fun `跟随模式下箭头恒朝上`() {
        for (h in floatArrayOf(0f, 37f, 90f, 180f, 270f, 359f)) {
            assertDir(0f to -1f, noseDir(screenRotationDeg(h, h)))
        }
    }

    /** 指北针：针的旋转角必须让"北"落在屏幕的正确方位（按钮复用的就是 [screenRotationDeg]）。 */
    @Test
    fun `指北针在任意方位下都指向北`() {
        // bearing=60（东北偏东朝上）→ 北落在左上 60°
        assertDir(-0.8660254f to -0.5f, noseDir(screenRotationDeg(0f, 60f)))
        // bearing=300 → 北落在右上 60°
        assertDir(0.8660254f to -0.5f, noseDir(screenRotationDeg(0f, 300f)))
    }

    /** 跨 0/360 时取最短弧，不能绕一整圈（否则箭头会突跳）。 */
    @Test
    fun `跨零度取最短弧`() {
        assertEquals(-20f, screenRotationDeg(350f, 10f), 1e-4f)
        assertEquals(20f, screenRotationDeg(10f, 350f), 1e-4f)
        assertEquals(180f, screenRotationDeg(180f, 0f), 1e-4f)
    }
}
