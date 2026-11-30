package cn.pokebox.droidsdr.ui.map

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import cn.pokebox.droidsdr.core.Aircraft
import cn.pokebox.droidsdr.core.LatLon
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 天线覆盖范围的累积器。
 *
 * 思路很直接：每收到一架**有位置**的飞机，就记一条"从我到它"的方位与距离。
 * 方位按 [BIN_DEG] 分格，每格只留最远的一次 —— 于是把所有格子的最远点连起来，
 * 就是这个天线在这个方向上的实际可达距离。格子为空表示那个方向从来没收到过东西
 * （被地形挡住、或者确实没飞机），空着不画，不做插值补齐。
 *
 * 线程：只在 Compose 的 LaunchedEffect 里读写（主线程），不加锁。
 */
class RadarCoverage {

    companion object {
        /** 方位格宽度。2° 在 100 km 处约 3.5 km，比飞机图标密得多，够用又不至于抖。 */
        const val BIN_DEG = 2f
        const val BINS = (360f / BIN_DEG).toInt()

        /**
         * 连线/采样点的上限。
         *
         * 每帧都要把这些点投影一次，几千条线在拖动地图时会明显掉帧；
         * 800 条已经能铺满整张覆盖图，超了就把最老的挤掉（覆盖形状由方位格负责，
         * 挤掉的只是装饰性的连线）。
         */
        const val MAX_SPOKES = 800
    }

    /** 一条连线：方位角（度）+ 距离（km）。 */
    class Sample(val bearing: Float, val distanceKm: Float)

    private val binKm = FloatArray(BINS)
    private val spokes = LinkedHashMap<String, Sample>()

    /**
     * 数据版本号。绘制阶段读它建立重绘依赖 —— 这个对象本身不变，
     * 靠 +1 告诉 Canvas"有新数据了"。
     */
    var revision by mutableIntStateOf(0)
        private set

    /** 各方位格收到过的最远距离（km）。0 = 这个方向没收到过。 */
    fun binAt(index: Int): Float = binKm[index]

    fun samples(): Collection<Sample> = spokes.values

    /**
     * 最远的一次接收（km）。做成了 State：地图标题要显示它，读到变化才会重算文案。
     */
    var maxKm by mutableFloatStateOf(0f)
        private set

    /** 参与过统计的采样点数（不是飞机架次）。 */
    val sampleCount: Int get() = spokes.size

    /**
     * 用一帧目标列表更新覆盖范围。
     *
     * 只吃 [Aircraft.distanceKm] / [Aircraft.bearingDeg] —— 这两个值由引擎在
     * 有接收机位置时算好，没有定位就一律为空，覆盖图也就没有数据可画。
     */
    fun ingest(list: List<Aircraft>) {
        var changed = false
        for (a in list) {
            val bearing = a.bearingDeg ?: continue
            val dist = a.distanceKm?.toFloat() ?: continue
            if (dist <= 0f || !dist.isFinite()) continue

            val norm = ((bearing % 360f) + 360f) % 360f
            val idx = (norm / BIN_DEG).toInt().coerceIn(0, BINS - 1)
            if (dist > binKm[idx]) {
                binKm[idx] = dist
                changed = true
            }
            if (dist > maxKm) maxKm = dist

            // 采样点按"目标 + 方位格 + 2 km 距离格"去重：一架飞机飞过去会留下
            // 一串点（看得出航向），但盘旋时也不会把缓冲撑爆
            val key = a.icao + "/" + idx + "/" + (dist / 2f).toInt()
            if (!spokes.containsKey(key)) {
                spokes[key] = Sample(norm, dist)
                changed = true
                while (spokes.size > MAX_SPOKES) {
                    val it = spokes.entries.iterator()
                    if (!it.hasNext()) break
                    it.next()
                    it.remove()
                }
            }
        }
        if (changed) revision++
    }

    /** 清空累积结果，之后继续按新收到的目标重新积累。 */
    fun reset() {
        binKm.fill(0f)
        spokes.clear()
        maxKm = 0f
        revision++
    }
}

/** 地球平均半径（km）。只用于把"方位 + 距离"换回经纬度。 */
private const val EARTH_KM = 6371.0

/**
 * 从 [lat]/[lon] 出发，沿 [bearingDeg] 走 [km] 公里后的经纬度。
 *
 * 覆盖图的扇形与连线都是按"方位 + 距离"存的，画的时候必须还原成经纬度再投影 ——
 * 直接把公里数按像素换算会在高纬度或大屏幕上产生明显偏差（经度方向被压缩）。
 */
fun destination(lat: Double, lon: Double, bearingDeg: Float, km: Float): LatLon {
    val d = km / EARTH_KM
    val brg = Math.toRadians(bearingDeg.toDouble())
    val lat1 = Math.toRadians(lat)
    val lon1 = Math.toRadians(lon)
    val sinLat2 = sin(lat1) * cos(d) + cos(lat1) * sin(d) * cos(brg)
    val lat2 = asin(sinLat2.coerceIn(-1.0, 1.0))
    val lon2 = lon1 + atan2(sin(brg) * sin(d) * cos(lat1), cos(d) - sin(lat1) * sinLat2)
    return LatLon(Math.toDegrees(lat2), Math.toDegrees(lon2))
}

/** 两点间大圆距离（km）。用来验 [destination] 的往返一致。 */
internal fun greatCircleKm(a: LatLon, b: LatLon): Double {
    val dLat = Math.toRadians(b.lat - a.lat)
    val dLon = Math.toRadians(b.lon - a.lon)
    val h = sin(dLat / 2) * sin(dLat / 2) +
        cos(Math.toRadians(a.lat)) * cos(Math.toRadians(b.lat)) * sin(dLon / 2) * sin(dLon / 2)
    return 2 * EARTH_KM * asin(sqrt(h.coerceIn(0.0, 1.0)))
}
