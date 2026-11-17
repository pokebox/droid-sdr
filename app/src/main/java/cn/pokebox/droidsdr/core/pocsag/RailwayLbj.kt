package cn.pokebox.droidsdr.core.pocsag

import java.nio.charset.Charset

/**
 * 列车运行信息（LBJ 类）报文的虚拟演示解析。
 *
 * 本文档、寻呼号、字段布局与测试数据均为虚拟示例（示例频率 98.800 MHz），
 * 仅用于演示 POCSAG 数字与扩展报文的解码链路，不对应任何实际发射台站、线路或标准。
 *
 * | CAP code | 内容 |
 * |---|---|
 * | 1234000 | 列车运行信息：15 个字符 `车次(5) 空格 速度(3) 空格 公里标(5)`，数字右对齐，`-----` 表示未上报 |
 * | 1234008 | 授时同步：5 个字符，首字符为标记，其后 `HHMM` |
 * | 1234002 | 车载扩展报文：类型、机车号、端别、线路名（GB2312）、经纬度 |
 *
 * 虚拟扩展报文的字段布局，共 50 个字符（10 个码字）：
 *
 * ```
 *  0- 3  列车等级：单字节的十六进制 ASCII，如 4B='K'、44='D'、47='G'；2020 表示未标注
 *  4-11  机车：3 位类型号 + 1 位分隔 + 4 位编号（类型号查表得车型）
 * 12-13  端别：30 无端别、31 A 端、32 B 端
 * 14-29  线路名（GB2312，4 个汉字）
 * 30-38  经度 XXX°XX.XXXX′ E
 * 39-46  纬度 XX°XX.XXXX′ N
 * 47-49  固定 000
 * ```
 *
 * 车次（1234000）只包含数字；字母等级在扩展报文中单独表示。
 * 解析前会做格式校验：不符合就把原因写进「状态」，不硬凑字段——BCH 只能纠正
 * 有限位错，一次弱信号很容易得到"长得像报文"的错数据。
 */
data class RailwayInfo(
    /** 报文类型说明，如「列车运行信息」。 */
    val kind: String,
    /** 逐字段的解析结果：(字段名, 值)。 */
    val fields: List<Pair<String, String>>,
    /** 原文（数字寻呼的 BCD 文本）。 */
    val text: String
)

object RailwayLbj {

    const val ADDR_INFO = 1234000
    const val ADDR_SYNC = 1234008
    const val ADDR_EXT = 1234002

    private val UNKNOWN = "未知（未上报）"

    /** 五位车次的虚拟示例编号段。四位车次的类别由扩展报文里的字母决定。 */
    private val TRAIN_CLASS_5: List<Pair<IntRange, String>> = listOf(
        10001..19998 to "技术直达货物列车",
        20001..29998 to "直通货物列车",
        30001..39998 to "区段货物列车",
        40001..44998 to "摘挂列车",
        45001..49998 to "小运转列车",
        50001..50998 to "客车单机",
        51001..51998 to "货车单机",
        52001..52998 to "小运转单机",
        53001..54998 to "补机",
        55001..55300 to "试运转普通客、货列车",
        55301..55500 to "试运转 300km/h 以上动车组",
        55501..55998 to "试运转 250km/h 动车组",
        56001..56998 to "轻油动车、轨道车",
        57001..57998 to "路用列车",
        58101..58998 to "救援列车",
        60001..69998 to "自备车列车",
        70001..70998 to "超限货物列车",
        71001..72998 to "重载货物列车",
        78001..78998 to "保温列车",
        79001..79998 to "点对点快速货物列车",
        80001..81998 to "货运五定班列",
        82001..84998 to "煤炭直达列车",
        85001..85998 to "石油直达列车",
        86001..86998 to "始发直达列车",
        87001..87998 to "空车直达列车",
        88001..88998 to "远程技术直达列车",
        89001..89998 to "计划外按需列车",
        90001..91998 to "军用列车",
        92001..92998 to "伪装军用列车"
    )

    fun isRailway(address: Int): Boolean =
        address == ADDR_INFO || address == ADDR_SYNC || address == ADDR_EXT

    /**
     * @param address 解出来的 CAP code
     * @param hex 载荷的字符值串（每 4 bit 一个字符，已按字符低位先行归一）
     * @param text 已解出的文本（数字寻呼即 BCD 文本）
     */
    fun parse(address: Int, hex: String, text: String = ""): RailwayInfo? {
        return when (address) {
            ADDR_INFO -> parseNotice(hex, text)
            ADDR_SYNC -> parseTime(hex, text)
            ADDR_EXT -> parseExt(hex)
            else -> null
        }
    }

    // ------------------------------------------------------------ 1234000

    private fun parseNotice(hex: String, text: String): RailwayInfo {
        val s = text.ifBlank { numeric(hex) }
        if (s.length < 15) {
            return RailwayInfo(
                kind = "列车运行信息",
                fields = listOf("内容" to s.ifBlank { "—" }, "状态" to "报文不完整"),
                text = s
            )
        }

        val train = s.substring(0, 5)
        val speed = s.substring(6, 9)
        val mileage = s.substring(10, 15)

        val fields = mutableListOf<Pair<String, String>>()
        val trainNo = number(train)
        fields += "车次" to (trainNo ?: UNKNOWN)
        trainNo?.let { category(it) }?.let { fields += "车次类别" to it }
        fields += "速度" to (number(speed)?.let { "$it km/h" } ?: UNKNOWN)
        fields += "公里标" to mileageField(mileage)
        // 第 6、10 个字符必须是分隔空格，否则多半是误码拼出来的"像样"数据
        if (s[5] != ' ' || s[9] != ' ') {
            fields += "状态" to "分段异常，可能误码"
        }
        return RailwayInfo("列车运行信息", fields, s)
    }

    // ------------------------------------------------------------ 1234008

    private fun parseTime(hex: String, text: String): RailwayInfo {
        val s = text.ifBlank { numeric(hex) }
        if (s.length < 5) {
            return RailwayInfo("授时同步", listOf("内容" to s.ifBlank { "—" }, "状态" to "报文不完整"), s)
        }
        val hh = s.substring(1, 3).toIntOrNull()
        val mm = s.substring(3, 5).toIntOrNull()
        val fields = mutableListOf<Pair<String, String>>()
        if (hh != null && mm != null && hh < 24 && mm < 60) {
            fields += "对时" to String.format("%02d:%02d", hh, mm)
        } else {
            fields += "内容" to s
            fields += "状态" to "格式异常，可能误码"
        }
        return RailwayInfo("授时同步", fields, s)
    }

    // ------------------------------------------------------------ 1234002

    private fun parseExt(hex: String): RailwayInfo {
        val fields = mutableListOf<Pair<String, String>>()
        var broken = false

        trainClass(hex)?.let { fields += "列车等级" to it }

        // 机车：8 个字符 = 3 位类型号 + 1 位分隔 + 4 位编号，类型号要查表才知道车型
        val loco = slice(hex, 4, 8)
        if (loco.length == 8) {
            val type = loco.substring(0, 3).toIntOrNull()
            val number = loco.substring(4, 8)
            if (type != null && number.all { it.isDigit() }) {
                val model = LOCO_TYPES[type] ?: "未知($type)"
                fields += "机车" to "$model-$number"
            } else {
                fields += "机车" to loco
                broken = true
            }
        }

        when (slice(hex, 12, 2)) {
            "30" -> fields += "端别" to "无端别"
            "31" -> fields += "端别" to "A 端"
            "32" -> fields += "端别" to "B 端"
        }

        gb2312(slice(hex, 14, 16))?.takeIf { it.isNotBlank() }?.let { fields += "线路" to it }

        degrees(slice(hex, 30, 9), degDigits = 3, "E")?.let { fields += "经度" to it }
        degrees(slice(hex, 39, 8), degDigits = 2, "N")?.let { fields += "纬度" to it }

        if (hex.length < 47) {
            fields += "状态" to "报文不完整"
        } else if (broken) {
            fields += "状态" to "字段异常，可能误码"
        }

        return RailwayInfo("车载扩展报文", fields, "")
    }

    /**
     * 列车等级：两个字节的十六进制 ASCII，空表示这趟车没标字母。
     * 例如 `4B` 是 'K'，`44` 是 'D'，`47` 是 'G'。
     */
    private fun trainClass(hex: String): String? {
        if (hex.length < 4) { return null }
        val chars = StringBuilder(2)
        for (i in 0 until 2) {
            val b = byteAt(hex, 2 * i)
            if (b in 0x20..0x7E) { chars.append(b.toChar()) }
        }
        return chars.toString().trim().ifEmpty { null }
    }

    private fun byteAt(hex: String, at: Int): Int {
        val hi = Character.digit(hex[at], 16)
        val lo = Character.digit(hex[at + 1], 16)
        return (hi shl 4) or lo
    }

    // ------------------------------------------------------------ 工具

    /** 数字字段：全 `-` 是"未上报"，全数字是数值，其余视为异常。 */
    private fun number(field: String): String? {
        val t = field.trim()
        if (t.isEmpty() || t.all { it == '-' }) { return null }
        return if (t.all { it.isDigit() }) t.trimStart('0').ifEmpty { "0" } else null
    }

    /** 公里标按编号格式写成 K123+400，同时给出小数公里值。 */
    private fun mileageField(field: String): String {
        val t = field.trim()
        if (t.isEmpty() || t.all { it == '-' }) { return UNKNOWN }
        val tenths = t.toIntOrNull() ?: return "格式异常"
        return String.format("K%d+%03d (%.1f km)", tenths / 10, (tenths % 10) * 100, tenths / 10.0)
    }

    private fun numeric(hex: String): String =
        hex.map { PocsagDecoder.NUMERIC[Character.digit(it, 16)] }.joinToString("")

    private fun slice(hex: String, start: Int, count: Int): String {
        if (start >= hex.length) { return "" }
        return hex.substring(start, minOf(hex.length, start + count))
    }

    /**
     * 五位车次的虚拟示例类别。四位车次的类别由扩展报文里的字母决定；
     * 五位按内置示例编号段划分，查不到返回 null。
     */
    private fun category(trainNo: String): String? {
        if (trainNo.length != 5) { return null }
        val n = trainNo.toIntOrNull() ?: return null
        return TRAIN_CLASS_5.firstOrNull { n in it.first }?.second
    }

    /** GB2312 线路名：两个字符一个字节，尾部 0x20 / 0x00 去掉。 */
    private fun gb2312(hex2: String): String? {
        if (hex2.length < 4) { return null }
        val bytes = bytes(hex2)
        return try {
            String(bytes, Charset.forName("GB2312")).trim { it == '\u0000' || it.isWhitespace() }
        } catch (_: Throwable) {
            null
        }
    }

    private fun bytes(hex2: String): ByteArray {
        val out = ByteArray(hex2.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(hex2[2 * i], 16)
            val lo = Character.digit(hex2[2 * i + 1], 16)
            out[i] = (((hi shl 4) or lo) and 0xFF).toByte()
        }
        return out
    }

    /**
     * 经纬度：整数度（degDigits 位）+ 两位整分 + 四位小数分。
     * 分超过 60 说明字段错位或误码，直接放弃。
     */
    private fun degrees(field: String, degDigits: Int, hemi: String): String? {
        if (field.length < degDigits + 6) { return null }
        val deg = field.substring(0, degDigits).toIntOrNull() ?: return null
        val minInt = field.substring(degDigits, degDigits + 2).toIntOrNull() ?: return null
        val frac = field.substring(degDigits + 2, degDigits + 6).toIntOrNull() ?: return null
        if (minInt >= 60) { return null }
        // 整分必须补零（03 而不是 3），否则 12°03′ 会显示成 12°3′
        return String.format("%d°%02d.%04d′ %s", deg, minInt, frac, hemi)
    }
}
