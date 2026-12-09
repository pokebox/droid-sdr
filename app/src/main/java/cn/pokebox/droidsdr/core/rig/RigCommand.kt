package cn.pokebox.droidsdr.core.rig

import cn.pokebox.droidsdr.core.DemodMode

/**
 * rigctld 协议的一条命令。
 *
 * 只覆盖**接收侧**：设频率、设模式、读回。发射相关（`T 1`、`S`、PTT 类）解析出来
 * 也一律拒绝——这个端口是给卫星跟踪软件做多普勒补偿的，不该变成第二个发射入口。
 *
 * 解析刻意做成纯函数（不碰 Android、不碰控制器），协议细节可以在单测里逐条钉住。
 */
sealed interface RigCommand {

    /** `F <hz>` / `\set_freq <hz>`：设频率。Look4Sat 每秒发一次，是最热的路径。 */
    data class SetFreq(val hz: Long) : RigCommand

    /** `f` / `\get_freq`：读频率。 */
    data object GetFreq : RigCommand

    /** `M <mode> <passband>`：设模式。passband 为 0 表示用该模式的默认带宽。 */
    data class SetMode(val mode: DemodMode, val passbandHz: Int?) : RigCommand

    /** `m` / `\get_mode`：读模式。 */
    data object GetMode : RigCommand

    /** `T 0` / `\set_ptt 0`：只接受"停发"。 */
    data object PttOff : RigCommand

    /** `T 1` 等：请求发射，无条件拒绝。 */
    data object PttOn : RigCommand

    /** `q` / `q!`：客户端要断开。 */
    data object Quit : RigCommand

    /** `\dump_state`：hamlib 客户端连接后常发的技能查询。 */
    data object DumpState : RigCommand

    /** `\chk_vfo`：握手探测。 */
    data object ChkVfo : RigCommand

    /** 认得出但不需要动作的（VFO 选择、上下变频、split 等）。 */
    data object NoOp : RigCommand

    data object Unknown : RigCommand

    companion object {

        /**
         * 模式名 → 本应用的解调模式。
         *
         * 数据模式和边带模式归一到一起（`PKTUSB`/`DIGU` 都是上边带 USB），
         * 因为解调链本身不区分"这个 USB 是话音还是数据"。
         * `FM` 在 hamlib 里是窄带，宽带广播是 `WFM`，这里照这个约定。
         */
        fun modeOf(name: String): DemodMode? = when (name.uppercase()) {
            "USB", "PKTUSB", "DIGU", "USB-D", "RTTYU" -> DemodMode.USB
            "LSB", "PKTLSB", "DIGL", "LSB-D", "RTTYL" -> DemodMode.LSB
            "AM", "AMN", "PKTAM", "SAM" -> DemodMode.AM
            "FM", "FMN", "PKTFM", "NFM" -> DemodMode.NFM
            "WFM", "FM-W" -> DemodMode.WFM
            "CW", "CWR", "CW-U", "CW-L" -> DemodMode.CW
            "DSB" -> DemodMode.DSB
            "RTTY" -> DemodMode.CW
            else -> null
        }

        /**
         * 频率参数解析。
         *
         * rigctld 规范是 Hz 整数，但手写测试和部分脚本会按 MHz 写（`145.8`）。
         * 带小数点的按 MHz 处理；毫秒级的模糊地带（比如 `1.5e9`）不支持——宁可拒绝，
         * 也不要把 145.8 MHz 当成 145 Hz 落到错误的频点上。
         */
        fun freqOf(text: String): Long? {
            val t = text.trim()
            if (t.isEmpty()) return null
            t.toLongOrNull()?.let { return it.takeIf { v -> v > 0 } }
            val mhz = t.toDoubleOrNull() ?: return null
            if (mhz <= 0.0) return null
            return (mhz * 1_000_000.0).toLong()
        }

        fun parse(raw: String): RigCommand {
            val line = raw.trim()
            if (line.isEmpty()) return Unknown

            // 扩展命令（`\set_freq 145800000`）与经典单字母命令共用同一套解析：
            // 去掉前导反斜杠后，按第一个词分发。
            //
            // **大小写必须保留**：rigctld 里 `F` 是"设频率"、`f` 是"读频率"，
            // `M`/`m`、`T`/`t`、`V`/`v` 同理。统一转小写会把这两类命令混成一条，
            // 表现就是客户端发 F 却没落到频率上。扩展命令自身是全小写，转小写无害。
            val extended = line.startsWith("\\")
            val body = line.trimStart('\\')
            val parts = body.split(WHITESPACE)
            val head = if (extended) parts[0].lowercase() else parts[0]
            val arg1 = parts.getOrNull(1).orEmpty()
            val arg2 = parts.getOrNull(2).orEmpty()

            return when (head) {
                // ---- 频率 ----
                "F", "set_freq" -> freqOf(arg1)?.let { SetFreq(it) } ?: Unknown
                "f", "get_freq" -> GetFreq

                // ---- 模式 ----
                "M", "set_mode" -> {
                    val mode = modeOf(arg1) ?: return Unknown
                    // passband 为 0 或非数字：交给模式默认带宽。
                    // CW 的 passband 可能是负数（表示上/下边带），宽度取绝对值。
                    val pb = arg2.toIntOrNull()?.let { if (it == 0) null else kotlin.math.abs(it) }
                    SetMode(mode, pb)
                }
                "m", "get_mode" -> GetMode

                "q", "q!" -> Quit
                "dump_state" -> DumpState
                "chk_vfo" -> ChkVfo

                // ---- 发射：只允许往安全方向 ----
                "T", "t", "set_ptt" -> {
                    if (arg1.trim() in PTTOFF) PttOff else PttOn
                }

                // ---- VFO 选择、split、上下变频、电平类：认得出，不做动作 ----
                "V", "v", "S", "s", "U", "D", "u", "d", "set_vfo", "get_vfo", "set_split_vfo",
                "get_split_vfo", "set_rit", "get_rit", "set_xit", "get_xit", "L", "l",
                "set_level", "get_level", "set_func", "get_func", "set_parm", "get_parm",
                "set_ant", "get_ant", "set_ts", "get_ts", "set_trn", "get_trn",
                "get_info", "get_powerstat" -> NoOp

                else -> Unknown
            }
        }

        private val PTTOFF = setOf("0", "OFF", "off")
        private val WHITESPACE = Regex("\\s+")
    }
}
