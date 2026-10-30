package cn.pokebox.droidsdr.core

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

/**
 * ADS-B 的数据聚合器：拉报文 → 解析 → 按 ICAO 合并成"飞机"。
 *
 * 为什么不用 Flow 把每条报文推给 UI：1090 MHz 繁忙时每秒几百帧，
 * 一帧一次状态更新会让整个页面重组几百次。这里按 10 Hz 拉、2.5 Hz 发布，
 * UI 看到的是"飞机的当前状态"，而不是报文流水。
 *
 * 生命周期与 [SdrController] 对齐：连接建立后 [start]，断开或退出时 [stop]。
 */
class AdsbEngine {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _state = MutableStateFlow(AdsbState())
    val state: StateFlow<AdsbState> = _state.asStateFlow()

    private val aircraft = HashMap<String, Aircraft>()
    private val cprEven = HashMap<String, CprFrame>()
    private val cprOdd = HashMap<String, CprFrame>()

    /** 接收机自身位置，用于本地 CPR 解码与距离/方位。 */
    @Volatile
    private var receiverLat: Double? = null

    @Volatile
    private var receiverLon: Double? = null

    private var job: Job? = null
    private var totalFrames = 0L
    private var framesThisSecond = 0
    private var lastCandidates = 0L
    private var secondStartMs = 0L

    companion object {
        /** 多久没消息就认为飞机已经离开覆盖范围。dump1090 也用 60 s，界面按 FADE_END_MS 淡出。 */
        private const val EXPIRE_MS = FADE_END_MS

        /** 本地解码的最大可信距离：超过它多半解出了镜像点。 */
        private const val LOCAL_MAX_KM = 500.0

        private const val POLL_MS = 100L

        /**
         * 每条轨迹最多保留的点数。
         *
         * 位置报文约 2.5 s 一次（甚至更快），720 点约覆盖 30 分钟 —— 目标是
         * "一架飞机从进入接收到消失，轨迹是完整的一条"，而不是只留最后 100 秒。
         * 内存代价：720 × 2 double ≈ 11 KB/架，几十架也在百 KB 量级。
         */
        const val TRAIL_MAX = 720

        /** 轨迹抽稀阈值（度）：约 80 m，低于它认为飞机没动。 */
        private const val TRAIL_MIN_DEG = 0.0007
    }

    // ---------------------------------------------------------------- 开关

    fun start() {
        if (job?.isActive == true) return
        if (!SdrNative.available) {
            _state.value = _state.value.copy(
                enabled = false,
                error = "native 库不可用，无法解码"
            )
            return
        }
        val ok = runCatching { SdrNative.adsbStart() }.getOrDefault(false)
        if (!ok) {
            _state.value = _state.value.copy(enabled = false, error = "启动 ADS-B 解调失败")
            return
        }
        _state.value = _state.value.copy(enabled = true, error = null)
        secondStartMs = SystemClock.elapsedRealtime()
        framesThisSecond = 0
        job = scope.launch { pollLoop() }
    }

    fun stop() {
        job?.cancel()
        job = null
        runCatching { SdrNative.adsbStop() }
        _state.value = _state.value.copy(enabled = false)
    }

    /** 退出应用时调用，释放协程。 */
    fun close() {
        stop()
        scope.cancel()
    }

    /** 清空已捕获的飞机（换频段/重新开始时用）。 */
    fun clear() {
        aircraft.clear()
        cprEven.clear()
        cprOdd.clear()
        totalFrames = 0
        framesThisSecond = 0
        lastCandidates = 0
        _state.value = _state.value.copy(aircraft = emptyList(), totalFrames = 0, framesPerSec = 0)
    }

    fun select(icao: String?) {
        _state.value = _state.value.copy(selectedIcao = icao)
    }

    /** 设置接收机位置（有定位权限时由 UI 传入）。 */
    fun setReceiver(lat: Double?, lon: Double?, accuracyM: Float? = null) {
        receiverLat = lat
        receiverLon = lon
        _state.value = _state.value.copy(
            receiverLat = lat,
            receiverLon = lon,
            receiverAccuracyM = accuracyM
        )
    }

    // ---------------------------------------------------------------- 轮询

    private suspend fun pollLoop() {
        var tick = 0
        while (coroutineContext.isActive) {
            val now = SystemClock.elapsedRealtime()

            val batch = runCatching { SdrNative.adsbDrain() }.getOrNull()
            if (!batch.isNullOrEmpty()) {
                ingest(batch, now)
            }

            // 1 秒的帧率窗口
            if (now - secondStartMs >= 1000L) {
                _state.value = _state.value.copy(framesPerSec = framesThisSecond)
                framesThisSecond = 0
                secondStartMs = now
            }

            // 2.5 Hz 刷新飞机列表：状态条上的"最后更新"按秒变化，够用了
            if (tick % 4 == 0) {
                prune(now)
                publish(now)
            }
            // 统计 1 Hz 就够（它是诊断信息，不是动画）
            if (tick % 10 == 0) {
                refreshStats()
            }

            tick++
            delay(POLL_MS)
        }
    }

    private fun ingest(batch: String, nowMs: Long) {
        for (line in batch.lineSequence()) {
            if (line.isEmpty()) continue
            val p1 = line.indexOf(',')
            if (p1 <= 0) continue
            val p2 = line.indexOf(',', p1 + 1)
            if (p2 <= p1) continue

            val hex = line.substring(0, p1)
            val rssi = line.substring(p1 + 1, p2).toFloatOrNull()?.div(10f) ?: -140f
            val corrected = line.substring(p2 + 1).trim() == "1"

            val frame = AdsbDecoder.parseFrame(hex, rssi, corrected) ?: continue
            totalFrames++
            framesThisSecond++
            applyFrame(frame, nowMs)
        }
    }

    private fun applyFrame(frame: AdsbFrame, nowMs: Long) {
        val prev = aircraft[frame.icao]
        var a = prev?.copy(
            messages = prev.messages + 1,
            lastSeenMs = nowMs,
            rssiDb = maxOf(prev.rssiDb, frame.rssiDb)
        ) ?: Aircraft(
            icao = frame.icao,
            messages = 1,
            firstSeenMs = nowMs,
            lastSeenMs = nowMs,
            rssiDb = frame.rssiDb,
            // 机型只在首次出现时查一次：结果由 ICAO 地址决定，之后不会再变；
            // 查不到就一直是 null（界面画红点），不会因为后续报文突然换一个型号
            typeCode = AircraftDb.lookup(frame.icao)?.code,
            typeName = AircraftDb.lookup(frame.icao)?.name
        )

        // 机型库是后台线程解析的：启动后最初几秒进来的目标首次查表会落空。
        // 这里补一次查表，避免它们整个生命周期都停在红点状态。
        if (a.typeCode == null) {
            AircraftDb.lookup(frame.icao)?.let {
                a = a.copy(typeCode = it.code, typeName = it.name)
            }
        }

        val update = AdsbDecoder.decode(frame, nowMs)
        if (update != null) {
            a = merge(a, update, nowMs)
        }
        aircraft[frame.icao] = a
    }

    private fun merge(a: Aircraft, u: AdsbUpdate, nowMs: Long): Aircraft {
        var out = a
        u.callsign?.let { out = out.copy(callsign = it) }
        u.category?.let { out = out.copy(category = it) }
        u.altitudeFt?.let { out = out.copy(altitudeFt = it) }
        u.groundSpeedKt?.let { out = out.copy(groundSpeedKt = it) }
        u.trackDeg?.let { out = out.copy(trackDeg = it) }
        u.verticalRateFpm?.let { out = out.copy(verticalRateFpm = it) }
        u.squawk?.let { out = out.copy(squawk = it) }
        if (u.onGround) out = out.copy(onGround = true)

        val cpr = u.cpr
        if (cpr != null) {
            if (u.onGround) {
                // 地面位置走 90° 网格，**不能**塞进空中的奇偶配对里 ——
                // 混进去会把同一架飞机的纬度算到另一个半球去。
                val rLat = receiverLat
                val rLon = receiverLon
                if (rLat != null && rLon != null) {
                    val p = AdsbDecoder.decodeSurfaceCpr(cpr, rLat, rLon)
                    if (p != null) {
                        out = out.copy(
                            lat = p.lat, lon = p.lon, lastPositionMs = nowMs,
                            trail = appendTrail(out.trail, p)
                        )
                    }
                }
            } else {
                if (cpr.odd) cprOdd[u.icao] = cpr else cprEven[u.icao] = cpr
                val pos = resolvePosition(u.icao, cpr)
                if (pos != null) {
                    out = out.copy(
                        lat = pos.lat, lon = pos.lon, lastPositionMs = nowMs,
                        trail = appendTrail(out.trail, pos)
                    )
                }
            }
        }
        return out
    }

    /**
     * 解位置：有接收机坐标时优先本地解码（单帧即可），否则等奇偶配对做全局解码。
     *
     * 本地解码必须先做合理性检查 —— 没有参考点时它一定会解出某个点，
     * 包括几千公里外的镜像点。超过 [LOCAL_MAX_KM] 就当解失败，退回全局解码。
     */
    private fun resolvePosition(icao: String, cpr: CprFrame): LatLon? {
        val rLat = receiverLat
        val rLon = receiverLon
        if (rLat != null && rLon != null) {
            val p = AdsbDecoder.decodeLocalCpr(cpr, rLat, rLon)
            if (p != null && AdsbDecoder.distanceKm(rLat, rLon, p.lat, p.lon) <= LOCAL_MAX_KM) {
                return p
            }
        }
        val even = cprEven[icao] ?: return null
        val odd = cprOdd[icao] ?: return null
        return AdsbDecoder.decodeGlobalCpr(even, odd, cpr.odd)
    }

    /**
     * 往轨迹里追加一个点。
     *
     * 位移小于 [TRAIL_MIN_DEG]（约 80 m）就不记：同一个位置报文会被反复解出，
     * 每个点都存会让轨迹变成一团毛刺，而且很快把容量占满。
     */
    private fun appendTrail(trail: List<LatLon>, p: LatLon): List<LatLon> {
        val last = trail.lastOrNull()
        if (last != null &&
            kotlin.math.abs(last.lat - p.lat) < TRAIL_MIN_DEG &&
            kotlin.math.abs(last.lon - p.lon) < TRAIL_MIN_DEG
        ) {
            return trail
        }
        val next = trail + p
        return if (next.size > TRAIL_MAX) next.subList(next.size - TRAIL_MAX, next.size) else next
    }

    private fun prune(nowMs: Long) {
        val it = aircraft.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (nowMs - e.value.lastSeenMs > EXPIRE_MS) {
                it.remove()
                cprEven.remove(e.key)
                cprOdd.remove(e.key)
            }
        }
    }

    private fun publish(nowMs: Long) {
        val rLat = receiverLat
        val rLon = receiverLon
        val list = aircraft.values.map { a ->
            if (a.hasPosition && rLat != null && rLon != null) {
                a.copy(
                    distanceKm = AdsbDecoder.distanceKm(rLat, rLon, a.lat!!, a.lon!!),
                    bearingDeg = AdsbDecoder.bearingDeg(rLat, rLon, a.lat, a.lon)
                )
            } else {
                a
            }
        }.sortedWith(
            // 有位置的排前面、按距离由近到远；没位置的按呼号排
            compareByDescending<Aircraft> { it.hasPosition }
                .thenBy { it.distanceKm ?: Double.MAX_VALUE }
                .thenBy { it.title }
        )

        val sel = _state.value.selectedIcao
        _state.value = _state.value.copy(
            aircraft = list,
            totalFrames = totalFrames,
            // 选中的飞机过期后自动取消选择，否则面板会一直空着
            selectedIcao = if (sel != null && list.none { it.icao == sel }) null else sel
        )
    }

    private fun refreshStats() {
        val json = runCatching { SdrNative.adsbStats() }.getOrNull() ?: return
        val stats = parseStats(json) ?: return
        // native 的 candidates 是累计值，这里按 1 秒的差值算速率
        val rate = (stats.candidates - lastCandidates).coerceIn(0L, 100_000L).toInt()
        lastCandidates = stats.candidates
        _state.value = _state.value.copy(stats = stats, candidatesPerSec = rate)
    }

    /**
     * 解析 native 的统计 JSON。
     *
     * 不用 org.json：这几个字段是固定的，手写取值比引入依赖解析快得多，
     * 也不会因为格式细节抛异常。
     */
    private fun parseStats(json: String): AdsbStats? {
        fun long(key: String): Long =
            Regex("\"$key\"\\s*:\\s*(-?\\d+)").find(json)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        fun float(key: String): Float =
            Regex("\"$key\"\\s*:\\s*(-?[\\d.]+)").find(json)?.groupValues?.get(1)?.toFloatOrNull()
                ?: -100f
        if (!json.startsWith("{")) return null
        return AdsbStats(
            candidates = long("candidates"),
            decoded = long("decoded"),
            corrected = long("corrected"),
            badCrc = long("badCrc"),
            noiseDb = float("noiseDb"),
            peakDb = float("peakDb"),
            rateOk = !json.contains("\"rateOk\":false")
        )
    }
}
