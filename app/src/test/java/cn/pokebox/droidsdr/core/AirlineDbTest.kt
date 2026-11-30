package cn.pokebox.droidsdr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 离线航司库的解析与查表。
 *
 * 合成数据只能证明"字节格式和读取端自洽"；数据本身来自 ICAO Doc 8585，
 * 由 `AirlineDbAssetTest` 用真实 assets 验。
 */
class AirlineDbTest {

    private fun field(s: String): ByteArray {
        val b = s.toByteArray(Charsets.UTF_8)
        return byteArrayOf(b.size.toByte()) + b
    }

    private fun entry(code: String, name: String, country: String, radio: String): ByteArray =
        field(code) + field(name) + field(country) + field(radio)

    private fun table(vararg rows: ByteArray): ByteArray {
        var body = ByteArray(0)
        for (r in rows) body += r
        val head = "ALD1".toByteArray(Charsets.US_ASCII) +
            byteArrayOf(
                (rows.size and 0xFF).toByte(),
                ((rows.size shr 8) and 0xFF).toByte(), 0, 0
            )
        return head + body
    }

    @Test
    fun `解析后能按三字码查到名称与国家`() {
        AirlineDb.parse(
            table(
                entry("QQA", "Test Air", "China", "TEST AIR"),
                entry("QQB", "Another Air", "Russia", ""),
            )
        )
        assertTrue(AirlineDb.available)
        assertEquals(2, AirlineDb.size)

        val e = AirlineDb.lookup("qqb")
        assertEquals("Another Air", e!!.name)
        assertEquals("Russia", e.country)
        assertEquals("QQB", e.code)
    }

    @Test
    fun `查不到或格式不对的代码返回 null`() {
        AirlineDb.parse(table(entry("QQA", "Test Air", "China", "")))
        assertNull(AirlineDb.lookup("QQZ"))
        assertNull(AirlineDb.lookup("QQ"))
        assertNull(AirlineDb.lookup(null))
    }

    /** magic 不对就整库作废：宁可显示"未收录"，也不要读到半张错表。 */
    @Test
    fun `magic 不对时清空旧数据`() {
        AirlineDb.parse(table(entry("QQA", "Test Air", "China", "")))
        assertTrue(AirlineDb.available)

        val bad = table(entry("QQA", "Test Air", "China", "")).also { it[0] = 'X'.code.toByte() }
        AirlineDb.parse(bad)
        assertFalse(AirlineDb.available)
        assertNull(AirlineDb.lookup("QQA"))
    }

    /**
     * 截断的库（下载中断、打包出错）不能抛异常把 App 带崩：能读出多少算多少，
     * 读不出的条目自然查不到。
     */
    @Test
    fun `截断的库不会抛异常`() {
        val full = table(entry("QQA", "Test Air", "China", ""))
        AirlineDb.parse(full.copyOf(full.size - 5))
        assertNull(AirlineDb.lookup("QQZ"))
    }

    @Test
    fun `国家名翻成中文，没收录的照抄英文`() {
        assertEquals("俄罗斯", AirlineDb.countryLabel("Russia"))
        assertEquals("中国", AirlineDb.countryLabel("China"))
        assertEquals("Atlantis", AirlineDb.countryLabel("Atlantis"))
    }
}
