package cn.pokebox.droidsdr.core

import cn.pokebox.droidsdr.core.i18n.I18n

import android.content.Context

/**
 * 离线航司库：ICAO 三字呼号 → 运营人名称 / 国家 / 无线电呼号。
 *
 * ADS-B 报文里没有"航空公司"字段，呼号的前三位是 ICAO 指定的三字代码（Doc 8585），
 * 由各国主管部门报备，属于公开的官方数据。数据来自 tar1090-db 的 operators.js，
 * 由 `tools/build_airline_db.py` 转成紧凑二进制放进 assets。
 *
 * 只做**查表**：查不到就返回 null，界面显示"未收录"。绝不按国家、机型或猜测
 * 拼一个名字出来 —— 把 A 航认成 B 航会直接影响使用者对目标的判断。
 *
 * 二进制布局见生成脚本头部注释。查表用二分。
 */
object AirlineDb {

    class Entry(val code: String, val name: String, val country: String, val radio: String)

    private var codes: Array<String> = emptyArray()
    private var entries: Array<Entry> = emptyArray()

    @Volatile
    private var loaded = false

    /** 航司库是否可用。不可用时只走内置的中文常用航司表。 */
    val available: Boolean get() = codes.isNotEmpty()

    /** 库里的三字码条数（诊断/测试用）。 */
    val size: Int get() = codes.size

    fun init(ctx: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            runCatching { parse(ctx.assets.open("airlines.bin").use { it.readBytes() }) }
            loaded = true
        }
    }

    fun lookup(code: String?): Entry? {
        if (codes.isEmpty()) return null
        val c = code?.trim()?.uppercase() ?: return null
        if (c.length != 3) return null
        var lo = 0
        var hi = codes.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            when (val v = codes[mid]) {
                c -> return entries[mid]
                else -> if (v < c) lo = mid + 1 else hi = mid - 1
            }
        }
        return null
    }

    /**
     * 国家英文名 → 中文。只覆盖 1090 MHz 上常见的注册国；没收录的照抄英文，
     * 不猜、不缩写成别的国家。
     */
    fun countryLabel(en: String): String = if (!I18n.isChinese) en else COUNTRY_ZH[en] ?: en

    private val COUNTRY_ZH: Map<String, String> = mapOf(
        "China" to "中国", "Hong Kong" to "中国香港", "Macao" to "中国澳门",
        "Macau" to "中国澳门", "Taiwan" to "中国台湾",
        "United States" to "美国", "Canada" to "加拿大", "Mexico" to "墨西哥",
        "Brazil" to "巴西", "Argentina" to "阿根廷", "Chile" to "智利",
        "United Kingdom" to "英国", "Ireland" to "爱尔兰", "France" to "法国",
        "Germany" to "德国", "Netherlands" to "荷兰", "Belgium" to "比利时",
        "Switzerland" to "瑞士", "Austria" to "奥地利", "Spain" to "西班牙",
        "Portugal" to "葡萄牙", "Italy" to "意大利", "Greece" to "希腊",
        "Poland" to "波兰", "Czech Republic" to "捷克", "Romania" to "罗马尼亚",
        "Bulgaria" to "保加利亚", "Sweden" to "瑞典", "Norway" to "挪威",
        "Denmark" to "丹麦", "Finland" to "芬兰", "Iceland" to "冰岛",
        "Russia" to "俄罗斯", "Ukraine" to "乌克兰", "Belarus" to "白俄罗斯",
        "Kazakhstan" to "哈萨克斯坦", "Kyrgyzstan" to "吉尔吉斯斯坦",
        "Georgia" to "格鲁吉亚", "Turkey" to "土耳其", "Israel" to "以色列",
        "United Arab Emirates" to "阿联酋", "Qatar" to "卡塔尔",
        "Saudi Arabia" to "沙特阿拉伯", "Iran" to "伊朗", "Iraq" to "伊拉克",
        "Pakistan" to "巴基斯坦", "India" to "印度", "Japan" to "日本",
        "South Korea" to "韩国", "Korea" to "韩国", "Thailand" to "泰国",
        "Viet Nam" to "越南", "Vietnam" to "越南", "Malaysia" to "马来西亚",
        "Singapore" to "新加坡", "Indonesia" to "印度尼西亚",
        "Philippines" to "菲律宾", "Australia" to "澳大利亚",
        "New Zealand" to "新西兰", "South Africa" to "南非", "Egypt" to "埃及",
        "Nigeria" to "尼日利亚", "Kenya" to "肯尼亚", "Ethiopia" to "埃塞俄比亚",
        "Malta" to "马耳他", "Ireland " to "爱尔兰",
    )

    /** 解析二进制库。抽成 internal 是为了能用合成数据单测格式解析。 */
    internal fun parse(buf: ByteArray) {
        codes = emptyArray()
        entries = emptyArray()
        if (buf.size < 8) return
        if (buf[0] != 'A'.code.toByte() || buf[1] != 'L'.code.toByte() ||
            buf[2] != 'D'.code.toByte() || buf[3] != '1'.code.toByte()
        ) return

        var p = 4
        val count = (buf[p].toInt() and 0xFF) or ((buf[p + 1].toInt() and 0xFF) shl 8) or
            ((buf[p + 2].toInt() and 0xFF) shl 16) or ((buf[p + 3].toInt() and 0xFF) shl 24)
        p += 4
        if (count <= 0) return

        val cs = ArrayList<String>(count)
        val list = ArrayList<Entry>(count)
        repeat(count) {
            if (p >= buf.size) return@repeat
            fun field(): String {
                if (p >= buf.size) return ""
                val n = buf[p].toInt() and 0xFF
                p++
                val end = minOf(p + n, buf.size)
                val s = String(buf, p, end - p, Charsets.UTF_8)
                p = end
                return s
            }
            val code = field()
            val name = field()
            val country = field()
            val radio = field()
            if (code.length != 3) return@repeat
            cs += code
            list += Entry(code, name, country, radio)
        }

        codes = cs.toTypedArray()
        entries = list.toTypedArray()
    }
}
