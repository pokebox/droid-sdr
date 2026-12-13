package cn.pokebox.droidsdr.core.web

import java.security.MessageDigest
import java.util.Base64

/**
 * 网页控制的鉴权。
 *
 * 设计目标是"该严的时候严，自动化时省事"：
 * - 只在用户名和密码都设置时才启用，没设置就是裸奔（局域网调试的常态）；
 * - 浏览器走 HTTP Basic，输入一次之后同源请求（含 WebSocket 握手）都会自动带上；
 * - 脚本走 `X-Api-Key: base64(user:pass)` 或 `?api_key=`，不必每次拼 Basic 头。
 *
 * 三种凭据指向同一份口令，比较用常数时间，避免按字节试探。
 */
object WebAuth {

    /** 空 = 不启用鉴权。 */
    fun enabled(cred: Pair<String, String>?): Boolean =
        cred != null && cred.first.isNotEmpty() && cred.second.isNotEmpty()

    /** 期望的 API Key：`base64(user:pass)`，与 Basic 头里的凭据是同一串。 */
    fun expectedKey(cred: Pair<String, String>): String =
        Base64.getEncoder().encodeToString("${cred.first}:${cred.second}".toByteArray(Charsets.UTF_8))

    /**
     * 校验一次请求。
     *
     * 优先级：Authorization: Basic → X-Api-Key → `api_key` 查询参数。
     * 任何一个对上就放行；都没带就是 401，由调用方回 `WWW-Authenticate` 让浏览器弹框。
     */
    fun allows(
        cred: Pair<String, String>?,
        headers: Map<String, String>,
        query: Map<String, String>
    ): Boolean {
        if (!enabled(cred)) return true
        val expected = expectedKey(cred!!)

        headers["authorization"]?.let { raw ->
            val token = raw.trim().removePrefix("Basic ").removePrefix("basic ").trim()
            if (token.isNotEmpty() && sameSecret(token, expected)) return true
        }
        headers["x-api-key"]?.let { if (sameSecret(it.trim(), expected)) return true }
        query["api_key"]?.let { if (sameSecret(it.trim(), expected)) return true }
        return false
    }

    /**
     * 常数时间比较。
     *
     * 长度不同时补零再整段比，耗时只跟长度有关——否则按字节提前返回会把
     * "前缀对了多少"从响应时间里漏出去。
     */
    fun sameSecret(a: String, b: String): Boolean {
        val x = a.toByteArray(Charsets.UTF_8)
        val y = b.toByteArray(Charsets.UTF_8)
        val n = maxOf(x.size, y.size)
        val same = MessageDigest.isEqual(x.copyOf(n), y.copyOf(n))
        return same && x.size == y.size
    }

    /** 解码 Basic 头里的 `user:pass`，仅供诊断/日志用。 */
    fun decodeBasic(raw: String): Pair<String, String>? = runCatching {
        val b64 = raw.trim().removePrefix("Basic ").removePrefix("basic ").trim()
        val text = String(Base64.getDecoder().decode(b64), Charsets.UTF_8)
        val i = text.indexOf(':')
        if (i < 0) null else text.substring(0, i) to text.substring(i + 1)
    }.getOrNull()
}
