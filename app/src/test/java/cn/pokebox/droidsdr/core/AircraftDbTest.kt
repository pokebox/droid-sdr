package cn.pokebox.droidsdr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 机型库二进制格式的解析。
 *
 * 格式是手写的（tools/build_aircraft_db.py 生成），解析错了的表现是"所有飞机都是红点"，
 * 很难在真机上看出来，所以这里用合成数据把布局钉死。
 */
class AircraftDbTest {

    /** 按生成脚本的布局拼一份小库：magic + 记录表 + 机型名表。 */
    private fun build(records: List<Pair<Int, Int>>, names: List<Pair<String, String>>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("ACD1".toByteArray())
        out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(records.size).array())
        for ((hex, idx) in records.sortedBy { it.first }) {
            out.write(byteArrayOf(((hex shr 16) and 0xFF).toByte(), ((hex shr 8) and 0xFF).toByte(), (hex and 0xFF).toByte()))
            out.write(ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(idx.toShort()).array())
        }
        out.write(ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(names.size.toShort()).array())
        for ((code, name) in names) {
            val c = code.toByteArray()
            val n = name.toByteArray()
            out.write(byteArrayOf(c.size.toByte(), *c, n.size.toByte(), *n))
        }
        return out.toByteArray()
    }

    @Test
    fun `按 ICAO 地址查到机型与全称`() {
        val db = AircraftDb
        db.parse(
            build(
                records = listOf(0x78000A to 0, 0x780002 to 1, 0x7C1234 to 0),
                names = listOf("B738" to "BOEING 737-800", "A320" to "AIRBUS A-320")
            )
        )
        assertTrue(db.available)

        val a = db.lookup("78000A")!!
        assertEquals("B738", a.code)
        assertEquals("BOEING 737-800", a.name)

        assertEquals("A320", db.lookup("780002")!!.code)
        // 二分查找：首尾与中间都要能命中
        assertEquals("B738", db.lookup("7C1234")!!.code)
    }

    @Test
    fun `库里没有的地址返回 null`() {
        val db = AircraftDb
        db.parse(build(listOf(0x78000A to 0), listOf("B738" to "BOEING 737-800")))
        assertNull(db.lookup("78000B"))
        assertNull(db.lookup("000000"))
        assertNull(db.lookup("78"))          // 长度不对不应崩
    }

    @Test
    fun `magic 不对或数据截断时不崩`() {
        val db = AircraftDb
        db.parse(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10))
        assertFalse(db.available)
        db.parse(byteArrayOf())
        assertFalse(db.available)
        // 记录数声明得比实际数据多：解析应当放弃而不是越界
        val buf = build(listOf(0x78000A to 0), listOf("B738" to "X"))
        db.parse(buf.copyOf(buf.size / 2))
        assertFalse(db.available)
    }
}
