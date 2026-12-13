package cn.pokebox.droidsdr.core.web

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Base64

/**
 * WebSocket（RFC 6455）的最小实现。
 *
 * 只做这个场景需要的：文本帧收发、ping/pong、close。**不支持分片**——
 * 浏览器的 `send()` 对几 KB 的 JSON 不会分片；真收到 continuation 帧就直接
 * 丢弃该消息，下一帧照常解析（不值得为它写一个重组缓冲）。
 *
 * 客户端发来的帧一律带掩码，解析时必须解掩码；服务端发出去的一律不掩码。
 */
object WebSocket {

    private const val OP_CONT = 0x0
    private const val OP_TEXT = 0x1
    private const val OP_BINARY = 0x2
    private const val OP_CLOSE = 0x8
    private const val OP_PING = 0x9
    private const val OP_PONG = 0xA

    const val OPCODE_TEXT = OP_TEXT
    const val OPCODE_CLOSE = OP_CLOSE
    const val OPCODE_PING = OP_PING
    const val OPCODE_PONG = OP_PONG

    /** 单帧上限。状态推送一次也就几 KB，超过这个数一定是异常输入。 */
    private const val MAX_PAYLOAD = 1 shl 20

    private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    data class Frame(val opcode: Int, val payload: ByteArray)

    /**
     * 握手应答里的 `Sec-WebSocket-Accept`：
     * base64(sha1(clientKey + GUID))，RFC 6455 §4.2.2 的固定算法。
     */
    fun acceptKey(clientKey: String): String {
        val sha1 = MessageDigest.getInstance("SHA-1")
        val digest = sha1.digest((clientKey.trim() + GUID).toByteArray(Charsets.ISO_8859_1))
        return Base64.getEncoder().encodeToString(digest)
    }

    fun handshakeResponse(clientKey: String): String {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 101 Switching Protocols\r\n")
        sb.append("Upgrade: websocket\r\n")
        sb.append("Connection: Upgrade\r\n")
        sb.append("Sec-WebSocket-Accept: ").append(acceptKey(clientKey)).append("\r\n")
        sb.append("\r\n")
        return sb.toString()
    }

    /** 读一帧。返回 null = 对端正常关闭；抛 EOFException = 连接断了。 */
    fun read(input: InputStream): Frame? {
        val b0 = input.read()
        if (b0 < 0) throw EOFException()
        val b1 = input.read()
        if (b1 < 0) throw EOFException()

        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var len = (b1 and 0x7F).toLong()
        when (len) {
            126L -> len = readN(input, 2).let { ((it[0].toLong() and 0xFF) shl 8) or (it[1].toLong() and 0xFF) }
            127L -> len = readN(input, 8).let { b ->
                var v = 0L
                for (i in 0 until 8) v = (v shl 8) or (b[i].toLong() and 0xFF)
                v
            }
        }
        if (len < 0 || len > MAX_PAYLOAD) throw IllegalStateException("frame too large: $len")

        val mask = if (masked) readN(input, 4) else null
        val payload = readN(input, len.toInt())
        if (mask != null) {
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        }

        // 分片消息不支持：continuation 直接忽略（返回 null 让调用方继续读）
        if (opcode == OP_CONT) return Frame(OP_CONT, ByteArray(0))
        return Frame(opcode, payload)
    }

    fun writeText(out: OutputStream, text: String) = write(out, OP_TEXT, text.toByteArray(Charsets.UTF_8))

    fun writeClose(out: OutputStream) = write(out, OP_CLOSE, ByteArray(0))

    fun writePong(out: OutputStream, payload: ByteArray) = write(out, OP_PONG, payload)

    /** 服务端 → 客户端：不掩码。长度只走 7 位与 16/64 位扩展三种编码。 */
    fun write(out: OutputStream, opcode: Int, payload: ByteArray) {
        val header = ArrayList<Byte>(10)
        header.add((0x80 or opcode).toByte())          // FIN + opcode
        when {
            payload.size < 126 -> header.add(payload.size.toByte())
            payload.size <= 0xFFFF -> {
                header.add(126.toByte())
                header.add(((payload.size shr 8) and 0xFF).toByte())
                header.add((payload.size and 0xFF).toByte())
            }
            else -> {
                header.add(127.toByte())
                for (i in 7 downTo 0) {
                    header.add(((payload.size.toLong() shr (8 * i)) and 0xFF).toByte())
                }
            }
        }
        synchronized(out) {
            out.write(header.toByteArray())
            out.write(payload)
            out.flush()
        }
    }

    /** 编码一帧（供单测与内存缓冲使用）。 */
    fun encode(opcode: Int, payload: ByteArray): ByteArray {
        val bos = java.io.ByteArrayOutputStream()
        write(bos, opcode, payload)
        return bos.toByteArray()
    }

    private fun readN(input: InputStream, n: Int): ByteArray {
        if (n == 0) return ByteArray(0)
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) throw EOFException()
            off += r
        }
        return buf
    }
}
