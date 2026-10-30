package cn.pokebox.droidsdr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/**
 * 用**真实的** assets/aircraft.bin 验一遍查表链路。
 *
 * 合成数据的单测只能证明解析器自洽，证明不了生成脚本产出的字节和 Kotlin 读取端对得上。
 * 这份文件不存在时（比如没跑过 tools/build_aircraft_db.py）整组跳过，不阻塞别人构建。
 */
class AircraftDbAssetTest {

    private val asset = File("src/main/assets/aircraft.bin")

    @Test
    fun `真实机型库能查到中国注册的常见机型`() {
        if (!asset.exists()) return          // 没生成就跳过
        val db = AircraftDb
        db.parse(asset.readBytes())
        assertEquals(true, db.available)

        // 78000A 在库里是 B738（生成时抽查过），这里确认 Kotlin 侧读到同样的值
        val e = db.lookup("78000A")
        assertNotNull("78000A 应该能查到", e)
        assertEquals("B738", e!!.code)

        // 中国段（78xxxx）整体要有大量记录，而不是只命中个别条目
        var hits = 0
        for (i in 0 until 500) {
            val hex = 0x780000 + i * 37
            if (db.lookup("%06X".format(hex)) != null) hits++
        }
        assertEquals("78xxxx 段命中率应大于 30%", true, hits > 150)
    }

    /** 未分配的地址（例如 24475E）必须查不到 —— 界面据此画红点，不能瞎猜一个机型。 */
    @Test
    fun `未分配地址查不到`() {
        if (!asset.exists()) return
        val db = AircraftDb
        db.parse(asset.readBytes())
        assertNull(db.lookup("24475E"))
    }
}
