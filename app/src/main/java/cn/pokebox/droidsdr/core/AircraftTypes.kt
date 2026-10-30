package cn.pokebox.droidsdr.core

/** 机型大类。只做图标能分辨的粒度 —— 图标上分不出 A320 和 B737 的差别。 */
enum class AircraftClass { NARROW, WIDE, FOUR_ENGINE, TURBOPROP, HELICOPTER, LIGHT, FIGHTER }

/** 航空公司：中文名 + IATA 二字码 + 品牌色。二字码与颜色用来在地图上画航司徽章。 */
class Airline(val name: String, val iata: String, val color: Long)

/**
 * 呼号/机型代码 → 人读的名字与图标大类。
 *
 * 两条都是纯查表，不联网：
 * - 航空公司：ADS-B 呼号前三位就是 ICAO 三字代码（CCA1234 → 中国国际航空）；
 * - 机型大类：按机型代码前缀归并（B738 → 波音 737 → 窄体双发）。
 *
 * 表里没有的一律返回 null，界面显示原始代码或红点 —— 不猜。
 */
object AircraftTypes {

    /**
     * ICAO 三字呼号 → 航空公司。
     *
     * 只收有把握的：宁可显示原始前缀，也不要把国航认成别家。国内主要航司 +
     * 常见外航，覆盖日常 1090 MHz 上绝大多数目标。品牌色取各家主色的近似值，
     * 只用于图标旁的小徽章，不做精确还原。
     */
    private val AIRLINES: Map<String, Airline> = mapOf(
        // 中国内地
        "CCA" to Airline("中国国际航空", "CA", 0xFFC8102E),
        "CSN" to Airline("中国南方航空", "CZ", 0xFF00539F),
        "CES" to Airline("中国东方航空", "MU", 0xFFDA1E28),
        "CHH" to Airline("海南航空", "HU", 0xFFD71920),
        "CSZ" to Airline("深圳航空", "ZH", 0xFFC8102E),
        "CQH" to Airline("春秋航空", "9C", 0xFF00954C),
        "CSC" to Airline("四川航空", "3U", 0xFFE2231A),
        "CDG" to Airline("山东航空", "SC", 0xFF1B5EAB),
        "CXA" to Airline("厦门航空", "MF", 0xFF1B75BB),
        "CKG" to Airline("重庆航空", "OQ", 0xFFC8102E),
        "DKH" to Airline("吉祥航空", "HO", 0xFFE60012),
        "GCR" to Airline("天津航空", "GS", 0xFF0072BC),
        "HXA" to Airline("华夏航空", "G5", 0xFF00843D),
        "LKE" to Airline("祥鹏航空", "8L", 0xFFF39800),
        "CQN" to Airline("昆明航空", "KY", 0xFF0066B3),
        "OKA" to Airline("奥凯航空", "BK", 0xFFE4002B),
        "RLH" to Airline("瑞丽航空", "DR", 0xFF0093DD),
        "CUH" to Airline("乌鲁木齐航空", "UQ", 0xFF00843D),
        "CYZ" to Airline("中国邮政航空", "CF", 0xFF00703C),
        "CKK" to Airline("中国货运航空", "CK", 0xFF00539F),
        "CSJ" to Airline("顺丰航空", "O3", 0xFF1A1A1A),
        "CGO" to Airline("中国国际货运航空", "CA", 0xFFC8102E),
        // 港澳台
        "CPA" to Airline("国泰航空", "CX", 0xFF005D63),
        "CRK" to Airline("香港航空", "HX", 0xFFB31B1B),
        "HKC" to Airline("香港货运航空", "RH", 0xFF6A1B9A),
        "CAL" to Airline("中华航空", "CI", 0xFF0F4C81),
        "EVA" to Airline("长荣航空", "BR", 0xFF00693E),
        "MDA" to Airline("华信航空", "AE", 0xFF1F6FB2),
        "AMU" to Airline("澳门航空", "NX", 0xFF00843D),
        // 日韩
        "JAL" to Airline("日本航空", "JL", 0xFFB81C22),
        "ANA" to Airline("全日空", "NH", 0xFF13448F),
        "APJ" to Airline("空之子航空", "7G", 0xFFF39800),
        "KAL" to Airline("大韩航空", "KE", 0xFF0F4C9C),
        "AAR" to Airline("韩亚航空", "OZ", 0xFFC8102E),
        "JJA" to Airline("济州航空", "7C", 0xFFFF6E1F),
        // 东南亚
        "SIA" to Airline("新加坡航空", "SQ", 0xFF1B3A6B),
        "TGW" to Airline("酷航", "TR", 0xFFFFD100),
        "THA" to Airline("泰国国际航空", "TG", 0xFF5B2C83),
        "MAS" to Airline("马来西亚航空", "MH", 0xFF1B3A6B),
        "AXM" to Airline("亚洲航空", "AK", 0xFFE4002B),
        "CEB" to Airline("宿务太平洋", "5J", 0xFFFFD100),
        "VJC" to Airline("越捷航空", "VJ", 0xFFE4002B),
        "HVN" to Airline("越南航空", "VN", 0xFF00693E),
        "GIA" to Airline("印尼鹰航", "GA", 0xFF1B75BB),
        // 中东
        "UAE" to Airline("阿联酋航空", "EK", 0xFFD71921),
        "QTR" to Airline("卡塔尔航空", "QR", 0xFF5C0632),
        "ETD" to Airline("阿提哈德航空", "EY", 0xFFBD8B13),
        "SVA" to Airline("沙特航空", "SV", 0xFF00693E),
        "FDB" to Airline("迪拜航空", "FZ", 0xFFE4002B),
        // 欧美
        "BAW" to Airline("英国航空", "BA", 0xFF1B3A6B),
        "AFR" to Airline("法国航空", "AF", 0xFF1B3A6B),
        "DLH" to Airline("汉莎航空", "LH", 0xFF0F2B5B),
        "KLM" to Airline("荷兰皇家航空", "KL", 0xFF00A1DE),
        "SWR" to Airline("瑞士国际航空", "LX", 0xFFD71920),
        "IBE" to Airline("西班牙航空", "IB", 0xFFD71920),
        "AAL" to Airline("美国航空", "AA", 0xFF1B3A6B),
        "DAL" to Airline("达美航空", "DL", 0xFF003A70),
        "UAL" to Airline("美国联合航空", "UA", 0xFF002244),
        "FDX" to Airline("联邦快递", "FX", 0xFF4D148C),
        "UPS" to Airline("联合包裹", "5X", 0xFF351C15),
        "QFA" to Airline("澳洲航空", "QF", 0xFFE40000),
        "ANZ" to Airline("新西兰航空", "NZ", 0xFF1A1A1A),
        "ACA" to Airline("加拿大航空", "AC", 0xFFD0021B)
    )

    fun airlineOf(callsign: String?): String? = airlineInfoOf(callsign)?.name

    fun airlineInfoOf(callsign: String?): Airline? {
        val code = airlineCodeOf(callsign) ?: return null
        return AIRLINES[code]
    }

    /** 呼号里的三字代码，表里没有时用来提示"这是哪家（未收录）"。 */
    fun airlineCodeOf(callsign: String?): String? {
        val cs = callsign?.trim()?.uppercase() ?: return null
        if (cs.length < 4) return null
        val code = cs.substring(0, 3)
        return if (code.any { it !in 'A'..'Z' }) null else code
    }

    private fun starts(code: String, vararg prefixes: String) =
        prefixes.any { code.startsWith(it) }

    /**
     * 机型代码 → 图标大类。
     *
     * 只按前缀判大类，具体型号留给详情卡显示。顺序有讲究：
     * 直升机最先（否则 B06 会被当成波音）、战斗机在客机之前（F18 不是福克）、
     * 四发在宽体之前（B74/A38 也是宽体）、窄体的 A318/A319 必须写在宽体 A310 之前
     * —— 它们都以 "A31" 开头。
     */
    fun classOf(code: String?): AircraftClass? {
        val c = code?.trim()?.uppercase() ?: return null
        if (c.isEmpty() || c == "00" || c == "----") return null
        return when {
            starts(c, "R22", "R44", "R66", "A139", "A149", "A189", "EC35", "EC45", "AS50", "AS55",
                "AS65", "B06", "B407", "B412", "B429", "H60", "S76", "S92", "MI8", "MI17", "AW139"
            ) -> AircraftClass.HELICOPTER

            // 战斗机：三角翼 + 细长机身，和客机一眼就能分开
            starts(c, "F14", "F15", "F16", "F18", "F22", "F35", "FA18", "SU2", "SU3", "SU35",
                "J10", "J11", "J15", "J16", "J20", "MIG", "EF20", "T38"
            ) -> AircraftClass.FIGHTER

            // C5 / C17 用全等而不是前缀：C172、C56X 是塞斯纳，不是 C-5 / C-17
            c == "C5" || c == "C17" ||
                starts(c, "B74", "A38", "A34", "A124", "A225", "IL76") -> AircraftClass.FOUR_ENGINE

            starts(c, "A318", "A319", "A320", "A321", "A19", "A20", "A21",
                "B73", "B37", "B38", "B39", "B71",
                "MD8", "MD9", "E19", "E29", "CRJ", "RJ", "SU95", "ARJ"
            ) -> AircraftClass.NARROW

            starts(c, "B76", "B77", "B78", "A300", "A310", "A33", "A35", "IL96", "A400") -> AircraftClass.WIDE

            starts(c, "AT4", "AT5", "AT7", "DH8", "DHC", "SF34", "JS41", "MA60", "Y12",
                "L410", "AN24", "AN26", "BE20", "PC12", "C208"
            ) -> AircraftClass.TURBOPROP

            // "C17" 放在这里只吃 C172/C182 这类塞斯纳：C-17 运输机在上面用全等匹配，
            // 不会走到这条分支
            starts(c, "C15", "C17", "C18", "C20", "C21", "P28", "PA", "SR2", "SR22", "DA4",
                "DA62", "M20", "BE", "TBM", "PC24"
            ) -> AircraftClass.LIGHT

            else -> null
        }
    }

    /**
     * 机型家族的中文名。详情卡上比一行英文全称好读，也省得列表被长串撑开。
     * 返回 null 时界面回退到离线库里的英文全称。
     */
    fun familyOf(code: String?): String? {
        val c = code?.trim()?.uppercase() ?: return null
        return when {
            starts(c, "B73", "B37", "B38", "B39") -> "波音 737"
            starts(c, "B74") -> "波音 747"
            starts(c, "B75") -> "波音 757"
            starts(c, "B76") -> "波音 767"
            starts(c, "B77") -> "波音 777"
            starts(c, "B78") -> "波音 787"
            starts(c, "A31", "A32", "A19", "A20", "A21") -> "空客 A320 系列"
            starts(c, "A33") -> "空客 A330"
            starts(c, "A34") -> "空客 A340"
            starts(c, "A35") -> "空客 A350"
            starts(c, "A38") -> "空客 A380"
            starts(c, "A30") -> "空客 A300"
            starts(c, "AT7", "AT4", "AT5") -> "ATR 涡桨"
            starts(c, "DH8", "DHC") -> "冲 8 涡桨"
            starts(c, "CRJ") -> "庞巴迪 CRJ"
            starts(c, "E19", "E29") -> "巴航工业 E 系列"
            starts(c, "MD") -> "麦道 MD"
            starts(c, "IL9", "IL7") -> "伊尔"
            else -> null
        }
    }

    /**
     * 航司一行的显示文案。
     *
     * 三个来源按可靠性排序：报文里的运营人（[Aircraft.airline]）→ 呼号前三位查表 →
     * 都没有就写"—"。中间那档刻意写成"XX 未收录"而不是只显示二字码，
     * 是为了让用户知道"系统认出了这家公司，只是库里没中文名"，而不是以为数据错了。
     *
     * 地图卡片和主界面详情抽屉共用这一个函数，避免两处文案慢慢跑偏。
     */
    fun airlineLabel(aircraft: Aircraft): String =
        aircraft.airline
            ?: airlineCodeOf(aircraft.callsign)?.let { "$it 未收录" }
            ?: "—"

    /**
     * 机型一行的显示文案：ICAO 型号代码 + 家族名（库里有全名时用全名）。
     *
     * ADS-B 报文里没有"机型"字段，这个值完全来自按 ICAO 地址查离线库，
     * 查不到就老实说"库中无此地址"，不猜。
     */
    fun typeLabel(aircraft: Aircraft): String {
        val code = aircraft.typeCode ?: return "库中无此地址"
        val family = familyOf(code)
        return when {
            family != null -> "$code $family"
            !aircraft.typeName.isNullOrBlank() -> "$code ${aircraft.typeName}"
            else -> code
        }
    }
}
