package cn.pokebox.droidsdr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 用**真实的** assets/airlines.bin 验一遍：数据来自 ICAO Doc 8585 的三字代码表
 * （经 tar1090-db 的 operators.js 转出），这里挑几条众所周知的代码核对，
 * 确保生成脚本产出的字节和 Kotlin 读取端对得上、名称没串行。
 *
 * 文件不存在时（没跑过 tools/build_airline_db.py）整组跳过，不阻塞构建。
 */
class AirlineDbAssetTest {

    private val asset = File("src/main/assets/airlines.bin")

    private fun load() {
        if (!asset.exists()) return
        AirlineDb.parse(asset.readBytes())
    }

    @Test
    fun `真实航司库能查到中外航司与运营人`() {
        if (!asset.exists()) return
        load()
        assertTrue("航司库应有几千条记录", AirlineDb.size > 5000)

        // 中国国际航空 / 南方航空
        assertEquals("Air China", AirlineDb.lookup("CCA")?.name)
        assertEquals("China Southern Airlines", AirlineDb.lookup("CSN")?.name)
        // 俄罗斯的几家：之前全部落到"未收录"，只剩一个圆点
        assertEquals("Aeroflot Russian Airlines", AirlineDb.lookup("AFL")?.name)
        assertEquals("Aircompany North West", AirlineDb.lookup("NWC")?.name)
        // 通用航空：中信海直（CHC99 就是这家的直升机）
        assertEquals("China Ocean Helicopter", AirlineDb.lookup("CHC")?.name)
    }

    @Test
    fun `查到的航司会带上注册国并转成中文`() {
        if (!asset.exists()) return
        load()
        val a = Aircraft(icao = "151F4F", callsign = "NWC9126")
        assertNotNull("NWC9126 应能查到运营商", a.airlineInfo)
        assertEquals("Aircompany North West（俄罗斯）", AircraftTypes.airlineLabel(a))
    }

    /** 没分配的三字码不能硬凑一个名字出来。 */
    @Test
    fun `未分配的三字码查不到`() {
        if (!asset.exists()) return
        load()
        assertNull(AirlineDb.lookup("QQQ"))
        assertEquals("QQQ 未收录", AircraftTypes.airlineLabel(Aircraft(icao = "780001", callsign = "QQQ123")))
    }

    /**
     * 内置中文表里的每个三字码，都必须是 ICAO 真正分配过的。
     *
     * 手工维护这张表会出两类错：代码写错位、或者代码根本不存在（Doc 8585 里没有分配）。
     */
    @Test
    fun `内置中文表的三字码都真实存在`() {
        if (!asset.exists()) return
        load()
        for ((code, a) in AircraftTypes.curated()) {
            assertNotNull("$code（${a.name}）不在 ICAO 三字码表里 —— 代码抄错了", AirlineDb.lookup(code))
        }
    }

    /**
     * 易混代码逐条核对官方英文名。
     *
     * 顺丰是 CSS（CSJ 属美国 Castle Aviation）、国货航是 CAO（CGO 属芝加哥航空）、
     * 重庆是 CQN（昆明是 KNA）。这类错会把外国货机标成国内航司。
     */
    @Test
    fun `易错的中国航司代码与官方名一致`() {
        if (!asset.exists()) return
        load()
        val expect = mapOf(
            "CSS" to "Sf Airlines", "CAO" to "Air China Cargo",
            "CQN" to "Chong", "KNA" to "Kunming",
            "CKK" to "China Cargo", "CYZ" to "China Postal",
            "CSZ" to "Shenzhen", "CHB" to "West Air",
            "CDC" to "Loong", "CBJ" to "Capital", "CUA" to "United",
            "CSH" to "Shanghai", "CHC" to "China Ocean Helicopter",
        )
        for ((code, kw) in expect) {
            val e = AirlineDb.lookup(code)
            assertNotNull("$code 不在三字码表里", e)
            assertTrue(
                "$code 的官方名应是含 \"$kw\" 的那家，实际是 ${e!!.name}",
                e.name.contains(kw, ignoreCase = true)
            )
        }
    }
}
