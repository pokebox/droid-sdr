package cn.pokebox.droidsdr.core

/**
 * WGS-84 ↔ GCJ-02（"火星坐标"）转换。
 *
 * ADS-B 报文里的经纬度是 WGS-84；高德地图的坐标系是 GCJ-02。两者直接混用会
 * 产生 50–500 m 的偏移 —— 对几十公里外的飞机无所谓，但"我"的位置、距离圆的
 * 圆心会明显偏出实际位置，看着像定位不准。
 *
 * 算法是国家测绘局公布的公开偏移公式（非线性加偏），各大地图 SDK 通用。
 * 逆变换用一次迭代逼近：正向公式不可解析求逆，迭代两次误差已在 1 m 内，
 * 够本场景使用。
 *
 * 境外坐标不做偏移（GCJ-02 只在中国范围内加偏）。
 */
object ChinaCoord {

    /** 克拉索夫斯基椭球长半轴 */
    private const val A = 6378245.0

    /** 第一偏心率平方 */
    private const val EE = 0.00669342162296594323

    fun wgs84ToGcj02(lat: Double, lon: Double): LatLon {
        if (outOfChina(lat, lon)) return LatLon(lat, lon)
        val dLat = transformLat(lon - 105.0, lat - 35.0)
        val dLon = transformLon(lon - 105.0, lat - 35.0)
        val radLat = lat / 180.0 * Math.PI
        var magic = Math.sin(radLat)
        magic = 1 - EE * magic * magic
        val sqrtMagic = Math.sqrt(magic)
        val outLat = lat + (dLat * 180.0) / ((A * (1 - EE)) / (magic * sqrtMagic) * Math.PI)
        val outLon = lon + (dLon * 180.0) / (A / sqrtMagic * Math.cos(radLat) * Math.PI)
        return LatLon(outLat, outLon)
    }

    fun gcj02ToWgs84(lat: Double, lon: Double): LatLon {
        if (outOfChina(lat, lon)) return LatLon(lat, lon)
        var wgsLat = lat
        var wgsLon = lon
        // 反向迭代：把"当前估计值加偏后"与目标比较，按差值回退
        repeat(2) {
            val fwd = wgs84ToGcj02(wgsLat, wgsLon)
            wgsLat -= fwd.lat - lat
            wgsLon -= fwd.lon - lon
        }
        return LatLon(wgsLat, wgsLon)
    }

    /** 粗略判断是否在中国范围外。南海诸岛按境内处理。 */
    private fun outOfChina(lat: Double, lon: Double): Boolean =
        lon < 72.004 || lon > 137.8347 || lat < 0.8293 || lat > 55.8271

    private fun transformLat(x: Double, y: Double): Double {
        var ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * Math.sqrt(Math.abs(x))
        ret += (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0
        ret += (20.0 * Math.sin(y * Math.PI) + 40.0 * Math.sin(y / 3.0 * Math.PI)) * 2.0 / 3.0
        ret += (160.0 * Math.sin(y / 12.0 * Math.PI) + 320.0 * Math.sin(y * Math.PI / 30.0)) * 2.0 / 3.0
        return ret
    }

    private fun transformLon(x: Double, y: Double): Double {
        var ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * Math.sqrt(Math.abs(x))
        ret += (20.0 * Math.sin(6.0 * x * Math.PI) + 20.0 * Math.sin(2.0 * x * Math.PI)) * 2.0 / 3.0
        ret += (20.0 * Math.sin(x * Math.PI) + 40.0 * Math.sin(x / 3.0 * Math.PI)) * 2.0 / 3.0
        ret += (150.0 * Math.sin(x / 12.0 * Math.PI) + 300.0 * Math.sin(x / 30.0 * Math.PI)) * 2.0 / 3.0
        return ret
    }
}
