package cn.pokebox.droidsdr.core.rig

import cn.pokebox.droidsdr.core.DemodMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * rigctld 命令解析。
 *
 * 这些用例的意义在于把协议细节钉死：Look4Sat 默认模板就是 `F $FREQ`，
 * 一旦解析退化成"只认某一种写法"，联动就会静默失效（客户端不读回包，
 * 出错也没有任何提示）。
 */
class RigCommandTest {

    @Test
    fun `F 与 set_freq 都解析为设频率`() {
        assertEquals(RigCommand.SetFreq(145_800_000L), RigCommand.parse("F 145800000"))
        assertEquals(RigCommand.SetFreq(437_800_000L), RigCommand.parse("\\set_freq 437800000"))
        // 首尾空白与多空格都容忍（终端手工测试常见）
        assertEquals(RigCommand.SetFreq(145_800_000L), RigCommand.parse("  F   145800000  "))
    }

    @Test
    fun `频率允许按 MHz 手写`() {
        assertEquals(RigCommand.SetFreq(145_800_000L), RigCommand.parse("F 145.8"))
        // 纯整数一律按 rigctld 规范当 Hz 解释：1090 就是 1090 Hz，而不是 1090 MHz。
        // 猜"这大概是 MHz"会把一个合法但罕见的值放到错误的频点上。
        assertEquals(RigCommand.SetFreq(1_090L), RigCommand.parse("F 1090"))
    }

    @Test
    fun `非法频率不猜`() {
        assertEquals(RigCommand.Unknown, RigCommand.parse("F"))
        assertEquals(RigCommand.Unknown, RigCommand.parse("F abc"))
        assertEquals(RigCommand.Unknown, RigCommand.parse("F 0"))
        assertEquals(RigCommand.Unknown, RigCommand.parse("F -145800000"))
    }

    @Test
    fun `模式名映射到本应用的解调模式`() {
        assertEquals(DemodMode.USB, RigCommand.modeOf("USB"))
        assertEquals(DemodMode.USB, RigCommand.modeOf("PKTUSB"))
        assertEquals(DemodMode.USB, RigCommand.modeOf("DIGU"))
        assertEquals(DemodMode.LSB, RigCommand.modeOf("LSB"))
        assertEquals(DemodMode.AM, RigCommand.modeOf("AM"))
        // hamlib 的 FM 是窄带，宽带广播是 WFM
        assertEquals(DemodMode.NFM, RigCommand.modeOf("FM"))
        assertEquals(DemodMode.NFM, RigCommand.modeOf("FMN"))
        assertEquals(DemodMode.WFM, RigCommand.modeOf("WFM"))
        assertEquals(DemodMode.CW, RigCommand.modeOf("CW"))
        assertEquals(DemodMode.CW, RigCommand.modeOf("RTTY"))
        assertNull(RigCommand.modeOf("WHAT"))
    }

    @Test
    fun `M 带通带与不带通带`() {
        assertEquals(
            RigCommand.SetMode(DemodMode.USB, 2400),
            RigCommand.parse("M USB 2400")
        )
        // 0 = 用该模式的默认带宽
        assertEquals(
            RigCommand.SetMode(DemodMode.NFM, null),
            RigCommand.parse("M FM 0")
        )
        // CW 的通带在 hamlib 里可能是负数（表示边带方向），宽度取绝对值
        assertEquals(
            RigCommand.SetMode(DemodMode.CW, 500),
            RigCommand.parse("M CW -500")
        )
        assertEquals(RigCommand.Unknown, RigCommand.parse("M NOPE 0"))
    }

    @Test
    fun `读回命令`() {
        assertEquals(RigCommand.GetFreq, RigCommand.parse("f"))
        assertEquals(RigCommand.GetFreq, RigCommand.parse("\\get_freq"))
        assertEquals(RigCommand.GetMode, RigCommand.parse("m"))
        assertEquals(RigCommand.GetMode, RigCommand.parse("\\get_mode"))
    }

    @Test
    fun `发射请求只接受停发`() {
        assertEquals(RigCommand.PttOff, RigCommand.parse("T 0"))
        assertEquals(RigCommand.PttOff, RigCommand.parse("T OFF"))
        assertEquals(RigCommand.PttOn, RigCommand.parse("T 1"))
        assertEquals(RigCommand.PttOn, RigCommand.parse("t 1"))
        assertEquals(RigCommand.PttOn, RigCommand.parse("\\set_ptt 1"))
    }

    @Test
    fun `握手与退出`() {
        assertEquals(RigCommand.DumpState, RigCommand.parse("\\dump_state"))
        assertEquals(RigCommand.ChkVfo, RigCommand.parse("\\chk_vfo"))
        assertEquals(RigCommand.Quit, RigCommand.parse("q"))
        assertEquals(RigCommand.Quit, RigCommand.parse("q!"))
    }

    @Test
    fun `认得出但不做动作的命令不算错误`() {
        assertEquals(RigCommand.NoOp, RigCommand.parse("V VFOA"))
        assertEquals(RigCommand.NoOp, RigCommand.parse("\\set_vfo VFOA"))
        assertEquals(RigCommand.NoOp, RigCommand.parse("\\get_info"))
    }

    @Test
    fun `垃圾输入返回 Unknown`() {
        assertEquals(RigCommand.Unknown, RigCommand.parse(""))
        assertEquals(RigCommand.Unknown, RigCommand.parse("   "))
        assertEquals(RigCommand.Unknown, RigCommand.parse("hello world"))
    }
}
