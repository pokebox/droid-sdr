package cn.pokebox.droidsdr.core

/**
 * 航迹的增量维护：追加、去毛刺、丢跳点、超容量抽稀。
 *
 * 单独拎出来是因为这几条规则全是纯计算（坐标 + 时间戳进，新列表出），
 * 不碰 SdrNative 也不碰 Android，可以完整单测 —— 而它又恰恰是最容易出
 * "看起来没问题、飞起来才发现航迹断了"的那部分。
 *
 * 为什么不放在 AdsbEngine 里：那里的 appendTrail 需要协程、需要 native 状态
 * 才能跑起来，跳点判定这种边界条件（零时间差、连续三次、回滚孤立点）
 * 在整机环境里几乎没法复现。
 */
object TrailBuilder {

    /**
     * 每条轨迹最多保留的点数。
     *
     * 位置报文可以到 2 Hz，三小时就是两万多帧。这里的做法不是"留最后 N 个点"，
     * 而是**按时间分桶、桶内按形状选点**（见 [compact]）：桶宽 15 s，三小时约
     * 720 个桶、每桶四五个点，正好压在 [MAX] 里。直线段每个桶只留首尾两点，
     * 拐弯的桶按"离弦距离"把拐点挑回来，所以航迹能压缩十几倍而转弯不走样。
     *
     * 内存：3600 × 40 B ≈ 140 KB/架，四十架也在 6 MB 以内。
     */
    const val MAX = 3600

    /**
     * 抽稀的时间桶宽（毫秒）。
     *
     * 15 s 是"分辨率"和"容量"的折中：900 km/h 下每桶飞 3.75 km，直线段用首尾
     * 两点画出来和原始点毫无区别；盘旋时桶内仍能留 4 个点（≈每 3 s 一个），
     * 转弯轮廓不至于变成多边形。
     */
    private const val BUCKET_MS = 15_000L

    /**
     * 桶内"值得保留"的最小垂距（度），约 55 m。
     *
     * 低于它就认为这个点落在直线段上：位置解码本身的抖动就在几十米量级，
     * 留着只是噪声。标准转弯率（3°/s）飞 15 s 的弧线中点偏离弦约 365 m，
     * 远大于这个阈值，所以拐弯不会被误砍。
     */
    private const val MIN_DEVIATION_DEG = 0.0005

    /** 抽稀阈值（度）：约 80 m，低于它认为飞机没动。 */
    private const val MIN_STEP_DEG = 0.0007

    /**
     * 位移合理性的下限（km）。
     *
     * 小于它的一律当噪声接受：CPR 局部解码在覆盖边缘本来就有公里级误差，
     * 拿几米去卡会把正常航迹也判成跳点。
     */
    private const val MIN_JUMP_KM = 2.0

    /**
     * 位移合理性的速度上限（m/s，≈1440 km/h）。
     *
     * 民航巡航约 250 m/s、俯冲最快约 340 m/s，留一截余量。允许位移按
     * "速度 × 与上一点的时间差"算，所以位置报文稀疏时（隔 20 s）阈值自动
     * 放宽到 8 km，不会把正常的长间隔误判成跳点。
     */
    private const val MAX_SPEED_MPS = 400.0

    /**
     * 连续几次判为跳点就认定"轨迹本身错了"，清空重来。
     *
     * 单次跳点是解码错误，丢掉就行；连着三次都接不上，多半是先前那段轨迹
     * 本身就是伪解（比如开机时全局解码解出的镜像点）。
     */
    private const val REANCHOR_AFTER = 3

    /**
     * 追加一个位置点，返回更新后的飞机。
     *
     * **位置与航迹是同一个决定**：点位被接受（含孤立点回滚修复）时
     * lat/lon/lastPositionMs 与 trail 一起更新；被判为跳点时**三者都不动** ——
     * 图标绝不能跟着解码错误瞬移，否则一帧坏 CPR（弱信号下靠单比特纠错才
     * 过了 CRC 的位置帧，CPR 字段早已面目全非）就把飞机甩到几百公里外，
     * 下一帧好点又拉回来，在地图上看起来就是"坐标乱跳"。只有连续跳点达到
     * [REANCHOR_AFTER] 次、认定旧锚本身是伪解时，才整体重锚到新位置。
     *
     * 返回整架飞机而不只是新列表，因为判为跳点时还要连带改 [Aircraft.trailRejects]
     * 甚至清空轨迹 —— 这些状态必须一起更新，否则会出现"位置回滚了、计数没清"
     * 的半截状态。
     */
    fun append(a: Aircraft, p: LatLon, nowMs: Long): Aircraft {
        val trail = a.trail
        val last = trail.lastOrNull()
        // 高度报文比位置报文稀疏：这一帧没带高度不等于飞机没高度，沿用上一点，
        // 否则航迹会在每个位置帧上冒出一段"高度未知"的灰色
        val alt = a.altitudeFt ?: last?.altitudeFt
        if (last == null) {
            return a.copy(
                lat = p.lat, lon = p.lon, lastPositionMs = nowMs,
                trail = listOf(TrailPoint(p.lat, p.lon, nowMs, alt)), trailRejects = 0
            )
        }

        // 同一个位置报文会被反复解出：不记，记了只是给航迹添毛刺、白占容量。
        // 位置本身要刷新（它就是最新解），只是不入轨
        if (kotlin.math.abs(last.lat - p.lat) < MIN_STEP_DEG &&
            kotlin.math.abs(last.lon - p.lon) < MIN_STEP_DEG
        ) {
            return a.copy(lat = p.lat, lon = p.lon, lastPositionMs = nowMs, trailRejects = 0)
        }

        val d = AdsbDecoder.distanceKm(last.lat, last.lon, p.lat, p.lon)
        if (d > limitKm(nowMs - last.timeMs)) {
            // 也可能是**上一点**错了：新点若能和更早那个点接上，说明最后那个
            // 是孤立的解码跳点，撤掉它，别在图上留一根尖刺。
            val prev = trail.getOrNull(trail.size - 2)
            if (prev != null) {
                val dPrev = AdsbDecoder.distanceKm(prev.lat, prev.lon, p.lat, p.lon)
                if (dPrev <= limitKm(nowMs - prev.timeMs)) {
                    val fixed = trail.subList(0, trail.size - 1)
                    return a.copy(
                        lat = p.lat, lon = p.lon, lastPositionMs = nowMs,
                        trail = push(fixed, p, nowMs, alt), trailRejects = 0
                    )
                }
            }
            // 连续接不上：不是解码错误，是这段轨迹本身就偏了，重锚
            val rejects = a.trailRejects + 1
            return if (rejects >= REANCHOR_AFTER) {
                a.copy(
                    lat = p.lat, lon = p.lon, lastPositionMs = nowMs,
                    trail = listOf(TrailPoint(p.lat, p.lon, nowMs, alt)), trailRejects = 0
                )
            } else {
                // 跳点：位置钉在原地。一帧坏解码只该表现为"短暂不动"，
                // 不该表现为"瞬移再弹回"
                a.copy(trailRejects = rejects)
            }
        }

        return a.copy(
            lat = p.lat, lon = p.lon, lastPositionMs = nowMs,
            trail = push(trail, p, nowMs, alt), trailRejects = 0
        )
    }

    /** 一次位移在物理上是否可能：速度上限 × 时间差，至少有 [MIN_JUMP_KM] 的余量。 */
    private fun limitKm(dtMs: Long): Double {
        val dt = dtMs.coerceAtLeast(0L) / 1000.0
        return maxOf(MIN_JUMP_KM, MAX_SPEED_MPS * dt / 1000.0)
    }

    private fun push(trail: List<TrailPoint>, p: LatLon, nowMs: Long, altFt: Int?): List<TrailPoint> {
        val out = ArrayList<TrailPoint>(trail.size + 1)
        out.addAll(trail)
        out.add(TrailPoint(p.lat, p.lon, nowMs, altFt))
        return if (out.size > MAX) compact(out) else out
    }

    /**
     * 超容量时按"时间桶 + 形状"重新取样。
     *
     * 为什么不是隔点抽稀：隔点只按顺序数数，转弯处和直线处被砍掉的概率一样，
     * 盘旋的飞机很快变成几个直边。这里先把航迹按 [BUCKET_MS] 切成时间桶
     * （时间分辨率均匀，不会出现"刚飞过的段很密、一小时前很稀"），
     * 再在桶内保留**离首尾弦最远**的点 —— 直线段上的点离弦几乎为零，
     * 自然被淘汰；拐弯的顶点离弦最远，一定留下。
     *
     * 每桶配额由"总容量 ÷ 桶数"反推：三小时（约 721 桶）时每桶 4 点，
     * 跟踪到六小时就自动变成每桶 2 点（只剩首尾），跨度还能继续长。
     * 桶数上限 [MAX] / 2 保证了兜底：再长的时间跨度只会让桶变宽，不会丢段。
     */
    internal fun compact(trail: List<TrailPoint>): List<TrailPoint> {
        if (trail.size <= MAX) return trail
        val startMs = trail.first().timeMs
        val spanMs = (trail.last().timeMs - startMs).coerceAtLeast(0L)
        val buckets = (spanMs / BUCKET_MS).toInt() + 1
        // 每桶至少 2 点（首尾），所以桶数不能超过 MAX/2
        val bucketCount = buckets.coerceIn(1, MAX / 2)
        val quota = (MAX / bucketCount).coerceAtLeast(2)

        val out = ArrayList<TrailPoint>(MAX)
        var i = 0
        while (i < trail.size) {
            val b = bucketOf(trail[i].timeMs, startMs, bucketCount)
            var j = i + 1
            while (j < trail.size && bucketOf(trail[j].timeMs, startMs, bucketCount) == b) j++
            simplifyBucket(trail, i, j, quota, out)
            i = j
        }
        return out
    }

    /** 桶序号；跨度超过桶数上限时并到最后一桶（等于把桶拉宽）。 */
    private fun bucketOf(t: Long, startMs: Long, bucketCount: Int): Int =
        minOf(((t - startMs) / BUCKET_MS).toInt(), bucketCount - 1)

    /**
     * 取 `[from, to)` 这一段里最多 [quota] 个点：首尾必留，其余按离弦距离取最大。
     *
     * 距离是**三维**的（水平 + 高度），否则"水平笔直、一路爬升"的航段会被
     * 当成直线整段压掉，爬升曲线和它的渐变色就全没了。匀速爬升的点仍然落在
     * 三维弦上（本来就不需要中间点），加/减爬升率的地方才会被留下。
     *
     * 用垂距而不是转角：直线上的抖动转角很大、垂距却接近零，用转角会把这些
     * 噪声留在航迹上；而真正的拐点两者都大。
     *
     * 距离小于 [MIN_DEVIATION_DEG] 的点**一个都不留**——直线段因此只占两个点，
     * 省下来的容量全给正在转弯或改高度的那几桶。
     */
    private fun simplifyBucket(
        trail: List<TrailPoint>,
        from: Int,
        to: Int,
        quota: Int,
        out: MutableList<TrailPoint>
    ) {
        val n = to - from
        if (n <= quota) {
            for (k in from until to) out.add(trail[k])
            return
        }
        val a = trail[from]
        val b = trail[to - 1]
        // 经度按纬度收缩，否则高纬度的垂距会被算大
        val cosLat = kotlin.math.cos(Math.toRadians((a.lat + b.lat) * 0.5))
        val baseAlt = a.altitudeFt ?: 0
        val dx = (b.lon - a.lon) * cosLat
        val dy = b.lat - a.lat
        val dz = altZ(b, baseAlt)
        val len2 = dx * dx + dy * dy + dz * dz

        // 中间点到首尾三维连线的距离（度）。点数最多几十个，直接排序即可
        val mid = n - 2
        val scored = ArrayList<Pair<Int, Double>>(mid)
        for (k in from + 1 until to - 1) {
            val p = trail[k]
            val px = (p.lon - a.lon) * cosLat
            val py = p.lat - a.lat
            val pz = altZ(p, baseAlt)
            val d = if (len2 < 1e-18) {
                kotlin.math.sqrt(px * px + py * py + pz * pz)   // 首尾重合：退化成到点的距离
            } else {
                val t = ((px * dx + py * dy + pz * dz) / len2).coerceIn(0.0, 1.0)
                val ex = px - t * dx
                val ey = py - t * dy
                val ez = pz - t * dz
                kotlin.math.sqrt(ex * ex + ey * ey + ez * ez)
            }
            scored.add(k to d)
        }
        val keep = sortedSetOf(from, to - 1)
        val need = quota - 2
        if (need > 0) {
            scored.sortByDescending { it.second }
            var added = 0
            for (s in scored) {
                if (added >= need || s.second <= MIN_DEVIATION_DEG) break
                keep.add(s.first)
                added++
            }
        }
        for (k in keep) out.add(trail[k])
    }

    /** 高度折算成与经纬度同一量纲的"度"：1 ft = 0.3048 m，1 度纬度 ≈ 111 km。 */
    private fun altZ(p: TrailPoint, baseAlt: Int): Double {
        val alt = p.altitudeFt ?: baseAlt
        return (alt - baseAlt) * 0.3048 / 111_000.0
    }
}
