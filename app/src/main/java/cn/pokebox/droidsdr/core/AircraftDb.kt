package cn.pokebox.droidsdr.core

import android.content.Context

/**
 * 离线机型库：ICAO 24 位地址 → 机型代码 / 全称。
 *
 * ADS-B 报文里**没有**机型字段（TC1-4 只带呼号，TC31 也不带型号），真实航班应用都是
 * 拿 ICAO 地址查库。数据来自 tar1090-db，由 `tools/build_aircraft_db.py` 转成紧凑二进制
 * 放进 assets；库里没有的地址返回 null，界面退化成通用固定翼剪影（或按 ADS-B 类别画），
 * 而不是猜一个型号。
 *
 * 二进制布局见生成脚本头部注释。查表用二分，几十万条记录也就十几次比较。
 */
object AircraftDb {

    class Entry(val code: String, val name: String)

    private var hex = IntArray(0)
    private var typeIdx = ShortArray(0)
    private var types = emptyArray<Entry>()

    @Volatile
    private var loaded = false

    /** 机型库是否可用。不可用时界面全部退化成红点，不影响解调。 */
    val available: Boolean get() = hex.isNotEmpty()

    /** 载入机型库。重复调用无害；读不到 assets 时静默降级。 */
    fun init(ctx: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            runCatching { parse(ctx.assets.open("aircraft.bin").use { it.readBytes() }) }
            loaded = true
        }
    }

    fun lookup(icao: String): Entry? {
        if (!available || icao.length != 6) return null
        val key = runCatching { icao.toInt(16) }.getOrNull() ?: return null
        var lo = 0
        var hi = hex.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val v = hex[mid]
            when {
                v < key -> lo = mid + 1
                v > key -> hi = mid - 1
                else -> {
                    val i = typeIdx[mid].toInt() and 0xFFFF
                    return types.getOrNull(i)
                }
            }
        }
        return null
    }

    /** 解析二进制库。抽成 internal 是为了能用合成数据单测格式解析。 */
    internal fun parse(buf: ByteArray) {
        // 先把旧数据清掉：解析失败时宁可"查不到"，也不要留着上一次的表
        hex = IntArray(0)
        typeIdx = ShortArray(0)
        types = emptyArray()
        if (buf.size < 10) return
        if (buf[0] != 'A'.code.toByte() || buf[1] != 'C'.code.toByte() ||
            buf[2] != 'D'.code.toByte() || buf[3] != '1'.code.toByte()
        ) return

        var p = 4
        fun u16(): Int {
            val v = (buf[p].toInt() and 0xFF) or ((buf[p + 1].toInt() and 0xFF) shl 8)
            p += 2
            return v
        }

        val count = (buf[p].toInt() and 0xFF) or ((buf[p + 1].toInt() and 0xFF) shl 8) or
            ((buf[p + 2].toInt() and 0xFF) shl 16) or ((buf[p + 3].toInt() and 0xFF) shl 24)
        p += 4
        if (count <= 0 || buf.size < p + count * 5 + 2) return

        val h = IntArray(count)
        val t = ShortArray(count)
        for (i in 0 until count) {
            h[i] = ((buf[p].toInt() and 0xFF) shl 16) or
                ((buf[p + 1].toInt() and 0xFF) shl 8) or (buf[p + 2].toInt() and 0xFF)
            t[i] = (u16At(buf, p + 3)).toShort()
            p += 5
        }

        val nameCount = u16()
        val list = ArrayList<Entry>(nameCount)
        repeat(nameCount) {
            if (p >= buf.size) return@repeat
            val cl = buf[p].toInt() and 0xFF
            p++
            val code = String(buf, p, cl, Charsets.US_ASCII)
            p += cl
            val nl = buf[p].toInt() and 0xFF
            p++
            val name = String(buf, p, nl, Charsets.UTF_8)
            p += nl
            list += Entry(code, name)
        }

        hex = h
        typeIdx = t
        types = list.toTypedArray()
    }

    private fun u16At(b: ByteArray, i: Int) =
        (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
}
