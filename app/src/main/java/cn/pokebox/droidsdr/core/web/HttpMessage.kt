package cn.pokebox.droidsdr.core.web

/**
 * 极简 HTTP/1.1 解析。
 *
 * 只覆盖这个服务真正会收到的请求：浏览器 fetch / 页面加载，永远是
 * `METHOD /path?query HTTP/1.1` + 头部 + 可选 `Content-Length` 正文。
 * 不实现 chunked 请求体、不实现 keep-alive 复用、不解析 multipart——
 * 需要它们的场景（大文件上传）不在这个端口上做。
 *
 * 全部是纯函数，解析规则可以直接单测。
 */
object HttpMessage {

    data class RequestLine(val method: String, val path: String, val query: Map<String, String>)

    /**
     * 解析请求行。
     *
     * 路径里的百分号编码只解码查询参数：静态文件名由我们自己的路由表决定，
     * 解码后再拼路径反而会引入 `..%2f` 这类绕行风险。
     */
    fun parseRequestLine(line: String): RequestLine? {
        val parts = line.trim().split(' ')
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        if (method !in setOf("GET", "POST", "HEAD", "OPTIONS")) return null
        val target = parts[1]
        val q = target.indexOf('?')
        val path = if (q >= 0) target.substring(0, q) else target
        val query = if (q >= 0) parseQuery(target.substring(q + 1)) else emptyMap()
        return RequestLine(method, normalizePath(path), query)
    }

    /** 去掉重复斜杠、拒绝 `..`：静态资源只允许落在我们的两个根目录下。 */
    fun normalizePath(path: String): String {
        val cleaned = path.replace(Regex("/{2,}"), "/")
        if (cleaned.isEmpty() || cleaned[0] != '/') return "/"
        if (cleaned.split('/').any { it == ".." }) return "/"
        return cleaned
    }

    fun parseQuery(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val out = HashMap<String, String>()
        for (pair in raw.split('&')) {
            if (pair.isEmpty()) continue
            val i = pair.indexOf('=')
            val k = if (i >= 0) pair.substring(0, i) else pair
            val v = if (i >= 0) pair.substring(i + 1) else ""
            out[decode(k)] = decode(v)
        }
        return out
    }

    /** 头部行 → 小写键的 map。重复键取第一个，对我们用到的几个头足够。 */
    fun parseHeaders(lines: List<String>): Map<String, String> {
        val out = HashMap<String, String>()
        for (line in lines) {
            val i = line.indexOf(':')
            if (i <= 0) continue
            val k = line.substring(0, i).trim().lowercase()
            if (!out.containsKey(k)) out[k] = line.substring(i + 1).trim()
        }
        return out
    }

    /** MIME。只列静态资源会用到的几种，未知一律当二进制。 */
    fun mimeOf(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        // 没有扩展名的路径按页面处理：调用方通常是拿 "/" 或目录路径来问，
        // 回 octet-stream 会让浏览器把首页当附件下载
        "" -> "text/html; charset=utf-8"
        "html", "htm" -> "text/html; charset=utf-8"
        "js", "mjs" -> "text/javascript; charset=utf-8"
        "css" -> "text/css; charset=utf-8"
        "json" -> "application/json; charset=utf-8"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "ico" -> "image/x-icon"
        "txt" -> "text/plain; charset=utf-8"
        else -> "application/octet-stream"
    }

    fun statusText(code: Int): String = when (code) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        413 -> "Payload Too Large"
        500 -> "Internal Server Error"
        else -> "OK"
    }

    fun response(
        code: Int,
        contentType: String,
        body: ByteArray,
        extraHeaders: List<Pair<String, String>> = emptyList(),
        headOnly: Boolean = false
    ): ByteArray {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(statusText(code)).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Content-Length: ").append(body.size).append("\r\n")
        // 这个端口是给本地控制器用的，不需要缓存语义
        sb.append("Cache-Control: no-store\r\n")
        sb.append("Connection: close\r\n")
        for ((k, v) in extraHeaders) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("\r\n")
        val head = sb.toString().toByteArray(Charsets.ISO_8859_1)
        if (headOnly) return head
        return head + body
    }

    fun json(code: Int, text: String): ByteArray =
        response(code, "application/json; charset=utf-8", text.toByteArray(Charsets.UTF_8))

    private fun decode(s: String): String = runCatching {
        java.net.URLDecoder.decode(s, "UTF-8")
    }.getOrDefault(s)
}
