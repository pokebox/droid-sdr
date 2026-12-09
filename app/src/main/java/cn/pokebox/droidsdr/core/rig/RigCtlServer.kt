package cn.pokebox.droidsdr.core.rig

import android.util.Log
import cn.pokebox.droidsdr.core.SdrController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * rigctld 兼容的接收控制服务。
 *
 * 存在的理由：Look4Sat 的「Radio → Network」就是按 rigctld 协议往指定 host:port
 * 写命令，默认模板 `F $FREQ`（每秒一次，带多普勒补偿）。它只写不读，所以这里
 * 回不回包都不影响它；回包是为了 `nc` / Gpredict / rigctl 这类会读响应的客户端。
 *
 * 三个刻意的约束：
 * 1. **只绑接收侧**：发射命令一律 `RPRT -1`，这个端口不能变成第二个发射入口；
 * 2. **不写盘**：每秒一次 `F` 若每次都 persist，会把 SharedPreferences 写穿；
 * 3. **监听 0.0.0.0**：同一台手机上 Look4Sat 连 127.0.0.1，也允许另一台设备遥控。
 *    它只能改频率和模式，不涉及发射，风险可控；不想要就关掉开关。
 */
class RigCtlServer(
    private val controller: SdrController,
    private val scope: CoroutineScope,
) {

    companion object {
        /** hamlib rigctld 的默认端口，Look4Sat 的设置里也预填这个。 */
        const val DEFAULT_PORT = 4532
        private const val TAG = "RigCtl"

        /**
         * `\dump_state` 的最小应答。
         *
         * hamlib 的技能表很长，这里只要让客户端知道"有这台设备、能调频率"就够：
         * 第 1 行协议版本、第 2 行 rig model、第 3 行 RX/TX 频率范围对数，
         * 之后是模式表（每一项 `模式 通带`，0 0 作为结束）。
         */
        private const val DUMP_STATE = """0
2
2 2
0 0 30000000 6000000000 0 0 0 0
USB 2800
LSB 2800
AM 10000
NFM 12500
WFM 150000
CW 200
0 0
0 0
0
"""
    }

    private var server: ServerSocket? = null
    private var acceptJob: Job? = null

    @Volatile
    var isRunning: Boolean = false
        private set

    /** 实际监听的端口（启动失败时是期望端口）。 */
    val port: Int get() = server?.localPort ?: DEFAULT_PORT

    fun start(port: Int = DEFAULT_PORT): Result<Int> {
        if (isRunning) return Result.success(this.port)
        return runCatching {
            val ss = ServerSocket()
            ss.reuseAddress = true
            // 不指定地址 = 所有网卡。只监听回环的话，平板跑 SDR、手机跑 Look4Sat
            // 这种用法就连不上了。
            ss.bind(InetSocketAddress(port))
            server = ss
            isRunning = true
            acceptJob = scope.launch(Dispatchers.IO) { acceptLoop(ss) }
            Log.i(TAG, "listening on 0.0.0.0:${ss.localPort}")
            ss.localPort
        }.onFailure {
            Log.w(TAG, "start failed on port $port: ${it.message}")
            isRunning = false
            closeQuietly()
        }
    }

    fun stop() {
        isRunning = false
        acceptJob?.cancel()
        acceptJob = null
        closeQuietly()
    }

    private fun closeQuietly() {
        runCatching { server?.close() }
        server = null
    }

    private suspend fun acceptLoop(ss: ServerSocket) {
        while (currentCoroutineContext().isActive && isRunning) {
            val socket = try {
                ss.accept()
            } catch (e: Exception) {
                // 关闭 ServerSocket 会让 accept 抛异常，那是正常退出路径
                if (!isRunning) break
                Log.w(TAG, "accept failed: ${e.message}")
                continue
            }
            scope.launch(Dispatchers.IO) { serve(socket) }
        }
    }

    private suspend fun serve(socket: Socket) {
        runCatching {
            socket.use {
                // 多普勒补偿是每秒一条的小命令，Nagle 攒包只会让落频晚几十毫秒
                it.tcpNoDelay = true
                val reader = it.getInputStream().bufferedReader()
                val writer = it.getOutputStream().bufferedWriter()
                while (isRunning) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    val cmd = RigCommand.parse(line)
                    execute(cmd)?.let { reply ->
                        writer.write(reply)
                        writer.write("\n")
                        writer.flush()
                    }
                    if (cmd is RigCommand.Quit) break
                }
            }
        }.onFailure { Log.w(TAG, "session ended: ${it.message}") }
    }

    /**
     * 执行一条命令。
     *
     * 全部切到主线程：控制器改的是 Compose 的状态流，native 侧也假定串行下发。
     * 一次命令是微秒级操作，每秒 1 次的多普勒更新切线程的开销可以忽略。
     */
    private suspend fun execute(cmd: RigCommand): String? = withContext(Dispatchers.Main) {
        when (cmd) {
            is RigCommand.SetFreq ->
                if (controller.rigTune(cmd.hz)) "RPRT 0" else "RPRT -1"

            RigCommand.GetFreq ->
                controller.rigFrequency()?.toString() ?: "RPRT -1"

            is RigCommand.SetMode ->
                if (controller.rigSetMode(cmd.mode, cmd.passbandHz)) "RPRT 0" else "RPRT -1"

            RigCommand.GetMode ->
                controller.rigMode()?.let { (mode, bw) -> "${mode.id}\n$bw" } ?: "RPRT -1"

            // 停发永远允许（往安全方向），起发永远拒绝
            RigCommand.PttOff -> "RPRT 0"
            RigCommand.PttOn -> "RPRT -1"

            RigCommand.DumpState -> DUMP_STATE
            RigCommand.ChkVfo -> "CHKVFO 0"
            RigCommand.NoOp -> "RPRT 0"
            RigCommand.Quit -> null
            RigCommand.Unknown -> "RPRT -1"
        }
    }
}
