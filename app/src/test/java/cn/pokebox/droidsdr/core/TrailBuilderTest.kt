package cn.pokebox.droidsdr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * 航迹维护规则测试。
 *
 * 这里的每条断言都对应一个"飞起来才会发现"的现象：
 * 航迹尾巴越飞越短、解码错一帧就在地图上拉出一道尖刺、
 * 开机时的镜像点把整条航迹带偏、盘旋几圈后轨迹被压成多边形。
 *
 * 坐标取 1° 纬度 ≈ 111 km，位移量直接按度数算，不需要查表。
 */
class TrailBuilderTest {

    private fun plane() = Aircraft(icao = "780A1B")

    private fun p(lat: Double, lon: Double = 109.0) = LatLon(lat, lon)

    // ------------------------------------------------------------ 追加与跳点

    @Test
    fun `第一个点直接入轨`() {
        val a = TrailBuilder.append(plane(), p(24.0), nowMs = 1_000L)
        assertEquals(1, a.trail.size)
        assertEquals(24.0, a.trail[0].lat, 1e-9)
        assertEquals(1_000L, a.trail[0].timeMs)
        assertEquals(0, a.trailRejects)
    }

    @Test
    fun `位移小于八十米不记录`() {
        var a = TrailBuilder.append(plane(), p(24.0), nowMs = 0L)
        // 0.0005° ≈ 56 m，同一帧位置报文被反复解出就是这个量级
        a = TrailBuilder.append(a, p(24.0005), nowMs = 500L)
        assertEquals(1, a.trail.size)
    }

    @Test
    fun `正常巡航的点会连起来`() {
        var a = TrailBuilder.append(plane(), p(24.0), nowMs = 0L)
        // 每秒 0.002° ≈ 222 m ≈ 800 km/h
        for (i in 1..5) a = TrailBuilder.append(a, p(24.0 + 0.002 * i), nowMs = 1_000L * i)
        assertEquals(6, a.trail.size)
        assertEquals(0, a.trailRejects)
    }

    @Test
    fun `一秒内跳一百公里判为解码错误`() {
        var a = TrailBuilder.append(plane(), p(24.0), nowMs = 0L)
        // 1 s 内跑到 111 km 外：任何飞机都做不到，是解错了位置
        a = TrailBuilder.append(a, p(25.0), nowMs = 1_000L)
        assertEquals(1, a.trail.size)
        assertEquals(1, a.trailRejects)
    }

    @Test
    fun `孤立跳点会被下一个正常点撤掉`() {
        var a = TrailBuilder.append(plane(), p(24.0), nowMs = 0L)
        // 隔了 20 s，允许位移放宽到 8 km，5.5 km 的偏移被当成正常位移收下
        a = TrailBuilder.append(a, p(24.05), nowMs = 20_000L)
        assertEquals(2, a.trail.size)

        // 紧接着回到真实位置：与最后这点的距离不合理，但与它**之前**那点对得上
        a = TrailBuilder.append(a, p(24.02), nowMs = 21_000L)
        assertEquals(2, a.trail.size)
        assertEquals(24.02, a.trail[1].lat, 1e-9)
        assertEquals(0, a.trailRejects)
    }

    @Test
    fun `连续三次接不上就重新锚定`() {
        var a = TrailBuilder.append(plane(), p(24.0), nowMs = 0L)
        a = TrailBuilder.append(a, p(25.0), nowMs = 1_000L)
        a = TrailBuilder.append(a, p(26.0), nowMs = 2_000L)
        assertEquals(2, a.trailRejects)
        assertEquals(1, a.trail.size)   // 两个跳点都没进轨迹

        a = TrailBuilder.append(a, p(27.0), nowMs = 3_000L)
        assertEquals(1, a.trail.size)   // 认定旧轨迹是伪解，从新位置重来
        assertEquals(27.0, a.trail[0].lat, 1e-9)
        assertEquals(0, a.trailRejects)
    }

    @Test
    fun `时间差为零时不会因为阈值收缩成零而误杀`() {
        var a = TrailBuilder.append(plane(), p(24.0), nowMs = 5_000L)
        // 同一毫秒里又来一帧、且位置动了 500 m：仍然按 2 km 的下限放行
        a = TrailBuilder.append(a, p(24.0045), nowMs = 5_000L)
        assertEquals(2, a.trail.size)
    }

    @Test
    fun `跳点不会把当前显示位置挪走`() {
        // 弱信号下一帧坏 CPR 就是一个几百公里外的随机点：航迹拒收它，
        // 图标也必须钉在原地 —— 否则地图上表现为"瞬移再弹回"的乱跳
        var a = TrailBuilder.append(plane(), p(24.0), nowMs = 0L)
        a = TrailBuilder.append(a, p(25.0), nowMs = 1_000L)
        assertEquals(24.0, a.lat!!, 1e-9)
        assertEquals(0L, a.lastPositionMs)
    }

    @Test
    fun `重锚后当前显示位置跟着新锚走`() {
        var a = TrailBuilder.append(plane(), p(24.0), nowMs = 0L)
        a = TrailBuilder.append(a, p(25.0), nowMs = 1_000L)
        a = TrailBuilder.append(a, p(26.0), nowMs = 2_000L)
        // 连续第三次接不上：认定旧锚是伪解，位置和轨迹一起搬到新点
        a = TrailBuilder.append(a, p(27.0), nowMs = 3_000L)
        assertEquals(27.0, a.lat!!, 1e-9)
        assertEquals(3_000L, a.lastPositionMs)
    }

    @Test
    fun `好坏帧交错时轨迹不会被反复清空`() {
        // 开机镜像点场景：解出来的位置在两个点之间来回摆。旧实现里每次摆动
        // 都把 rejects +1，很快凑满三次触发重锚清轨迹 —— 用户看到的就是
        // "飞机轨迹消失"。现在好帧会把计数清零，轨迹得以保住
        var a = TrailBuilder.append(plane(), p(24.0), nowMs = 0L)
        for (i in 1..5) {
            a = TrailBuilder.append(a, p(25.0 + i), nowMs = 1_000L * i)      // 坏点：被拒
            assertEquals("坏点不得挪动当前位置", 24.0 + 0.002 * (i - 1), a.lat!!, 1e-9)
            a = TrailBuilder.append(a, p(24.0 + 0.002 * i), nowMs = 1_000L * i + 100L) // 好点
        }
        assertEquals(6, a.trail.size)
        assertEquals(0, a.trailRejects)
    }

    // ------------------------------------------------------------ 超容量抽稀

    /** 三小时、2 Hz、笔直向北的航迹：21600 个点。 */
    private fun straightThreeHours(): List<TrailPoint> =
        (0 until 21_600).map {
            // 每 0.5 s 走 0.0012° ≈ 133 m ≈ 960 km/h
            TrailPoint(24.0 + it * 0.0012, 109.0, it * 500L)
        }

    @Test
    fun `三小时直线航迹压缩后跨度不减且被大幅抽稀`() {
        val raw = straightThreeHours()
        val out = TrailBuilder.compact(raw)

        assertTrue("抽稀后不能超过容量上限", out.size <= TrailBuilder.MAX)
        assertEquals("最早的点必须留着", raw.first().lat, out.first().lat, 1e-9)
        assertEquals("最新的点必须留着", raw.last().lat, out.last().lat, 1e-9)
        assertEquals(
            "时间跨度必须完整覆盖三小时",
            raw.last().timeMs - raw.first().timeMs,
            out.last().timeMs - out.first().timeMs
        )
        // 全程直线，每个 15 s 桶只需要首尾两点，容量应该只用掉不到一半
        assertTrue("直线航迹应被大幅抽稀，实际 ${out.size} 点", out.size < TrailBuilder.MAX / 2)
    }

    @Test
    fun `转弯段的保留密度明显高于直线段`() {
        val pts = ArrayList<TrailPoint>(4_000)
        // 0–900 s：笔直向北
        for (i in 0 until 1_800) pts.add(TrailPoint(24.0 + i * 0.0012, 109.0, i * 500L))
        // 900 s 之后：每 10 s 拐 45° 的锯齿（模拟持续机动）
        var lat = 24.0 + 1_799 * 0.0012
        var lon = 109.0
        var ang = 0.0
        for (i in 1_800 until 4_000) {
            if (i % 20 == 0) ang += Math.PI / 4
            lat += 0.0012 * cos(ang)
            lon += 0.0012 * sin(ang)
            pts.add(TrailPoint(lat, lon, i * 500L))
        }

        val out = TrailBuilder.compact(pts)
        assertTrue(out.size <= TrailBuilder.MAX)

        val straight = out.count { it.timeMs < 900_000L }
        val turning = out.count { it.timeMs >= 900_000L }
        assertTrue(
            "转弯段应保留更多点：直线 $straight 点 / 转弯 $turning 点",
            turning > straight * 3 / 2
        )

        // 压缩后的折线对原始点的最大偏离：锯齿步长 133 m，偏离不该超过半个步长太多
        val dev = maxDeviationDeg(pts, out)
        assertTrue("最大偏离 ${dev}° 过大，转弯被拉直了", dev < 0.002)
    }

    @Test
    fun `爬升与改平的拐点不会被水平直线掩盖`() {
        val pts = ArrayList<TrailPoint>(4_000)
        // 水平匀速前进；前 2000 帧以 20 ft/帧（2400 ft/min）匀速爬升到 40000 ft，之后改平
        for (i in 0 until 4_000) {
            val alt = if (i < 2_000) i * 20 else 40_000
            pts.add(TrailPoint(24.0 + i * 0.0001, 109.0, i * 500L, alt))
        }

        val out = TrailBuilder.compact(pts)
        assertTrue(out.size <= TrailBuilder.MAX)

        // 改平是这条航迹唯一的三维拐点：水平方向是纯直线，只有高度会拐，
        // 二维抽稀会把它当成直线整段压掉，三维垂距才能看出来
        val level = out.filter { it.timeMs in 990_000L..1_010_000L }
        assertTrue("改平处应保留点，实际这一带没有点", level.isNotEmpty())
        assertTrue("改平后高度应为 40000 ft", level.any { it.altitudeFt == 40_000 })

        val dev = maxDeviation3dDeg(pts, out)
        assertTrue("最大三维偏离 ${dev}° 过大，高度曲线被压平了", dev < 0.003)
    }

    // ------------------------------------------------------------ 工具

    /** 点到线段的距离（度，按纬度收缩经度）。 */
    private fun segDistDeg(p: TrailPoint, a: TrailPoint, b: TrailPoint): Double {
        val k = cos(Math.toRadians(p.lat))
        val px = p.lon * k
        val py = p.lat
        val ax = a.lon * k
        val ay = a.lat
        val bx = b.lon * k
        val by = b.lat
        val dx = bx - ax
        val dy = by - ay
        val len2 = dx * dx + dy * dy
        val t = if (len2 < 1e-18) 0.0 else (((px - ax) * dx + (py - ay) * dy) / len2).coerceIn(0.0, 1.0)
        return hypot(px - (ax + t * dx), py - (ay + t * dy))
    }

    /** 原始航迹上每个点到压缩折线的最小距离，取最大值。 */
    private fun maxDeviationDeg(raw: List<TrailPoint>, simp: List<TrailPoint>): Double {
        var worst = 0.0
        for (p in raw) {
            var best = Double.MAX_VALUE
            for (i in 0 until simp.size - 1) {
                val d = segDistDeg(p, simp[i], simp[i + 1])
                if (d < best) best = d
            }
            if (best > worst) worst = best
        }
        return worst
    }

    /** 高度折算成"度"，与 [TrailBuilder] 内部同一比例。 */
    private fun zOf(p: TrailPoint, base: Int): Double =
        ((p.altitudeFt ?: base) - base) * 0.3048 / 111_000.0

    /** 三维点到线段距离（度），用于验证高度曲线有没有被抽没。 */
    private fun segDist3dDeg(p: TrailPoint, a: TrailPoint, b: TrailPoint): Double {
        val k = cos(Math.toRadians(p.lat))
        val base = a.altitudeFt ?: 0
        val dx = (b.lon - a.lon) * k
        val dy = b.lat - a.lat
        val dz = zOf(b, base)
        val px = (p.lon - a.lon) * k
        val py = p.lat - a.lat
        val pz = zOf(p, base)
        val len2 = dx * dx + dy * dy + dz * dz
        val t = if (len2 < 1e-18) 0.0 else ((px * dx + py * dy + pz * dz) / len2).coerceIn(0.0, 1.0)
        return hypot(px - t * dx, hypot(py - t * dy, pz - t * dz))
    }

    private fun maxDeviation3dDeg(raw: List<TrailPoint>, simp: List<TrailPoint>): Double {
        var worst = 0.0
        for (p in raw) {
            var best = Double.MAX_VALUE
            for (i in 0 until simp.size - 1) {
                val d = segDist3dDeg(p, simp[i], simp[i + 1])
                if (d < best) best = d
            }
            if (best > worst) worst = best
        }
        return worst
    }
}
