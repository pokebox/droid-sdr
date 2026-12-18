package cn.pokebox.droidsdr.core

import cn.pokebox.droidsdr.core.i18n.tr

/**
 * ADS-B 发射机类别（Emitter Category）。
 *
 * 这是**飞机自己广播的**字段，出现在识别报文（TC 1-4）ME 的第 6-8 位。
 * 它不是"最小/最大"档位，而是四组互不相同的类别集：
 *
 * - TC=4 → A 组：按重量分的固定翼，A7 是旋翼机；
 * - TC=3 → B 组：滑翔机、轻于空气、跳伞者、超轻型、无人机、航天器；
 * - TC=2 → C 组：地面车辆与障碍物；
 * - TC=1 → D 组：预留。
 *
 * 编码沿用 dump1090 的写法 `((tc - 1) << 3) | sub`，于是 A7 = 31、B1 = 17、C1 = 9。
 * 用编号而不是字符串做判断，是为了让图标逻辑在报文到达时就能定下来，
 * 与"机型库查没查到"解耦 —— 库里没有这架飞机时，图标仍然是它自己声明的类别。
 */
object EmitterCategory {

    /**
     * @param label 完整中文说明（详情卡"类别"行）
     * @param kind  大类，用于"类型说明"一行
     * @param cls   图标形状；null 表示这个类别没有对应的航空器外形
     */
    class Info(val labelKey: String, val kindKey: String, val cls: AircraftClass?) {
        val label: String get() = tr(labelKey)
        val kind: String get() = tr(kindKey)
    }

    private val TABLE: Map<Int, Info> = mapOf(
        // A 组（TC=4）
        25 to Info("轻型（<7 t）", "固定翼飞机", AircraftClass.LIGHT),
        26 to Info("小型（7–34 t）", "固定翼飞机", AircraftClass.LIGHT),
        27 to Info("大型（34–136 t）", "固定翼飞机", AircraftClass.NARROW),
        28 to Info("高尾流大型（如 B757）", "固定翼飞机", AircraftClass.WIDE),
        29 to Info("重型（>136 t）", "固定翼飞机", AircraftClass.WIDE),
        30 to Info("高性能（>5 g）", "固定翼飞机", AircraftClass.NARROW),
        31 to Info("旋翼机（直升机）", "直升机", AircraftClass.HELICOPTER),

        // B 组（TC=3）
        17 to Info("滑翔机", "滑翔机", AircraftClass.GLIDER),
        18 to Info("轻于空气（飞艇/气球）", "轻于空气飞行器", AircraftClass.BALLOON),
        19 to Info("跳伞者", "跳伞者", null),
        20 to Info("超轻型/滑翔伞", "超轻型飞机", AircraftClass.LIGHT),
        22 to Info("无人机", "无人机", AircraftClass.UAV),
        23 to Info("航天器", "航天器", AircraftClass.UAV),

        // C 组（TC=2）
        9 to Info("地面应急车辆", "地面车辆", AircraftClass.GROUND),
        10 to Info("地面服务车辆", "地面车辆", AircraftClass.GROUND),
        11 to Info("点状障碍物", "障碍物", AircraftClass.GROUND),
        12 to Info("群状障碍物", "障碍物", AircraftClass.GROUND),
        13 to Info("线状障碍物", "障碍物", AircraftClass.GROUND),
    )

    /** 由 TC 与 ME 第 6-8 位组合出类别编号；0 表示"未申报类别"。 */
    fun code(tc: Int, sub: Int): Int = if (sub <= 0) 0 else ((tc - 1) shl 3) or sub

    fun info(code: Int): Info? = TABLE[code]

    fun label(code: Int): String? = TABLE[code]?.label

    fun kind(code: Int): String? = TABLE[code]?.kind

    fun classOf(code: Int): AircraftClass? = TABLE[code]?.cls

    /** "A7" 这样的类别代号，和说明一起显示，便于对照原始报文。 */
    fun codeLabel(code: Int): String? {
        if (code <= 0) return null
        val tc = (code shr 3) + 1
        if (tc !in 1..4) return null
        // TC=4 是 A 组、TC=1 是 D 组，所以字母要倒过来取
        return "${'A' + (4 - tc)}${code and 7}"
    }
}
