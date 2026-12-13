package cn.pokebox.droidsdr.core.web

import android.content.Context
import android.util.Log
import cn.pokebox.droidsdr.core.SdrController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.File
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * 局域网网页控制服务。
 *
 * **一个端口同时做三件事**：静态前端、HTTP API（GET 状态 / POST 命令）、
 * WebSocket（实时推送 + 双向命令）。浏览器访问 `http://<手机IP>:8090`
 * 就能拿到内置页面，也可以把 `/ws` 换成自己前端的数据通道。
 *
 * 为什么手写而不是引 Ktor：只要 HTTP/1.1 的十几个字节，加上 RFC 6455 的
 * 一个握手和三种帧；引一个框架要多几 MB 包体和一整套版本约束，不划算。
 * 代价是只支持这套场景需要的东西：无 keep-alive、无 chunked 请求体、无分片消息。
 *
 * 安全边界：这个端口能改频率、能开关录制，**不能发射**（[WebApi] 里明确拒绝）。
 * 服务默认关闭，由用户显式打开，并且只在局域网内可达。
 */
class WebServer(
    private val context: Context,
    private val controller: SdrController,
    private val scope: CoroutineScope,
    /** 每次请求现取：在 App 里改完账号密码立即生效，不用重启服务。 */
    private val auth: () -> Pair<String, String>?,
    /** 自定义前端目录（SAF 树 URI），空串 = 用内置页面。同样现取。 */
    private val uiTree: () -> String = { "" },
) {

    companion object {
        /** 避开 rigctld 的 4532；8090 是常见的"本地控制面板"端口。 */
        const val DEFAULT_PORT = 8090
        private const val TAG = "WebCtl"
        private const val MAX_HEAD = 16 * 1024
        private const val MAX_BODY = 1 * 1024 * 1024
        private const val PUSH_INTERVAL_MS = 200L
        /** 同时最多处理这么多连接，超出的直接关掉，避免被连接洪泛拖死。 */
        private const val MAX_CONNECTIONS = 64
    }

    private val api = WebApi(controller)

    private var server: ServerSocket? = null
    private var acceptJob: Job? = null
    private var pushJob: Job? = null

    /** 只有完成握手的 WebSocket 会话才进这里，推送时遍历它。 */
    private val sessions = ConcurrentHashMap.newKeySet<WsSession>()

    /**
     * 同时处理的连接数。不设上限的话，局域网里一个脚本开几千个连接就能把
     * 协程与内存吃光——服务本身要一直当后台面板用，不能被这样拖垮。
     */
    private val activeConnections = java.util.concurrent.atomic.AtomicInteger()

    @Volatile
    var isRunning: Boolean = false
        private set

    val port: Int get() = server?.localPort ?: DEFAULT_PORT

    fun start(port: Int = DEFAULT_PORT): Result<Int> = runCatching {
        if (isRunning) return Result.success(this.port)
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(port))
        server = ss
        isRunning = true
        acceptJob = scope.launch(Dispatchers.IO) { acceptLoop(ss) }
        pushJob = scope.launch(Dispatchers.IO) { pushLoop() }
        Log.i(TAG, "listening on 0.0.0.0:${ss.localPort}")
        ss.localPort
    }.onFailure {
        Log.w(TAG, "start failed: ${it.message}")
        isRunning = false
        closeQuietly()
    }

    fun stop() {
        isRunning = false
        acceptJob?.cancel()
        pushJob?.cancel()
        acceptJob = null
        pushJob = null
        sessions.forEach { it.close() }
        sessions.clear()
        closeQuietly()
    }

    private fun closeQuietly() {
        runCatching { server?.close() }
        server = null
    }

    // ---------------------------------------------------------------- 接入

    private suspend fun acceptLoop(ss: ServerSocket) {
        while (currentCoroutineContext().isActive && isRunning) {
            val socket = try {
                ss.accept()
            } catch (e: Exception) {
                if (!isRunning) break
                continue
            }
            // WebSocket 是长连接，占满名额后新的连接直接关掉：
            // 让它排队等只会把 accept 循环堵住，连只读请求都进不来。
            if (activeConnections.incrementAndGet() > MAX_CONNECTIONS) {
                activeConnections.decrementAndGet()
                runCatching { socket.close() }
                continue
            }
            scope.launch(Dispatchers.IO) {
                try {
                    serve(socket)
                } finally {
                    activeConnections.decrementAndGet()
                }
            }
        }
    }

    private fun serve(socket: Socket) {
        runCatching {
            socket.use { s ->
                s.tcpNoDelay = true
                // 慢客户端不能把工作线程一起拖住：读超时 15 s 后自己退出
                runCatching { s.soTimeout = 15_000 }
                val input = BufferedInputStream(s.getInputStream())
                val out = s.getOutputStream()

                val head = readHead(input) ?: return@use
                val lines = head.split("\r\n")
                val reqLine = HttpMessage.parseRequestLine(lines.firstOrNull().orEmpty())
                    ?: return@use respond(out, HttpMessage.response(400, "text/plain", "bad request".toByteArray()))
                val headers = HttpMessage.parseHeaders(lines.drop(1).filter { it.isNotEmpty() })

                // 鉴权在分流之前做：静态页、API、WS 一视同仁，
                // 否则未登录也能拿到页面（页面里带着全部命令名）。
                // OPTIONS 除外：跨域预检本身不带凭据，拦掉的话跨域客户端连门都进不来。
                if (reqLine.method != "OPTIONS" && !WebAuth.allows(auth(), headers, reqLine.query)) {
                    val deny = HttpMessage.response(
                        401, "text/plain; charset=utf-8",
                        "需要登录：用户名或密码不对".toByteArray(Charsets.UTF_8),
                        listOf(
                            "WWW-Authenticate" to "Basic realm=\"droidSDR\", charset=\"UTF-8\"",
                            "Access-Control-Allow-Origin" to "*"
                        )
                    )
                    respond(out, deny)
                    return@use
                }

                // 同源校验：浏览器里别的网站可以直连 WS / 发 GET 命令，
                // 不拦的话用户打开一个恶意页面就能遥控这台接收机。
                if (!WebOrigin.allows(headers)) {
                    respond(out, HttpMessage.response(
                        403, "text/plain; charset=utf-8",
                        "跨站请求已拒绝".toByteArray(Charsets.UTF_8),
                        listOf("Connection" to "close")
                    ))
                    return@use
                }

                // WebSocket：握手后这条路就不再是 HTTP
                if (headers["upgrade"]?.equals("websocket", true) == true) {
                    val key = headers["sec-websocket-key"] ?: return@use
                    out.write(WebSocket.handshakeResponse(key).toByteArray(Charsets.ISO_8859_1))
                    out.flush()
                    serveWebSocket(socket, input, out)
                    return@use
                }

                val body = readBody(input, headers)
                handleHttp(reqLine, headers, body, out)
            }
        }.onFailure {
            // 客户端提前关闭是最常见的"异常"，不值得刷日志
            if (it !is EOFException) Log.d(TAG, "session: ${it.message}")
        }
    }

    /** 读到空行为止。返回 null 表示对端直接关了。 */
    private fun readHead(input: BufferedInputStream): String? {
        val buf = StringBuilder()
        var prev3 = -1
        var prev2 = -1
        var prev1 = -1
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.isEmpty()) null else buf.toString()
            buf.append(b.toChar())
            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                // 去掉结尾的空行，交给调用方按行切
                return buf.substring(0, buf.length - 4)
            }
            if (buf.length > MAX_HEAD) return null
            prev3 = prev2
            prev2 = prev1
            prev1 = b
        }
    }

    private fun readBody(input: BufferedInputStream, headers: Map<String, String>): ByteArray {
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        if (len <= 0) return ByteArray(0)
        if (len > MAX_BODY) throw IllegalStateException("body too large")
        val buf = ByteArray(len)
        var off = 0
        while (off < len) {
            val r = input.read(buf, off, len - off)
            if (r < 0) throw EOFException()
            off += r
        }
        return buf
    }

    // ---------------------------------------------------------------- HTTP 路由

    private fun handleHttp(
        req: HttpMessage.RequestLine,
        headers: Map<String, String>,
        body: ByteArray,
        out: OutputStream
    ) {
        val path = req.path
        val headOnly = req.method == "HEAD"

        // 只读接口放开跨域：另一台电脑上的 tar1090 / 自建面板要能取数据。
        // **写接口不放**：给了 `*` 浏览器就会允许跨站 POST，等于把 CSRF 的门拆了。
        val readCors = listOf(
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Allow-Headers" to "Content-Type",
            "Access-Control-Allow-Methods" to "GET, HEAD, OPTIONS"
        )

        when {
            // 预检对写接口不回 CORS 头，浏览器侧会直接判失败，跨域写请求到不了后端
            req.method == "OPTIONS" -> respond(
                out,
                if (path == "/api/cmd") {
                    HttpMessage.response(204, "text/plain", ByteArray(0),
                        listOf("Connection" to "close"))
                } else {
                    HttpMessage.response(204, "text/plain", ByteArray(0), readCors)
                }
            )

            path == "/api/state" -> respond(
                out, HttpMessage.response(200, "application/json; charset=utf-8",
                    api.stateJson().toByteArray(), readCors, headOnly)
            )

            path == "/api/cmd" -> {
                val text = when (req.method) {
                    "POST" -> body.toString(Charsets.UTF_8)
                    // GET 形式给脚本用：curl "…/api/cmd?action=setFreq&hz=145800000"
                    // 一行就能调，不用拼 JSON 和 Content-Type
                    "GET" -> api.commandFromQuery(req.query)
                    else -> {
                        respond(out, HttpMessage.json(405, """{"ok":false,"error":"POST 或 GET"}"""))
                        return
                    }
                }
                respond(out, HttpMessage.response(200, "application/json; charset=utf-8",
                    api.handleCommand(text).toByteArray(), emptyList(), headOnly))
            }

            // dump1090-fa / tar1090 兼容
            path == "/data/aircraft.json" || path == "/aircraft.json" ->
                respond(out, HttpMessage.response(200, "application/json; charset=utf-8",
                    api.aircraftJson().toByteArray(), readCors, headOnly))

            path == "/api/health" ->
                respond(out, HttpMessage.json(200, """{"ok":true}"""))

            req.method == "GET" || req.method == "HEAD" -> {
                val asset = staticFile(path)
                if (asset == null) {
                    respond(out, HttpMessage.response(404, "text/plain; charset=utf-8",
                        "404".toByteArray(), readCors))
                } else {
                    // MIME 必须按**实际文件**判，不能按请求路径：浏览器访问 "/" 时
                    // 路径没有扩展名，按路径算会得到 octet-stream，结果页面被当成
                    // 附件下载而不是渲染。
                    respond(
                        out,
                        HttpMessage.response(200, HttpMessage.mimeOf(asset.name), asset.bytes, readCors, headOnly)
                    )
                }
            }

            else -> respond(out, HttpMessage.json(405, """{"ok":false,"error":"不支持的请求"}"""))
        }
    }

    private class StaticAsset(val bytes: ByteArray, val name: String)

    /**
     * 静态资源：先查用户的 `files/web/`，再查内置 `assets/web/`。
     *
     * 这样"换成自己的前端"只是把 index.html 放进 files/web 就行，
     * 不需要重装 APK；删掉又自动回落到内置页面。
     *
     * 返回实际文件名而不只是字节：调用方要靠它定 MIME（`/` 这条路径本身没有扩展名）。
     */
    private fun staticFile(path: String): StaticAsset? {
        val rel = when (path) {
            "/", "/index.html" -> "index.html"
            else -> path.trimStart('/')
        }
        // 1) 用户选的自定义前端目录：改完刷新页面就生效，不用重装 APK
        userUiFile(rel)?.let { return it }

        // 2) App 私有的 files/web（adb push 的旧路径，保留兼容）
        val user = File(context.filesDir, "web/$rel")
        if (user.isFile && user.canonicalPath.startsWith(context.filesDir.canonicalPath)) {
            val bytes = runCatching { user.readBytes() }.getOrNull()
            if (bytes != null) return StaticAsset(bytes, rel)
        }
        // 3) 内置 assets
        return runCatching {
            context.assets.open("web/$rel").use { StaticAsset(it.readBytes(), rel) }
        }.getOrNull()
    }

    /**
     * 从 SAF 目录里按相对路径取文件。
     *
     * 优先**直接按文档 ID 打开**（`<treeDocId>/<文件名>`）：部分 ROM 的
     * externalstorage provider 对 `queryChildDocuments` 返回 0 行（实测 ColorOS
     * 就是），但按 ID 打开是通的。枚举只作为回退，兼容别家 provider。
     */
    private fun userUiFile(rel: String): StaticAsset? {
        val uriStr = runCatching { uiTree() }.getOrNull().orEmpty()
        if (uriStr.isEmpty()) return null
        val treeUri = runCatching { android.net.Uri.parse(uriStr) }.getOrNull() ?: return null
        val docId = runCatching {
            android.provider.DocumentsContract.getTreeDocumentId(treeUri)
        }.getOrNull()
        if (docId.isNullOrEmpty()) {
            Log.w(TAG, "custom ui: no tree docId in $uriStr")
            return null
        }

        // 1) 按 ID 直接打开
        runCatching {
            val docUri = android.provider.DocumentsContract
                .buildDocumentUriUsingTree(treeUri, "$docId/$rel")
            context.contentResolver.openInputStream(docUri)?.use { StaticAsset(it.readBytes(), rel) }
        }.onFailure { Log.d(TAG, "custom ui: direct open $rel failed: ${it.message}") }
            .getOrNull()?.let { return it }

        // 2) 回退：逐级枚举（provider 支持时）
        val root = runCatching {
            androidx.documentfile.provider.DocumentFile.fromTreeUri(context, treeUri)
        }.getOrNull() ?: return null
        var cur: androidx.documentfile.provider.DocumentFile = root
        for (part in rel.split('/').filter { it.isNotEmpty() }) {
            cur = runCatching { cur.findFile(part) }.getOrNull() ?: run {
                Log.w(TAG, "custom ui: miss '$part' while resolving $rel (dir=${root.name})")
                return null
            }
        }
        if (!cur.isFile) return null
        return runCatching {
            context.contentResolver.openInputStream(cur.uri)?.use { StaticAsset(it.readBytes(), rel) }
        }.onFailure { Log.w(TAG, "custom ui: read $rel failed", it) }.getOrNull()
    }

    private fun respond(out: OutputStream, bytes: ByteArray) {
        runCatching {
            out.write(bytes)
            out.flush()
        }
    }

    // ---------------------------------------------------------------- WebSocket

    private class WsSession(val out: OutputStream) {
        fun send(text: String) = runCatching { WebSocket.writeText(out, text) }
        fun close() = runCatching { WebSocket.writeClose(out) }
    }

    private fun serveWebSocket(socket: Socket, input: BufferedInputStream, out: OutputStream) {
        // HTTP 那条路设了 15 s 读超时防慢客户端；WebSocket 是长连接，
        // 浏览器不发消息时这里会一直阻塞——保留超时的话空闲 15 s 就会断开，
        // 前端表现成"每 15 秒重连一次"。握手成功后必须取消。
        runCatching { socket.soTimeout = 0 }
        val session = WsSession(out)
        sessions += session
        try {
            while (isRunning) {
                val frame = WebSocket.read(input) ?: break
                when (frame.opcode) {
                    WebSocket.OPCODE_TEXT -> {
                        val text = frame.payload.toString(Charsets.UTF_8)
                        session.send(api.handleCommand(text))
                    }
                    WebSocket.OPCODE_PING -> WebSocket.writePong(out, frame.payload)
                    WebSocket.OPCODE_CLOSE -> break
                    else -> Unit // 二进制/分片：这个协议里不需要
                }
            }
        } catch (e: EOFException) {
            // 正常断开
        } finally {
            sessions -= session
            runCatching { socket.close() }
        }
    }

    /** 每 200 ms 把所有 WebSocket 会话推一次状态。 */
    private suspend fun pushLoop() {
        while (currentCoroutineContext().isActive && isRunning) {
            delay(PUSH_INTERVAL_MS)
            if (sessions.isEmpty()) continue
            val json = runCatching { api.stateJson() }.getOrNull() ?: continue
            // 发送失败就关掉：客户端已经走了，留着只会每次推送都抛异常
            sessions.removeAll { s ->
                runCatching { WebSocket.writeText(s.out, json) }.isFailure
            }
        }
    }
}
