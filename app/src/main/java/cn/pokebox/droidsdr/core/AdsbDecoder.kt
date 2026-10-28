package cn.pokebox.droidsdr.core

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Mode S / ADS-B 报文解析。
 *
 * 全部是纯函数（时间通过参数传入），所以可以拿真实报文直接写单元测试 ——
 * 见 `AdsbDecoderTest`。native 侧只管解出十六进制，所有语义都在这里。
 *
 * 位序约定：报文按 MSB-first 编号，`bit(0)` 是第一个字节的最高位。
 * 这与 ICAO Doc 9871 的"1-based bit 1"对应关系是 `索引 = 位号 - 1`。
 */
object AdsbDecoder {

    /** 呼号的 6-bit 字符表。索引 32 是空格，1-26 是 A-Z，48-57 是 0-9。 */
    private const val CHARSET = "#ABCDEFGHIJKLMNOPQRSTUVWXYZ#####_###############0123456789######"

    private const val HEX = "0123456789ABCDEF"

    /** 最长一次位置配对的有效间隔：超过 10 秒的奇偶帧不能拿来做全局解码。 */
    const val CPR_PAIR_MAX_AGE_MS = 10_000L

    // ---------------------------------------------------------------- 帧级

    /**
     * 解析一帧的帧头（DF 与 ICAO 地址）。
     *
     * 只接受 DF11/17/18：native 侧已经按这三种过滤过，这里再挡一次是为了让
     * 单元测试和外部喂数据时行为一致。
     */
    fun parseFrame(hex: String, rssiDb: Float, corrected: Boolean): AdsbFrame? {
        val b = hexToBytes(hex) ?: return null
        if (b.size != 7 && b.size != 14) return null
        val df = bits(b, 0, 5)
        if (df != 11 && df != 17 && df != 18) return null
        return AdsbFrame(
            hex = hex.uppercase(),
            df = df,
            icao = hex24(bits(b, 8, 24)),
            rssiDb = rssiDb,
            corrected = corrected
        )
    }

    /**
     * 解析一帧里的业务字段。
     *
     * 返回 null 表示这一帧没有可用的业务信息（比如 DF11 只带地址，
     * 或者 TC 是我们还没支持的类别）。
     */
    fun decode(frame: AdsbFrame, nowMs: Long): AdsbUpdate? {
        if (frame.df != 17 && frame.df != 18) return null
        val b = hexToBytes(frame.hex) ?: return null
        if (b.size < 14) return null

        val tc = bits(b, 32, 5)
        return when (tc) {
            in 1..4 -> decodeIdentification(b, frame.icao)
            in 5..8 -> decodeSurfacePosition(b, frame.icao, nowMs)
            in 9..18, in 20..22 -> decodeAirbornePosition(b, frame.icao, nowMs)
            19 -> decodeVelocity(b, frame.icao)
            28 -> decodeStatus(b, frame.icao)
            else -> null
        }
    }

    // ---------------------------------------------------------------- 识别

    private fun decodeIdentification(b: ByteArray, icao: String): AdsbUpdate {
        val sb = StringBuilder(8)
        for (i in 0 until 8) {
            val c = bits(b, 40 + i * 6, 6)
            sb.append(
                when {
                    c in 1..26 -> 'A' + (c - 1)
                    c in 48..57 -> '0' + (c - 48)
                    else -> ' '
                }
            )
        }
        val callsign = sb.toString().trim()
        // TC 1-4 之间的区别是"最小/最大"机型档位，配合 CA 才是完整类别
        return AdsbUpdate(
            icao = icao,
            callsign = callsign.ifBlank { null },
            category = categoryText(bits(b, 32, 5), bits(b, 5, 3))
        )
    }

    /**
     * 机型类别。表来自 ICAO Annex 10 的 Emitter Category，按 TC 分档：
     * TC=4 是最轻的一档（<7000 kg），TC=1 是最重的一档。
     */
    private fun categoryText(tc: Int, ca: Int): String? {
        if (ca == 0) return null
        return when (tc) {
            4 -> when (ca) {
                1 -> "轻型"
                2 -> "小型"
                3 -> "大型"
                4 -> "高尾流"
                5 -> "重型"
                6 -> "高性能"
                7 -> "旋翼机"
                else -> null
            }
            3 -> when (ca) {
                1 -> "小型"
                2 -> "大型"
                3 -> "高尾流"
                4 -> "重型"
                5 -> "高性能"
                6 -> "旋翼机"
                else -> null
            }
            2 -> when (ca) {
                1 -> "大型"
                2 -> "高尾流"
                3 -> "重型"
                4 -> "高性能"
                else -> null
            }
            1 -> when (ca) {
                1 -> "高尾流"
                2 -> "重型"
                3 -> "高性能"
                else -> null
            }
            else -> null
        }
    }

    // ---------------------------------------------------------------- 位置

    private fun decodeAirbornePosition(b: ByteArray, icao: String, nowMs: Long): AdsbUpdate {
        val altRaw = bits(b, 40, 12)
        return AdsbUpdate(
            icao = icao,
            altitudeFt = decodeAltitude(altRaw),
            onGround = false,
            cpr = CprFrame(
                lat = bits(b, 54, 17),
                lon = bits(b, 71, 17),
                odd = bits(b, 53, 1) == 1,
                timeMs = nowMs
            )
        )
    }

    private fun decodeSurfacePosition(b: ByteArray, icao: String, nowMs: Long): AdsbUpdate {
        // 地面位置没有气压高度，用 0 表示"在地面"；速度字段是 7 位的 movement 码，
        // 换算表是分段的，先不显示（地面上看航迹比看速度有用）。
        return AdsbUpdate(
            icao = icao,
            altitudeFt = 0,
            onGround = true,
            cpr = CprFrame(
                lat = bits(b, 54, 17),
                lon = bits(b, 71, 17),
                odd = bits(b, 53, 1) == 1,
                timeMs = nowMs
            )
        )
    }

    /**
     * 12 位气压高度。
     *
     * Q=1 时是 25 ft 步进（绝大多数民航）；Q=0 是 100 ft 的 Gillham 码，
     * 只在 50175 ft 以上或部分军机上出现，这里返回 null 而不是猜一个错值 ——
     * 高度显示错了比不显示更糟。
     */
    fun decodeAltitude(raw: Int): Int? {
        if (raw == 0) return null
        val q = (raw shr 4) and 1
        if (q == 0) return null
        val n = ((raw and 0xFE0) shr 1) or (raw and 0xF)
        return n * 25 - 1000
    }

    // ---------------------------------------------------------------- 速度

    private fun decodeVelocity(b: ByteArray, icao: String): AdsbUpdate? {
        val sub = bits(b, 37, 3)
        return when (sub) {
            1, 2 -> {
                // 地速：东西/南北各一个 10 位分量，值 1 表示 0 kt，0 表示无信息
                val ewRaw = bits(b, 46, 10)
                val nsRaw = bits(b, 57, 10)
                if (ewRaw == 0 || nsRaw == 0) return null
                val vx = (ewRaw - 1) * if (bits(b, 45, 1) == 1) -1 else 1
                val vy = (nsRaw - 1) * if (bits(b, 56, 1) == 1) -1 else 1
                val speed = sqrt((vx * vx + vy * vy).toDouble()).roundToInt()
                // 航迹角从正北顺时针：atan2(东, 北)
                var track = Math.toDegrees(atan2(vx.toDouble(), vy.toDouble())).toFloat()
                if (track < 0) track += 360f
                AdsbUpdate(
                    icao = icao,
                    groundSpeedKt = speed,
                    trackDeg = track,
                    verticalRateFpm = decodeVerticalRate(b)
                )
            }
            3, 4 -> {
                val headingValid = bits(b, 45, 1) == 1
                val heading = bits(b, 46, 10)
                val airspeed = bits(b, 57, 10)
                AdsbUpdate(
                    icao = icao,
                    groundSpeedKt = if (airspeed > 0) airspeed - 1 else null,
                    trackDeg = if (headingValid) heading * 360f / 1024f else null,
                    verticalRateFpm = decodeVerticalRate(b)
                )
            }
            else -> null
        }
    }

    private fun decodeVerticalRate(b: ByteArray): Int? {
        val vr = bits(b, 69, 9)
        if (vr == 0) return null
        val sign = if (bits(b, 68, 1) == 1) -1 else 1
        return (vr - 1) * 64 * sign
    }

    // ---------------------------------------------------------------- 状态

    private fun decodeStatus(b: ByteArray, icao: String): AdsbUpdate? {
        val sub = bits(b, 40, 5)
        if (sub != 1) return null   // 只有 subtype 1 带 squawk
        return AdsbUpdate(icao = icao, squawk = decodeSquawk13(bits(b, 48, 13)))
    }

    /** 13 位 Mode A 码 → 4 位八进制应答机编码（A/B/C/D 各 3 位）。 */
    fun decodeSquawk13(v: Int): String {
        fun one(i: Int) = (v shr i) and 1
        val a = (one(7) shl 2) or (one(9) shl 1) or one(11)
        val bb = (one(1) shl 2) or (one(3) shl 1) or one(5)
        val c = (one(8) shl 2) or (one(10) shl 1) or one(12)
        val d = (one(0) shl 2) or (one(2) shl 1) or one(4)
        return "$a$bb$c$d"
    }

    // ---------------------------------------------------------------- CPR

    /**
     * 纬度分区数 NL(lat)。
     *
     * 用 dump1090 的预计算表（1090-WP-9-14）而不是 acos 公式：公式在极点附近
     * 会因为浮点误差跳变，表中每个边界都是 ICAO 文件里给死的值。
     */
    private val NL_LAT = doubleArrayOf(
        10.47047130, 14.82817437, 18.18626357, 21.02939493, 23.54504487,
        25.82924707, 27.93898710, 29.91135686, 31.77209708, 33.53993436,
        35.22899598, 36.85025108, 38.41241892, 39.92256684, 41.38651832,
        42.80914012, 44.19454951, 45.54626723, 46.86733252, 48.16039128,
        49.42776439, 50.67150166, 51.89342469, 53.09516153, 54.27817472,
        55.44378444, 56.59318756, 57.72747354, 58.84763776, 59.95459277,
        61.04917774, 62.13216659, 63.20427479, 64.26616523, 65.31845310,
        66.36171008, 67.39646774, 68.42322022, 69.44242631, 70.45451075,
        71.45986473, 72.45884545, 73.45177442, 74.43893416, 75.42056257,
        76.39684391, 77.36789461, 78.33374083, 79.29428225, 80.24923213,
        81.19801349, 82.13956981, 83.07199445, 83.99173563, 84.89166191,
        85.75541621, 86.53536998
    )

    fun cprNL(lat: Double): Int {
        val a = abs(lat)
        if (a >= 87.0) return if (a == 87.0) 2 else 1
        for (i in NL_LAT.indices) {
            if (a < NL_LAT[i]) return 59 - i
        }
        return 2
    }

    /**
     * 全局 CPR 解码：用一对奇偶帧解出绝对位置。
     *
     * [preferOdd] 表示"哪一帧更新"—— 解出的纬度必须来自较新的那一帧，
     * 否则飞机高速移动时位置会滞后一帧。
     */
    fun decodeGlobalCpr(even: CprFrame, odd: CprFrame, preferOdd: Boolean): LatLon? {
        if (even.odd || !odd.odd) return null
        if (abs(even.timeMs - odd.timeMs) > CPR_PAIR_MAX_AGE_MS) return null

        val latEven = even.lat / 131072.0
        val latOdd = odd.lat / 131072.0
        val j = floor(59.0 * latEven - 60.0 * latOdd + 0.5)
        var latE = 6.0 * (modPos(j, 60.0) + latEven)
        var latO = (360.0 / 59.0) * (modPos(j, 59.0) + latOdd)
        // 南半球：CPR 的纬度是 0..360 的环，超过 270 表示西经/南纬
        if (latE >= 270.0) latE -= 360.0
        if (latO >= 270.0) latO -= 360.0
        if (latE < -90.0 || latE > 90.0 || latO < -90.0 || latO > 90.0) return null
        if (cprNL(latE) != cprNL(latO)) return null

        val lat = if (preferOdd) latO else latE
        val nl = cprNL(lat)
        val ni = max(nl - if (preferOdd) 1 else 0, 1)
        val m = floor(
            even.lon * (nl - 1) / 131072.0 - odd.lon * nl / 131072.0 + 0.5
        )
        val lonCpr = if (preferOdd) odd.lon else even.lon
        var lon = (360.0 / ni) * (modPos(m, ni.toDouble()) + lonCpr / 131072.0)
        if (lon > 180.0) lon -= 360.0
        return LatLon(lat, lon)
    }

    /**
     * 本地 CPR 解码：单帧 + 已知参考位置。
     *
     * 拿到接收机坐标后用它，比全局解码快一倍（不用等奇偶配对），
     * 而且飞机刚出现时就能定位。
     */
    fun decodeLocalCpr(cpr: CprFrame, refLat: Double, refLon: Double): LatLon? {
        val dLat = 360.0 / (if (cpr.odd) 59.0 else 60.0)
        val latCpr = cpr.lat / 131072.0
        val j = floor(refLat / dLat) + floor(0.5 + modPos(refLat, dLat) / dLat - latCpr)
        val lat = dLat * (j + latCpr)
        if (lat < -90.0 || lat > 90.0) return null

        val nl = cprNL(lat)
        if (nl == 0) return null
        val ni = max(nl - if (cpr.odd) 1 else 0, 1)
        val dLon = 360.0 / ni
        val lonCpr = cpr.lon / 131072.0
        val m = floor(refLon / dLon) + floor(0.5 + modPos(refLon, dLon) / dLon - lonCpr)
        var lon = dLon * (m + lonCpr)
        if (lon > 180.0) lon -= 360.0
        if (lon < -180.0) return null
        return LatLon(lat, lon)
    }

    /**
     * 地面 CPR 解码：单帧 + 参考位置。
     *
     * 与空中的区别是网格：地面的纬度分区是 90° 而不是 360°，因此**必须**有参考位置，
     * 而且解出的点要挑离参考点最近的那个（差超过 45° 说明跨了半个网格，要 ±90° 修正）。
     * dump1090 的 decodeCPRSurface() 就是这么做的 —— 用空中飞机的位置当参考，
     * 因为能收到地面滑行目标的机场，附近一定也有空中目标。
     */
    fun decodeSurfaceCpr(cpr: CprFrame, refLat: Double, refLon: Double): LatLon? {
        val dlat = if (cpr.odd) 90.0 / 59.0 else 90.0 / 60.0
        val latCpr = cpr.lat / 131072.0
        val j = floor(refLat / dlat) + floor(0.5 + modPos(refLat, dlat) / dlat - latCpr)
        var lat = dlat * (j + latCpr)

        if (abs(lat - refLat) > 45.0) {
            lat += if (lat > refLat) -90.0 else 90.0
        }
        if (lat < -90.0 || lat > 90.0) return null

        val nl = cprNL(lat)
        val ni = max(nl - if (cpr.odd) 1 else 0, 1)
        val dlon = 90.0 / ni
        val lonCpr = cpr.lon / 131072.0
        val m = floor(refLon / dlon) + floor(0.5 + modPos(refLon, dlon) / dlon - lonCpr)
        var lon = dlon * (m + lonCpr)
        if (lon > 180.0) lon -= 360.0
        if (lon < -180.0) return null
        return LatLon(lat, lon)
    }

    // ---------------------------------------------------------------- 几何

    /** 大圆距离（km）。 */
    fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2).pow(2) +
                cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
        return 2.0 * r * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    /** 从点 1 看点 2 的方位角（度，正北为 0，顺时针）。 */
    fun bearingDeg(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val p1 = Math.toRadians(lat1)
        val p2 = Math.toRadians(lat2)
        val dl = Math.toRadians(lon2 - lon1)
        val y = sin(dl) * cos(p2)
        val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
        var b = Math.toDegrees(atan2(y, x)).toFloat()
        if (b < 0) b += 360f
        return b
    }

    // ---------------------------------------------------------------- 底层

    private fun modPos(a: Double, b: Double): Double {
        val r = a % b
        return if (r < 0) r + b else r
    }

    private fun bit(b: ByteArray, i: Int): Int =
        (b[i shr 3].toInt() shr (7 - (i and 7))) and 1

    private fun bits(b: ByteArray, start: Int, len: Int): Int {
        var v = 0
        for (i in 0 until len) {
            v = (v shl 1) or bit(b, start + i)
        }
        return v
    }

    private fun hex24(v: Int): String = buildString(6) {
        for (i in 5 downTo 0) append(HEX[(v shr (i * 4)) and 0xF])
    }

    private fun hexToBytes(hex: String): ByteArray? {
        if (hex.length % 2 != 0) return null
        val out = ByteArray(hex.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex[i * 2], 16)
            val lo = Character.digit(hex[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }
}
