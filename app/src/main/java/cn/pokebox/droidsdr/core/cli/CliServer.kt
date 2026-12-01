package cn.pokebox.droidsdr.core.cli

import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * 本机命令行服务。
 *
 * 只绑定回环地址，不对外开端口：从电脑上用时先 `adb forward tcp:27183 tcp:27183`，
 * 再连 127.0.0.1:27183。这样"谁能连上"完全由 adb 授权决定，不用再做一套鉴权。
 *
 * 协议是行文本：一行一条命令，回来的是
 *
 * ```
 * OK <行数>
 * ...最多 <行数> 行数据...
 * #END
 * ```
 *
 * 失败时是 `ERR <原因>` 加 `#END`。给出确切行数是为了让脚本能只读这么多行，
 * 不必依赖哨兵字符串（POCSAG 文本里出现 `#END` 的概率不为零）。
 */
class CliServer(private val handler: (String) -> List<String>) {

    companion object {
        private const val TAG = "CliServer"

        /** 固定端口：写进文档与 `tools/dsdrctl.py`，改动要一起改。 */
        const val PORT = 27183
    }

    @Volatile
    private var server: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    val running: Boolean get() = server != null

    /** 端口被占等原因起不来时返回 false，不影响应用其余功能。 */
    fun start(port: Int = PORT): Boolean {
        if (running) return true
        return runCatching {
            // 必须绑 loopback：0.0.0.0 会让同一 Wi-Fi 下的任何设备都能控制发射通道
            val ss = ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"))
            server = ss
            acceptThread = Thread({ acceptLoop(ss) }, "cli-accept").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "listening on 127.0.0.1:$port")
            true
        }.getOrElse {
            Log.w(TAG, "start failed: ${it.message}")
            server = null
            false
        }
    }

    fun stop() {
        val ss = server ?: return
        server = null
        runCatching { ss.close() }
        acceptThread = null
        Log.i(TAG, "stopped")
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!ss.isClosed) {
            val client = runCatching { ss.accept() }.getOrNull() ?: break
            Thread({ runCatching { session(client) } }, "cli-session").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun session(client: Socket) {
        client.use { c ->
            c.tcpNoDelay = true
            val reader = BufferedReader(InputStreamReader(c.getInputStream(), Charsets.UTF_8))
            val out = OutputStreamWriter(c.getOutputStream(), Charsets.UTF_8)
            // 连上先打一行招呼：nc 连上去不会看到空白，也顺带证明端口通
            out.write("# droidSDR cli ${CliCommands.VERSION} — 输入 help 查看命令\n")
            out.flush()
            while (true) {
                val line = reader.readLine() ?: break
                val cmd = line.trim()
                if (cmd.isEmpty()) continue
                if (cmd == "quit" || cmd == "exit") break
                val body = runCatching { handler(cmd) }
                    .getOrElse { listOf("ERR ${it.message ?: it.javaClass.simpleName}") }
                val first = body.firstOrNull() ?: "ERR empty"
                if (first.startsWith("ERR")) {
                    out.write("$first\n")
                } else {
                    // 约定：首行是 "OK" 标记，其后才是数据；行数按数据行算
                    val data = if (first == "OK") body.drop(1) else body
                    out.write("OK ${data.size}\n")
                    data.forEach { out.write(it.replace("\n", " ").replace("\r", " ") + "\n") }
                }
                out.write("#END\n")
                out.flush()
            }
        }
    }
}
