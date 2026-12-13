package cn.pokebox.droidsdr.core.web

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream

class HttpMessageTest {

    @Test
    fun `请求行与查询参数`() {
        val r = HttpMessage.parseRequestLine("GET /api/state?x=1&name=%E4%B8%AD HTTP/1.1")
        assertEquals("GET", r!!.method)
        assertEquals("/api/state", r.path)
        assertEquals("1", r.query["x"])
        assertEquals("中", r.query["name"])
    }

    @Test
    fun `非法请求行返回 null`() {
        assertNull(HttpMessage.parseRequestLine(""))
        assertNull(HttpMessage.parseRequestLine("PATCH /x HTTP/1.1"))
        assertNull(HttpMessage.parseRequestLine("garbage"))
    }

    @Test
    fun `路径归一化 拒绝上跳`() {
        assertEquals("/a/b", HttpMessage.normalizePath("//a//b"))
        assertEquals("/", HttpMessage.normalizePath("/../../etc/passwd"))
        assertEquals("/", HttpMessage.normalizePath("relative"))
    }

    @Test
    fun `头部大小写不敏感`() {
        val h = HttpMessage.parseHeaders(
            listOf("Content-Type: application/json", "SEC-WEBSOCKET-KEY: abc", "content-type: ignored")
        )
        assertEquals("application/json", h["content-type"])
        assertEquals("abc", h["sec-websocket-key"])
    }

    @Test
    fun `MIME 按扩展名`() {
        assertEquals("text/html; charset=utf-8", HttpMessage.mimeOf("/index.html"))
        assertEquals("application/json; charset=utf-8", HttpMessage.mimeOf("/data/aircraft.json"))
        assertEquals("text/javascript; charset=utf-8", HttpMessage.mimeOf("a.js"))
        assertEquals("application/octet-stream", HttpMessage.mimeOf("a.bin"))
    }

    @Test
    fun `没有扩展名按页面处理 避免浏览器下载`() {
        // 浏览器请求的 "/" 没有扩展名，回 octet-stream 会让首页变成下载附件
        assertEquals("text/html; charset=utf-8", HttpMessage.mimeOf("/"))
        assertEquals("text/html; charset=utf-8", HttpMessage.mimeOf(""))
    }

    @Test
    fun `响应头里 Content-Length 与正文一致`() {
        val body = "hello".toByteArray()
        val resp = String(HttpMessage.response(200, "text/plain", body), Charsets.ISO_8859_1)
        assert(resp.startsWith("HTTP/1.1 200 OK\r\n"))
        assert(resp.contains("Content-Length: 5\r\n"))
        assert(resp.endsWith("\r\n\r\nhello"))
    }
}

class WebSocketTest {

    @Test
    fun `握手应答符合 RFC 6455 示例`() {
        // RFC 6455 §1.3 的官方向量
        assertEquals(
            "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=",
            WebSocket.acceptKey("dGhlIHNhbXBsZSBub25jZQ==")
        )
    }

    @Test
    fun `短帧编码 头两个字节`() {
        val frame = WebSocket.encode(WebSocket.OPCODE_TEXT, "hi".toByteArray())
        assertEquals(0x81.toByte(), frame[0])   // FIN + text
        assertEquals(2.toByte(), frame[1])      // 未掩码 + 长度 2
        assertEquals("hi", String(frame.copyOfRange(2, 4)))
    }

    @Test
    fun `中等长度帧用 16 位长度`() {
        val payload = ByteArray(200) { 'a'.code.toByte() }
        val frame = WebSocket.encode(WebSocket.OPCODE_TEXT, payload)
        assertEquals(126.toByte(), frame[1])
        val len = ((frame[2].toInt() and 0xFF) shl 8) or (frame[3].toInt() and 0xFF)
        assertEquals(200, len)
    }

    @Test
    fun `读取带掩码的客户端帧`() {
        val text = "F 145800000".toByteArray()
        val mask = byteArrayOf(0x12, 0x34, 0x56, 0x78)
        val masked = ByteArray(text.size) { i -> (text[i].toInt() xor mask[i % 4].toInt()).toByte() }
        val bytes = byteArrayOf(0x81.toByte(), (0x80 or text.size).toByte()) + mask + masked
        val frame = WebSocket.read(ByteArrayInputStream(bytes))!!
        assertEquals(WebSocket.OPCODE_TEXT, frame.opcode)
        assertArrayEquals(text, frame.payload)
    }

    @Test
    fun `ping 与 close 的 opcode`() {
        val ping = WebSocket.encode(WebSocket.OPCODE_PING, ByteArray(0))
        assertEquals(0x89.toByte(), ping[0])

        val close = WebSocket.encode(WebSocket.OPCODE_CLOSE, ByteArray(0))
        assertEquals(0x88.toByte(), close[0])
    }
}
