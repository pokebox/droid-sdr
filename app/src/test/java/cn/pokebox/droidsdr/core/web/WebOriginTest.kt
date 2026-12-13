package cn.pokebox.droidsdr.core.web

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 同源校验。
 *
 * 目标是挡住"浏览器里的其它网站偷偷连本机 8090"，同时不误伤脚本客户端。
 */
class WebOriginTest {

    @Test
    fun `脚本客户端不带 Origin 和 Referer 时放行`() {
        assertTrue(WebOrigin.allows(mapOf("host" to "192.168.1.5:8090")))
    }

    @Test
    fun `同源页面放行`() {
        assertTrue(
            WebOrigin.allows(
                mapOf(
                    "host" to "192.168.1.5:8090",
                    "origin" to "http://192.168.1.5:8090",
                    "referer" to "http://192.168.1.5:8090/"
                )
            )
        )
    }

    @Test
    fun `跨站 Origin 拒绝`() {
        assertFalse(
            WebOrigin.allows(
                mapOf("host" to "192.168.1.5:8090", "origin" to "http://evil.example")
            )
        )
        // 端口不同也算跨站
        assertFalse(
            WebOrigin.allows(
                mapOf("host" to "192.168.1.5:8090", "origin" to "http://192.168.1.5:3000")
            )
        )
    }

    @Test
    fun `沙箱 Origin 与 file 拒绝`() {
        assertFalse(WebOrigin.allows(mapOf("host" to "192.168.1.5:8090", "origin" to "null")))
        assertFalse(WebOrigin.allows(mapOf("host" to "192.168.1.5:8090", "referer" to "file:///x.html")))
    }

    @Test
    fun `跨站 Referer 拒绝`() {
        // <img src="http://ip:8090/api/cmd?..."> 走的就是这条路
        assertFalse(
            WebOrigin.allows(
                mapOf("host" to "192.168.1.5:8090", "referer" to "http://evil.example/page.html")
            )
        )
    }

    @Test
    fun `缺少 Host 一律拒绝`() {
        assertFalse(WebOrigin.allows(emptyMap()))
        assertFalse(WebOrigin.allows(mapOf("origin" to "http://192.168.1.5:8090")))
    }

    @Test
    fun `域名与大小写不影响同源判定`() {
        assertTrue(
            WebOrigin.allows(
                mapOf("host" to "Tablet.Local:8090", "origin" to "http://tablet.local:8090")
            )
        )
    }
}
