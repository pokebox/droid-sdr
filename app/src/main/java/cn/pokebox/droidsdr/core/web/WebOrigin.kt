package cn.pokebox.droidsdr.core.web

import java.net.URI

/**
 * 同源判定，用来挡跨站 WebSocket 劫持与 CSRF。
 *
 * 为什么需要它：浏览器的 WebSocket **不受同源策略约束**，任何网页都能
 * `new WebSocket('ws://192.168.1.x:8090/ws')` 直连过来；`<img src=...>` 也能
 * 触发一个 GET 命令。服务端不自己校验 Origin 的话，用户随便打开一个恶意页面，
 * 局域网里的接收机就可能被调频、开始录制、甚至打开定位跟踪。
 *
 * 规则：
 * - 带 `Origin` 且与 `Host` 不一致 → 拒绝（浏览器跨站请求一定带 Origin）；
 * - 带 `Referer` 且与 `Host` 不一致 → 拒绝（挡住 `<img>` 这类 GET 侧信道）；
 * - 两者都没有 → 放行（curl / python 这类脚本客户端本来就不带，且它们能直连，
 *   伪造头也没有意义）。
 *
 * 用 Host 而不是本机 IP 比较：用户可能通过 `tablet.local`、热点网关地址等
 * 多种写法访问，拿 IP 比对会把正常的同源请求也拒掉。
 */
object WebOrigin {

    fun allows(headers: Map<String, String>): Boolean {
        val host = headers["host"]?.trim()
        // 没有 Host 的 HTTP/1.1 请求本身就不合法
        if (host.isNullOrEmpty()) return false

        headers["origin"]?.let { raw ->
            val origin = raw.trim()
            // 沙箱 iframe / file:// 会发 "null"，等价于跨站
            if (origin == "null") return false
            val authority = authorityOf(origin) ?: return false
            if (!authority.equals(host, ignoreCase = true)) return false
        }

        headers["referer"]?.let { raw ->
            val ref = raw.trim()
            if (ref.isEmpty() || ref == "null") return false
            val authority = authorityOf(ref) ?: return false
            if (!authority.equals(host, ignoreCase = true)) return false
        }

        return true
    }

    /** 取 `scheme://authority/...` 里的 authority（含端口），非 http(s) 一律拒绝。 */
    private fun authorityOf(url: String): String? {
        val u = runCatching { URI(url) }.getOrNull() ?: return null
        val scheme = u.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return null
        return u.authority?.takeIf { it.isNotEmpty() }
    }
}
