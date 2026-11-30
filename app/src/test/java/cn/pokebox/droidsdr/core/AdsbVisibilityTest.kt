package cn.pokebox.droidsdr.core

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 单帧干扰的过滤。
 *
 * 1090 MHz 上偶尔会解出只出现一次的"目标"（位错、CRC 碰撞、伪地址），
 * 共同点是帧数为 1、没有位置也没有呼号。这类数据不该出现在列表和地图上。
 */
class AdsbVisibilityTest {

    @Test
    fun `只收到一帧的目标不上屏`() {
        val one = Aircraft(icao = "AAAAAA", messages = 1)
        val two = Aircraft(icao = "BBBBBB", messages = 2)
        val many = Aircraft(icao = "CCCCCC", messages = 9)

        assertEquals(
            listOf("BBBBBB", "CCCCCC"),
            listOf(one, two, many).visibleTargets().map { it.icao }
        )
    }

    /** 门槛写死成 2：改常量就得同步改这条用例，避免以后被悄悄调松。 */
    @Test
    fun `门槛是两帧`() {
        assertEquals(2, MIN_MESSAGES_TO_SHOW)
        assertEquals(0, listOf(Aircraft(icao = "AAAAAA", messages = 1)).visibleTargets().size)
    }
}
