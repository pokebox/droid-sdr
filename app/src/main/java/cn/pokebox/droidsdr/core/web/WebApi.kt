package cn.pokebox.droidsdr.core.web

import cn.pokebox.droidsdr.core.ConnectionState
import cn.pokebox.droidsdr.core.DemodMode
import cn.pokebox.droidsdr.core.SdrController
import cn.pokebox.droidsdr.core.SourceKind
import cn.pokebox.droidsdr.core.TuningMode
import org.json.JSONArray
import org.json.JSONObject

/**
 * 网页控制面的数据与命令。
 *
 * 与 [WebServer] 分开：这一层只认字符串进、字符串出，不碰 socket，
 * 所以以后想换传输（比如再加个串口通道）不用动协议逻辑。
 *
 * 命令一律**白名单**分发 —— 不反射、不做通用 setter。发射相关（PTT、`startTx`）
 * 刻意不提供：这个端口只能"听"和"看"，不能把服务器变成遥控发射台。
 */
class WebApi(private val controller: SdrController) {

    /** 当前状态快照。字段名稳定，前端与外部脚本都按这套名字取值。 */
    fun stateJson(): String {
        val st = controller.uiState.value
        val root = JSONObject()
        root.put("connection", st.connection.name.lowercase())
        root.put("adsbMode", st.adsbMode)
        root.put("hwCenterHz", st.hwCenterHz)
        root.put("view", JSONObject().apply {
            put("centerHz", st.view.centerHz)
            put("spanHz", st.view.spanHz)
            put("startHz", st.view.startHz)
            put("endHz", st.view.endHz)
        })
        root.put("selectedVfoId", st.selectedVfoId)
        root.put("tuningMode", st.tuningMode.name.lowercase())
        root.put("imperial", st.imperialUnits)
        root.put("autoBandPlan", st.autoBandPlan)
        root.put("trackingMode", st.trackingMode)
        root.put("rigServerOn", st.rigServerOn)
        // 让客户端知道当前是否要凭据：脚本可以先探一次再决定用不用带 -u
        root.put("webAuthOn", controller.webAuthOn())

        // 能力表按"当前要用的设备"算：已连接就是连接的这台；未连接但检测到 USB 设备时
        // 按检测到的型号给，这样网页一打开就能看到正确的采样率档位（HackRF 有 16M/20M，
        // RTL-SDR 没有 4M 以上），而不是先显示一套再在连接后跳变。
        val capsKind = st.devices.firstOrNull { it.key == st.selectedDeviceKey }?.kind
            ?: st.devices.firstOrNull()?.kind
            ?: st.source.kind

        root.put("source", JSONObject().apply {
            put("kind", st.source.kind.name)
            put("sampleRateHz", st.source.sampleRateHz)
            put("decimation", st.source.decimation)
            put("lnaGainDb", st.source.lnaGainDb)
            put("vgaGainDb", st.source.vgaGainDb)
            put("amp", st.source.ampEnabled)
            put("biasTee", st.source.biasTee)
            put("basebandBwHz", st.source.basebandBwHz)
            put("rsp1BasebandGainDb", st.source.rsp1BasebandGainDb)
            put("rsp1LnaReduced", st.source.rsp1LnaReduced)
            put("rsp1MixerReduced", st.source.rsp1MixerReduced)
            put("rtlTunerGainTenthDb", st.source.rtlTunerGainTenthDb)
            put("rtlGainAuto", st.source.rtlGainAuto)
            put("iqCorrection", st.source.iqCorrection)

            // 硬件能力：网页的选项必须来自这里，不能在页面里写死一份
            put("caps", JSONObject().apply {
                put("kind", capsKind.name)
                put("sampleRates", JSONArray(capsKind.sampleRates))
                put("basebandBws", JSONArray(capsKind.basebandBws))
                put("hasBiasTee", capsKind.hasBiasTee)
                put("canTransmit", capsKind.canTransmit)
                put("defaultSampleRate", capsKind.defaultSampleRate)
                // 增益链结构各不相同，用 kind 告诉前端画哪一套控件
                put("gainKind", when (capsKind) {
                    SourceKind.HACKRF -> "hackrf"
                    SourceKind.RSP1 -> "rsp1"
                    else -> "rtl"
                })
            })
        })

        val vfos = JSONArray()
        for (v in st.vfos) {
            vfos.put(JSONObject().apply {
                put("id", v.id)
                put("freqHz", v.freqHz)
                put("mode", v.mode.id)
                put("bandwidthHz", v.bandwidthHz)
                put("volume", v.volume.toDouble())
                put("muted", v.muted)
                put("stepHz", v.stepHz)
                put("levelDb", v.levelDb.toDouble())
                put("rfLevelDb", v.rfLevelDb.toDouble())
                put("outOfBand", v.outOfBand)
                put("recording", st.channelRecordingIds.contains(v.id))
                put("solo", st.soloVfoId == v.id)

                // 通道的高级参数：网页要能像侧栏一样把解调链调完整
                put("squelchDb", v.squelchDb.toDouble())
                put("squelchMode", v.squelchMode)
                put("rfSquelchDb", v.rfSquelchDb.toDouble())
                put("ifNrOn", v.ifNrOn)
                put("ifNrPreset", v.ifNrPreset)
                put("ctcssTone", v.ctcssTone)
                put("deempMode", v.deempMode)
                put("stereo", v.stereo)
                put("lowPass", v.lowPass)
                put("highPass", v.highPass)
                put("nfmLowPass", v.nfmLowPass)
                put("agcAttackMs", v.agcAttackMs.toDouble())
                put("agcDecayMs", v.agcDecayMs.toDouble())
                put("carrierAgc", v.carrierAgc)
                put("cwToneHz", v.cwToneHz)
                put("rds", v.rds)
                put("noiseBlanker", v.noiseBlanker)
                put("noiseBlankerLevel", v.noiseBlankerLevel.toDouble())
                put("amNrLevel", v.amNrLevel.toDouble())
                put("amNrMode", v.amNrMode)
                put("amSync", v.amSync)
                put("colorIndex", v.colorIndex)
                put("delayMs", v.delayMs)
            })
        }
        root.put("vfos", vfos)

        // 设备列表：网页也能选设备、改增益，不必回手机操作
        val devs = JSONArray()
        for (d in st.devices) {
            devs.put(JSONObject().apply {
                put("key", "${d.vendorId}:${d.productId}@${d.deviceName}")
                put("kind", d.kind.name)
                put("vendorId", d.vendorId)
                put("productId", d.productId)
            })
        }
        root.put("devices", devs)
        root.put("selectedDeviceKey", st.selectedDeviceKey ?: JSONObject.NULL)

        root.put("display", JSONObject().apply {
            put("fftSize", st.display.fftSize)
            put("fftRateHz", st.display.fftRateHz)
            put("fftWindow", st.display.fftWindow)
            put("fftHold", st.display.fftHold)
            put("fftHoldSpeed", st.display.fftHoldSpeed)
            put("fftSmoothing", st.display.fftSmoothing)
            put("fftSmoothingSpeed", st.display.fftSmoothingSpeed)
            put("autoRange", st.display.autoRange)
            put("maxDb", st.display.maxDb.toDouble())
            put("minDb", st.display.minDb.toDouble())
            put("freqUnit", st.display.freqUnit)
            put("waterfallTimeAxis", st.display.waterfallTimeAxis)
        })

        // 分组与书签：数量不大，直接内联，网页端不用再发一次请求
        val groups = JSONArray()
        for (g in controller.channelGroups.value.groups) {
            groups.put(JSONObject().apply {
                put("id", g.id)
                put("name", g.name)
                put("count", g.vfos.size)
            })
        }
        root.put("groups", groups)
        root.put("activeGroupId", controller.channelGroups.value.activeId ?: JSONObject.NULL)

        val marks = JSONArray()
        for (b in st.bookmarks) {
            marks.put(JSONObject().apply {
                put("id", b.id)
                put("name", b.name)
                put("freqHz", b.frequencyHz)
                put("mode", b.mode.id)
            })
        }
        root.put("bookmarks", marks)

        val adsb = controller.adsb.state.value
        root.put("adsb", JSONObject().apply {
            put("enabled", adsb.enabled)
            put("count", adsb.aircraft.size)
            put("withPosition", adsb.aircraft.count { it.hasPosition })
            put("framesPerSec", adsb.framesPerSec)
            put("totalFrames", adsb.totalFrames)
            put("receiverLat", adsb.receiverLat ?: JSONObject.NULL)
            put("receiverLon", adsb.receiverLon ?: JSONObject.NULL)
        })

        root.put("scan", JSONObject().apply {
            put("running", st.scan.running)
            put("startHz", st.scanner.startHz)
            put("endHz", st.scanner.endHz)
            put("stepHz", st.scanner.stepHz)
            put("passbandPercent", st.scanner.passbandPercent)
            put("tuningMs", st.scanner.tuningMs)
            put("lingerMs", st.scanner.lingerMs)
            put("levelDb", st.scanner.levelDb.toDouble())
        })

        root.put("record", JSONObject().apply {
            put("iqActive", st.recording.active)
            put("iqElapsedMs", st.recording.elapsedMs)
            put("channelActive", st.channelRec.active)
            put("channelElapsedMs", st.channelRec.elapsedMs)
        })

        root.put("audio", JSONObject().apply {
            put("masterStep", controller.masterVolume.value)
            put("masterMax", controller.masterVolumeMax)
        })
        return root.toString()
    }

    /**
     * dump1090 / tar1090 兼容的飞机列表。
     *
     * 字段按 dump1090-fa 的 `aircraft.json`：`hex`、`flight`、`alt_baro`（英尺）、
     * `gs`（节）、`track`、`lat/lon`、`seen`（秒）、`rssi`（dBFS）、`messages`。
     * 现成的 tar1090 前端可以直接把这个地址当数据源用（CORS 已放开）。
     */
    fun aircraftJson(): String {
        val adsb = controller.adsb.state.value
        val nowMs = System.currentTimeMillis()
        val root = JSONObject()
        // 整数秒：写成 Double 会被序列化成 1.797069153906E9 这种科学计数法，
        // 虽然 JSON 合法，但不少第三方解析器按字符串处理会直接失败
        root.put("now", nowMs / 1000)
        root.put("messages", adsb.totalFrames)
        val list = JSONArray()
        for (a in adsb.aircraft) {
            val o = JSONObject()
            o.put("hex", a.icao.lowercase())
            a.callsign?.let { o.put("flight", it) }
            a.altitudeFt?.let { o.put("alt_baro", it) }
            if (a.onGround) o.put("ground", true)
            a.groundSpeedKt?.let { o.put("gs", it) }
            a.trackDeg?.let { o.put("track", it.toDouble()) }
            a.verticalRateFpm?.let { o.put("baro_rate", it) }
            a.lat?.let { o.put("lat", it) }
            a.lon?.let { o.put("lon", it) }
            a.squawk?.let { o.put("squawk", it) }
            o.put("seen", ((nowMs - a.lastSeenMs).coerceAtLeast(0L) / 1000.0))
            o.put("rssi", a.rssiDb.toDouble())
            o.put("messages", a.messages)
            if (a.emitterCat > 0) o.put("category", EmitterCat.label(a.emitterCat))
            // 航迹不是 dump1090 的字段，但地图要画线：多出来的键标准前端会忽略
            if (a.trail.size > 1) {
                val tr = JSONArray()
                a.trail.takeLast(40).forEach { p -> tr.put(JSONArray().put(p.lat).put(p.lon)) }
                o.put("trail", tr)
            }
            list.put(o)
        }
        root.put("aircraft", list)
        return root.toString()
    }

    /**
     * 把 GET 查询参数拼成命令 JSON。
     *
     * 给脚本用的短路径：`curl "http://ip:8090/api/cmd?action=setFreq&hz=145800000"`。
     * 数字/布尔自动识别，省得调用方把 `hz` 写成字符串再让后端转。
     */
    fun commandFromQuery(query: Map<String, String>): String {
        val o = JSONObject()
        for ((k, v) in query) {
            if (k == "api_key") continue
            when {
                v.equals("true", true) -> o.put(k, true)
                v.equals("false", true) -> o.put(k, false)
                v.toLongOrNull() != null -> o.put(k, v.toLong())
                v.toDoubleOrNull() != null -> o.put(k, v.toDouble())
                else -> o.put(k, v)
            }
        }
        return o.toString()
    }

    /** 执行一条命令。返回 `{"ok":true}` 或 `{"ok":false,"error":"..."}`。 */
    fun handleCommand(body: String): String {
        val req = runCatching { JSONObject(body) }.getOrNull()
            ?: return error("请求不是合法 JSON")
        val action = req.optString("action").trim()
        if (action.isEmpty()) return error("缺少 action")

        return runCatching {
            dispatch(action, req)
            ok()
        }.getOrElse { error(it.message ?: it.javaClass.simpleName) }
    }

    private fun dispatch(action: String, o: JSONObject) {
        when (action) {
            // ---------------- 设备与连接 ----------------
            "connect" -> controller.connect()
            "disconnect" -> controller.disconnect()
            "refreshDevices" -> controller.refreshDevices()
            "selectDevice" -> controller.selectDevice(o.reqString("key"))
            "setSampleRate" -> controller.setSampleRate(o.reqLong("hz").toInt())
            "setDecimation" -> controller.setDecimation(o.reqInt("n"))
            "setLnaGain" -> controller.setLnaGain(o.reqInt("db"))
            "setVgaGain" -> controller.setVgaGain(o.reqInt("db"))
            "setAmp" -> controller.setAmpEnabled(o.reqBool("on"))
            "setBiasTee" -> controller.setBiasTee(o.reqBool("on"))
            "setRsp1Gain" -> controller.setRsp1Gain(
                o.optInt("db", -1),
                if (o.has("lnaReduced")) o.reqBool("lnaReduced") else null,
                if (o.has("mixerReduced")) o.reqBool("mixerReduced") else null
            )
            "setRtlTunerGain" -> controller.setRtlTunerGain(o.reqInt("db"))
            "setRtlGainAuto" -> controller.setRtlGainAuto(o.reqBool("on"))

            // ---------------- 通道 ----------------
            "addVfo" -> controller.addVfo()
            "removeVfo" -> controller.removeVfo(o.vfoId())
            "selectVfo" -> controller.selectVfo(o.vfoId())
            "setFreq" -> controller.setVfoFreq(o.vfoId(), o.reqLong("hz"), snap = false)
            // 卫星联动/脚本调频走"远程"路径：不吸附、不落盘、无视通道锁
            "setFreqRaw" -> controller.tuneVfoRemote(o.vfoId(), o.reqLong("hz"))
            "stepFreq" -> {
                val id = o.vfoId()
                val v = controller.uiState.value.vfos.firstOrNull { it.id == id }
                    ?: throw IllegalStateException("没有该通道")
                controller.stepVfo(id, v.stepHz * o.reqInt("steps"))
            }
            "setMode" -> {
                val mode = DemodMode.entries.firstOrNull { it.id.equals(o.reqString("mode"), true) }
                    ?: throw IllegalArgumentException("未知模式 ${o.reqString("mode")}")
                controller.setVfoMode(o.vfoId(), mode)
            }
            "setBandwidth" -> controller.setVfoBandwidth(o.vfoId(), o.reqInt("hz"))
            "setVolume" -> controller.setVfoVolume(o.vfoId(), o.reqDouble("value").toFloat(), force = true)
            "setMuted" -> controller.setVfoMuted(o.vfoId(), o.reqBool("on"), force = true)
            "toggleSolo" -> controller.toggleSolo(o.vfoId())
            "setStep" -> controller.setVfoStep(o.vfoId(), o.reqLong("hz"))
            "setSquelchMode" -> controller.setVfoSquelchMode(o.vfoId(), o.reqInt("mode"))
            "setRfSquelch" -> controller.setVfoRfSquelch(o.vfoId(), o.reqDouble("db").toFloat())
            "setIfNr" -> controller.setVfoIfNr(o.vfoId(), o.reqBool("on"), o.optInt("preset", 1))
            "setDelay" -> controller.setVfoDelay(o.vfoId(), o.reqInt("ms"))
            "setColor" -> controller.setVfoColor(o.vfoId(), o.reqInt("index"))

            // ---------------- 通道高级参数（解调链） ----------------
            "setDeemp" -> controller.setVfoDeempMode(o.vfoId(), o.reqInt("mode"))
            "setStereo" -> controller.setVfoStereo(o.vfoId(), o.reqBool("on"))
            "setLowPass" -> controller.setVfoLowPass(o.vfoId(), o.reqBool("on"))
            "setHighPass" -> controller.setVfoHighPass(o.vfoId(), o.reqBool("on"))
            "setNfmLowPass" -> controller.setVfoNfmLowPass(o.vfoId(), o.reqBool("on"))
            "setAgcAttack" -> controller.setVfoAgcAttack(o.vfoId(), o.reqDouble("ms").toFloat())
            "setAgcDecay" -> controller.setVfoAgcDecay(o.vfoId(), o.reqDouble("ms").toFloat())
            "setCarrierAgc" -> controller.setVfoCarrierAgc(o.vfoId(), o.reqBool("on"))
            "setCwTone" -> controller.setVfoCwTone(o.vfoId(), o.reqInt("hz"))
            "setRds" -> controller.setVfoRds(o.vfoId(), o.reqBool("on"))
            "setNoiseBlanker" -> controller.setVfoNoiseBlanker(o.vfoId(), o.reqBool("on"))
            "debugDump" -> {
                if (o.reqBool("on")) {
                    if (!controller.startDebugDump()) throw IllegalStateException("无法开始导出")
                } else {
                    controller.stopDebugDump()
                }
            }
            "setAmSync" -> controller.setVfoAmSync(o.vfoId(), o.reqBool("on"))
            "setAmNr" -> controller.setVfoAmNr(
                o.vfoId(), o.reqDouble("level").toFloat(),
                if (o.has("mode")) o.reqInt("mode") else null
            )
            "setNoiseBlankerLevel" ->
                controller.setVfoNoiseBlankerLevel(o.vfoId(), o.reqDouble("level").toFloat())
            "setCtcss" -> controller.setVfoCtcssTone(o.vfoId(), o.reqInt("tone"))

            // ---------------- 显示 ----------------
            "setZoom" -> controller.setZoomLevel(o.reqDouble("level").toFloat())
            "zoomBy" -> controller.zoomBy(
                o.reqDouble("factor").toFloat(),
                controller.uiState.value.view.centerHz
            )
            "resetZoom" -> controller.resetZoom()
            "pan" -> controller.panByFraction(o.reqDouble("dx").toFloat())
            "setTuningMode" -> {
                val t = TuningMode.entries.firstOrNull { it.name.equals(o.reqString("mode"), true) }
                    ?: throw IllegalArgumentException("未知调谐模式")
                controller.setTuningMode(t)
            }
            "setFftSize" -> controller.setFftSize(o.reqInt("n"))
            "setFftRate" -> controller.setFftRate(o.reqInt("hz"))
            "setFftWindow" -> controller.setFftWindow(o.reqInt("index"))
            "setFftHold" -> controller.setFftHold(o.reqBool("on"))
            "setFftHoldSpeed" -> controller.setFftHoldSpeed(o.reqInt("value"))
            "setFftSmoothing" -> controller.setFftSmoothing(o.reqBool("on"))
            "setFftSmoothingSpeed" -> controller.setFftSmoothingSpeed(o.reqInt("value"))
            "setWaterfallTimeAxis" -> controller.setWaterfallTimeAxis(o.reqBool("on"))
            "setFreqUnit" -> controller.setFreqUnit(o.reqInt("unit"))
            "setTuningOffset" -> controller.setTuningOffset(o.reqLong("hz"))
            "setAutoRange" -> controller.setAutoRange(o.reqBool("on"))
            "setDisplayMax" -> controller.setDisplayMax(o.reqDouble("db").toFloat())
            "setDisplayMin" -> controller.setDisplayMin(o.reqDouble("db").toFloat())
            "setImperial" -> controller.setImperialUnits(o.reqBool("on"))
            "setAutoBandPlan" -> controller.setAutoBandPlan(o.reqBool("on"))

            // ---------------- 射频前级 ----------------
            "setBasebandBw" -> controller.setBasebandBw(o.reqInt("hz"))
            "setIqCorrection" -> controller.setIqCorrection(o.reqBool("on"))

            // ---------------- ADS-B / POCSAG ----------------
            "setAdsb" -> controller.setAdsbEnabled(o.reqBool("on"))
            "togglePocsag" -> controller.togglePocsag()

            // ---------------- 录制 ----------------
            "toggleIqRecord" -> controller.toggleRecording()
            "toggleChannelRecord" -> controller.toggleChannelRecording(o.vfoId())
            "setMasterVolumePct" -> {
                val pct = o.reqDouble("pct").coerceIn(0.0, 100.0)
                controller.setMasterVolume((controller.masterVolumeMax * pct / 100.0).toInt())
            }
            "toggleMasterMute" -> controller.toggleMasterMute()
            "toggleMasterRecord" -> controller.toggleMasterRecording()

            // ---------------- 扫描 ----------------
            "startScan" -> controller.startScan()
            "stopScan" -> controller.stopScan()
            "setScanRange" -> {
                controller.setScanStart(o.reqLong("startHz"))
                controller.setScanEnd(o.reqLong("endHz"))
                if (o.has("stepHz")) controller.setScanStep(o.reqLong("stepHz"))
            }
            "setScanPassband" -> controller.setScanPassband(o.reqInt("percent"))
            "setScanTuning" -> controller.setScanTuning(o.reqInt("ms"))
            "setScanLinger" -> controller.setScanLinger(o.reqInt("ms"))
            "setScanLevel" -> controller.setScanLevel(o.reqDouble("db").toFloat())

            // ---------------- 书签 / 定位 ----------------
            "addBookmark" -> {
                val bm = controller.addBookmark(o.optString("folderId").ifEmpty { null })
                val name = o.optString("name").trim()
                // addBookmark 只按当前选中通道建条目，名称要再补一次
                if (bm != null && name.isNotEmpty()) {
                    controller.updateBookmark(bm.id, name, bm.note, bm.folderId)
                }
            }
            "removeBookmark" -> controller.removeBookmark(o.reqLong("id"))
            "setTracking" -> controller.setTrackingMode(o.reqBool("on"))

            // ---------------- 分组 ----------------
            "saveGroup" -> {
                val name = o.reqString("name").ifBlank { "网页保存" }
                controller.saveChannelGroup(name)
            }
            "applyGroup" -> controller.applyChannelGroup(o.reqString("id"))
            "deleteGroup" -> controller.deleteChannelGroup(o.reqString("id"))

            // ---------------- 明确拒绝 ----------------
            "pttStart", "startTx", "txOn" ->
                throw SecurityException("网页控制不允许发射")

            else -> throw IllegalArgumentException("未知命令 $action")
        }
    }

    private fun ok() = """{"ok":true}"""
    private fun error(msg: String) = JSONObject().put("ok", false).put("error", msg).toString()

    /** 未指定 id 时落到当前选中通道；再没有就报错，避免静默改错通道。 */
    private fun JSONObject.vfoId(): Int {
        if (has("id")) return reqInt("id")
        val sel = controller.uiState.value.selectedVfoId
        if (sel < 0) throw IllegalStateException("没有选中通道")
        return sel
    }

    private fun JSONObject.reqString(k: String): String =
        optString(k).ifEmpty { throw IllegalArgumentException("缺少参数 $k") }

    private fun JSONObject.reqInt(k: String): Int =
        if (has(k)) optInt(k) else throw IllegalArgumentException("缺少参数 $k")

    private fun JSONObject.reqLong(k: String): Long =
        if (has(k)) optLong(k) else throw IllegalArgumentException("缺少参数 $k")

    private fun JSONObject.reqDouble(k: String): Double =
        if (has(k)) optDouble(k) else throw IllegalArgumentException("缺少参数 $k")

    private fun JSONObject.reqBool(k: String): Boolean =
        if (has(k)) optBoolean(k) else throw IllegalArgumentException("缺少参数 $k")

    /** dump1090 的 category 字段是 "A5" 这种两字符码。 */
    private object EmitterCat {
        fun label(code: Int): String {
            val set = (code shr 3) + 1
            if (set !in 1..4) return ""
            return "${'A' + (set - 1)}${code and 7}"
        }
    }
}
