package cn.pokebox.droidsdr.core.cli

import cn.pokebox.droidsdr.core.ConnectionState
import cn.pokebox.droidsdr.core.DemodMode
import cn.pokebox.droidsdr.core.SdrController

/**
 * 命令行命令集。
 *
 * 设计口径：
 * - 输出是**给脚本看的**：状态用 `key=value`，列表用制表符分隔，频率一律 Hz 整数，
 *   不要千分位、不要单位后缀——格式化留给调用方，否则解析就得跟着语言走。
 * - 参数里的频率可以带单位（`104.3M` / `145k`），不带单位时小于 1e6 按 MHz 解释：
 *   这台设备的最低频率是 1 MHz，所以 "145" 只可能是 145 MHz。
 * - 走的是和界面同一套控制器方法，所以"通道被锁"、"ADS-B 模式下不可编辑"、
 *   "发射总开关关闭"这些约束在命令行里一样生效，不存在第二条绕过路径。
 */
object CliCommands {

    const val VERSION = "1"

    fun execute(c: SdrController, line: String): List<String> {
        val parts = line.trim().split(Regex("\\s+"))
        val cmd = parts[0].lowercase()
        val args = parts.drop(1)
        return when (cmd) {
            "help", "?" -> listOf("OK", *HELP)
            "version" -> listOf("OK", "droidSDR cli $VERSION")
            "status" -> status(c)
            "tune" -> tune(c, args)
            "span" -> span(c, args)
            "zoom" -> zoom(c, args)
            "sample" -> sample(c, args)
            "vfo" -> vfo(c, args)
            "group" -> group(c, args)
            "adsb" -> adsb(c, args)
            "pocsag" -> pocsag(c, args)
            "tx" -> tx(c, args)
            else -> listOf("ERR unknown command: $cmd (help 查看命令)")
        }
    }

    // ---------------------------------------------------------------- 查询

    private fun status(c: SdrController): List<String> {
        val st = c.uiState.value
        return listOf(
            "OK",
            "connected=${if (st.connection == ConnectionState.Connected) 1 else 0}",
            "source=${st.source.kind.name}",
            "hwCenterHz=${st.hwCenterHz}",
            "viewCenterHz=${st.view.centerHz}",
            "spanHz=${st.view.spanHz}",
            "sampleRateHz=${st.source.sampleRateHz}",
            "vfos=${st.vfos.size}",
            "selected=${st.selectedVfoId}",
            "adsb=${if (st.adsbMode) 1 else 0}",
            "txEnabled=${if (st.txEnabled) 1 else 0}",
            "groups=${c.channelGroups.value.groups.size}"
        )
    }

    // ---------------------------------------------------------------- 调谐

    private fun tune(c: SdrController, args: List<String>): List<String> {
        val hz = args.firstOrNull()?.let { parseHz(it) }
            ?: return listOf("ERR 用法: tune <频率，如 145.5M / 145500000>")
        val id = c.uiState.value.selectedVfoId
        if (id < 0) return listOf("ERR 没有选中通道")
        // 通道可能处于锁定态（界面里"全部锁定"），命令行要显式解锁，否则改了没反应
        c.selectVfo(id)
        c.setVfoFreq(id, hz)
        val vfo = c.uiState.value.vfos.firstOrNull { it.id == id }
            ?: return listOf("ERR 通道 $id 不存在")
        return listOf("OK", "${vfo.id}\t${vfo.freqHz}\t${vfo.mode.id}")
    }

    private fun span(c: SdrController, args: List<String>): List<String> {
        val hz = args.firstOrNull()?.let { parseHz(it) } ?: return listOf("ERR 用法: span <跨度，如 500k>")
        // 直接设跨度而不是反解滑块档位：滑块是 t² 映射，反解回来会差个几赫兹，
        // 脚本里对不上"我指定了多少"
        c.setViewSpan(hz)
        val v = c.uiState.value.view
        return listOf("OK", "viewCenterHz=${v.centerHz}", "spanHz=${v.spanHz}")
    }

    private fun zoom(c: SdrController, args: List<String>): List<String> {
        val t = args.firstOrNull()?.toFloatOrNull() ?: return listOf("ERR 用法: zoom <0..1>")
        c.setZoomLevel(t)
        val v = c.uiState.value.view
        return listOf("OK", "spanHz=${v.spanHz}")
    }

    private fun sample(c: SdrController, args: List<String>): List<String> {
        val hz = args.firstOrNull()?.toIntOrNull() ?: return listOf("ERR 用法: sample <采样率 Hz，如 2000000>")
        val allowed = c.uiState.value.source.kind.sampleRates
        if (hz !in allowed) return listOf("ERR 该源不支持 $hz，可选: ${allowed.joinToString(",")}")
        c.setSampleRate(hz)
        return listOf("OK", "sampleRateHz=${c.uiState.value.source.sampleRateHz}")
    }

    // ---------------------------------------------------------------- 通道

    private fun vfo(c: SdrController, args: List<String>): List<String> {
        val st = c.uiState.value
        return when (args.firstOrNull()?.lowercase()) {
            "list", null -> listOf(
                "OK",
                *st.vfos.map { v ->
                    "${v.id}\t${v.freqHz}\t${v.mode.id}\t${v.bandwidthHz}\t" +
                        "${if (v.muted) 1 else 0}\t${if (v.id == st.selectedVfoId) 1 else 0}"
                }.toTypedArray()
            )

            "add" -> {
                val hz = args.getOrNull(1)?.let { parseHz(it) }
                c.addVfo()
                val added = c.uiState.value.vfos.lastOrNull { v -> st.vfos.none { it.id == v.id } }
                    ?: return listOf("ERR 新建失败（未连接 / 已达上限 / ADS-B 模式）")
                if (hz != null) c.setVfoFreq(added.id, hz)
                val now = c.uiState.value.vfos.first { it.id == added.id }
                listOf("OK", "${now.id}\t${now.freqHz}\t${now.mode.id}")
            }

            "del", "remove" -> {
                val id = args.getOrNull(1)?.toIntOrNull() ?: return listOf("ERR 用法: vfo del <id>")
                if (st.vfos.none { it.id == id }) return listOf("ERR 通道 $id 不存在")
                c.removeVfo(id)
                listOf("OK")
            }

            "freq" -> {
                val id = args.getOrNull(1)?.toIntOrNull() ?: return listOf("ERR 用法: vfo freq <id> <频率>")
                val hz = args.getOrNull(2)?.let { parseHz(it) } ?: return listOf("ERR 频率无法解析")
                if (st.vfos.none { it.id == id }) return listOf("ERR 通道 $id 不存在")
                c.selectVfo(id)
                c.setVfoFreq(id, hz)
                val v = c.uiState.value.vfos.first { it.id == id }
                listOf("OK", "${v.id}\t${v.freqHz}")
            }

            "mode" -> {
                val id = args.getOrNull(1)?.toIntOrNull() ?: return listOf("ERR 用法: vfo mode <id> <模式>")
                val raw = args.getOrNull(2)?.uppercase() ?: return listOf("ERR 缺少模式")
                val mode = DemodMode.entries.firstOrNull { it.id.uppercase() == raw }
                    ?: return listOf("ERR 未知模式 $raw，可选: ${DemodMode.entries.joinToString(",") { it.id }}")
                if (st.vfos.none { it.id == id }) return listOf("ERR 通道 $id 不存在")
                c.selectVfo(id)
                c.setVfoMode(id, mode)
                listOf("OK", "mode=${mode.id}")
            }

            "mute" -> {
                val id = args.getOrNull(1)?.toIntOrNull() ?: return listOf("ERR 用法: vfo mute <id> <on|off>")
                val on = args.getOrNull(2)?.equals("on", true) ?: return listOf("ERR 缺少 on/off")
                if (st.vfos.none { it.id == id }) return listOf("ERR 通道 $id 不存在")
                c.setVfoMuted(id, on)
                listOf("OK", "muted=${if (on) 1 else 0}")
            }

            else -> listOf("ERR 用法: vfo list|add [频率]|del <id>|freq <id> <频率>|mode <id> <模式>|mute <id> <on|off>")
        }
    }

    // ---------------------------------------------------------------- 分组

    private fun group(c: SdrController, args: List<String>): List<String> {
        val g = c.channelGroups.value
        return when (args.firstOrNull()?.lowercase()) {
            "list", null -> listOf(
                "OK",
                *g.groups.map { grp ->
                    "${grp.id}\t${grp.name}\t${grp.vfos.size}\t" +
                        "${if (grp.id == g.activeId) 1 else 0}\t${grp.viewCenterHz ?: ""}"
                }.toTypedArray()
            )

            "save" -> {
                val name = args.drop(1).joinToString(" ")
                if (name.isBlank()) return listOf("ERR 用法: group save <名字>")
                if (!c.saveChannelGroup(name)) return listOf("ERR 保存失败（没有通道 / 名字为空）")
                listOf("OK")
            }

            "apply" -> {
                val key = args.getOrNull(1) ?: return listOf("ERR 用法: group apply <id|名字>")
                val target = g.groups.firstOrNull { it.id == key }
                    ?: g.groups.firstOrNull { it.name == key }
                    ?: return listOf("ERR 找不到分组 $key")
                val before = c.uiState.value.vfos.map { it.id }.toSet()
                c.applyChannelGroup(target.id)
                val st = c.uiState.value
                if (st.vfos.map { it.id }.toSet() == before && st.vfos.size == before.size) {
                    // 未连接 / ADS-B 模式下 applyChannelGroup 会静默返回
                    return listOf("ERR 应用失败（未连接或处于 ADS-B 模式）")
                }
                listOf("OK", "${target.id}\t${st.vfos.size}\t${st.view.centerHz}\t${st.view.spanHz}")
            }

            else -> listOf("ERR 用法: group list|save <名字>|apply <id|名字>")
        }
    }

    // ---------------------------------------------------------------- 解码

    private fun adsb(c: SdrController, args: List<String>): List<String> {
        val s = c.adsb.state.value
        return when (args.firstOrNull()?.lowercase()) {
            "on" -> {
                c.setAdsbEnabled(true)
                // 用界面状态而不是引擎状态：引擎要等支路跑起来才置位，这里会读到旧值
                listOf("OK", "adsb=${if (c.uiState.value.adsbMode) 1 else 0}")
            }

            "off" -> {
                c.setAdsbEnabled(false)
                listOf("OK", "adsb=${if (c.uiState.value.adsbMode) 1 else 0}")
            }

            "status" -> listOf(
                "OK",
                "enabled=${if (s.enabled) 1 else 0}",
                "aircraft=${s.aircraft.size}",
                "framesPerSec=${s.framesPerSec}"
            )

            "list", null -> {
                val max = args.getOrNull(1)?.toIntOrNull() ?: 200
                // 最近收到的排前面：命令行问"现在天上有什么"，旧目标没有意义
                val rows = s.aircraft.sortedByDescending { it.lastSeenMs }.take(max)
                listOf(
                    "OK",
                    *rows.map { a ->
                        listOf(
                            a.icao,
                            a.callsign ?: "",
                            a.altitudeFt?.toString() ?: "",
                            a.groundSpeedKt?.toString() ?: "",
                            a.lat?.let { "%.5f".format(it) } ?: "",
                            a.lon?.let { "%.5f".format(it) } ?: "",
                            a.lastSeenMs.toString()
                        ).joinToString("\t")
                    }.toTypedArray()
                )
            }

            else -> listOf("ERR 用法: adsb on|off|status|list [条数]")
        }
    }

    private fun pocsag(c: SdrController, args: List<String>): List<String> {
        val s = c.pocsag.state.value
        return when (args.firstOrNull()?.lowercase()) {
            "on" -> {
                val id = c.uiState.value.selectedVfoId
                if (id < 0) return listOf("ERR 没有选中通道")
                c.pocsag.start(id)
                listOf("OK", "running=${if (c.pocsag.state.value.running) 1 else 0}")
            }

            "off" -> {
                c.pocsag.stop()
                listOf("OK", "running=0")
            }

            "clear" -> {
                c.pocsag.clear()
                listOf("OK")
            }

            "status" -> listOf(
                "OK",
                "running=${if (s.running) 1 else 0}",
                "vfoId=${s.vfoId}",
                "count=${s.messages.size}",
                "total=${s.total}",
                "baud=${s.lastBaud}"
            )

            "list", null -> {
                val max = args.getOrNull(1)?.toIntOrNull() ?: 100
                val rows = s.messages.takeLast(max)
                listOf(
                    "OK",
                    *rows.map { m ->
                        listOf(
                            m.timestampMs.toString(),
                            m.address.toString(),
                            m.baud.toString(),
                            if (m.numeric) "num" else "txt",
                            m.text.replace("\t", " ")
                        ).joinToString("\t")
                    }.toTypedArray()
                )
            }

            else -> listOf("ERR 用法: pocsag on|off|status|list [条数]|clear")
        }
    }

    // ---------------------------------------------------------------- 发射

    /**
     * 发射总开关只允许"关"。
     *
     * 打开必须走界面里的安全须知（滑到底、点同意），命令行不给这条捷径——
     * 否则"必须阅读须知"就形同虚设，`adb shell` 一条命令就能把发射打开。
     */
    private fun tx(c: SdrController, args: List<String>): List<String> {
        return when (args.firstOrNull()?.lowercase()) {
            "status" -> listOf("OK", "txEnabled=${if (c.uiState.value.txEnabled) 1 else 0}")
            "off" -> {
                c.setTxEnabled(false)
                listOf("OK", "txEnabled=0")
            }

            "on" -> listOf("ERR 发射总开关只能在应用内开启（菜单 → 发射，需阅读安全须知）")
            else -> listOf("ERR 用法: tx status|off")
        }
    }

    // ---------------------------------------------------------------- 工具

    /**
     * 频率解析：支持 `145500000`、`145.5M`、`145.5MHz`、`145k`。
     *
     * 不带单位时小于 1e6 按 MHz 解释——这台设备最低 1 MHz，
     * 所以 "145" 不可能是一百四十五赫兹。
     */
    fun parseHz(raw: String): Long? {
        val s = raw.trim().uppercase()
        if (s.isEmpty()) return null
        val (numPart, mult) = when {
            s.endsWith("MHZ") -> s.dropLast(3) to 1_000_000.0
            s.endsWith("KHZ") -> s.dropLast(3) to 1_000.0
            s.endsWith("M") -> s.dropLast(1) to 1_000_000.0
            s.endsWith("K") -> s.dropLast(1) to 1_000.0
            s.endsWith("HZ") -> s.dropLast(2) to 1.0
            else -> s to 0.0
        }
        val v = numPart.toDoubleOrNull() ?: return null
        val hz = if (mult > 0.0) v * mult else if (v < 1_000_000.0) v * 1_000_000.0 else v
        return hz.toLong().takeIf { it > 0 }
    }

    private val HELP = arrayOf(
        "status                       连接/频率/跨度/通道数等 key=value",
        "tune <频率>                   移动选中通道（104.3M / 145.500M / 145500000）",
        "span <跨度>                   可视跨度（2M / 500k），按本机采样率夹紧",
        "zoom <0..1>                   直接给缩放档位",
        "sample <hz>                   采样率，须在该源支持的档位内",
        "vfo list                      id freqHz mode bandwidth muted selected",
        "vfo add [频率]                新建通道（可选指定频率）",
        "vfo del <id>                  删除通道",
        "vfo freq <id> <频率>          改某条通道的频率",
        "vfo mode <id> <模式>          NFM/WFM/AM/USB/LSB/CW/RAW…",
        "vfo mute <id> <on|off>        静音开关",
        "group list                    id name vfos active viewCenter",
        "group save <名字>             把当前通道存成分组",
        "group apply <id|名字>         应用分组（连可视范围一起还原）",
        "adsb on|off|status            1090 解调开关与统计",
        "adsb list [条数]              icao callsign altFt gsKt lat lon seenMs",
        "pocsag on|off|status          寻呼解码开关（绑选中通道）",
        "pocsag list [条数]            timeMs address baud num/txt text",
        "pocsag clear                  清空消息列表",
        "tx status|off                 发射总开关（开启只能去应用内确认须知）",
        "quit                          断开"
    )
}
