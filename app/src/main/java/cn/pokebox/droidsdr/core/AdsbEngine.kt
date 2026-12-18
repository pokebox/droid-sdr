package cn.pokebox.droidsdr.core

import cn.pokebox.droidsdr.core.i18n.tr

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

    /** 参考点的时间戳（单调时钟）。没有它会犯"把一小时前的位置当成现在的"这种错。 */
    @Volatile
    private var receiverAtMs: Long = 0L

    private var job: Job? = null
    private var totalFrames = 0L
    private var framesThisSecond = 0
    private var lastCandidates = 0L
    private var secondStartMs = 0L

    companion object {
        /** 多久没消息就认为飞机已经离开覆盖范围。dump1090 也用 60 s，界面按 FADE_END_MS 淡出。 */
        private const val EXPIRE_MS = FADE_END_MS

        /**
         * 参考点的有效期。超过它就不再用于本地解码。
         *
         * 取值要盖住"被动刷新"的间隔（见 SdrController 的 30 s 缓存刷新）：静置的使用者
         * 不打开跟踪模式时，参考点最多也就 30 s 旧；一旦设备在移动而刷新停了，
         * 45 s 后本地解码自动退出，改走不需要参考点的全局解码。
         */
        internal const val RECEIVER_TTL_MS = 45_000L

        /**
         * 局部解与"这条航迹上一位置"的允许偏差。
         *
         * 飞机在 0.5 s 内最多移动几百米，超过几公里就说明这帧解到了别的分区——
         * 这比"按参考点算距离"可靠得多：参考点本身错了的时候，按它算距离永远是对的。
         */
        internal const val LOCAL_GATE_KM = 8.0

        /**
         * 局部解能不能采纳：参考点要新鲜，解出来的点还要接得上已有航迹。
         *
         * 抽成纯函数是为了能单测——这条规则决定了"设备在移动时会不会把飞机画到
         * 几百公里外"，不该只靠肉眼在真机上验。
         */
        fun localFixAcceptable(prev: LatLon?, p: LatLon, refAgeMs: Long): Boolean {
            // 没有上一位置就等于没有航迹可续：首次定位一律等全局解，别拿可能过期的参考去赌分区
            if (prev == null) return false
            if (refAgeMs > RECEIVER_TTL_MS) return false
            return AdsbDecoder.distanceKm(prev.lat, prev.lon, p.lat, p.lon) <= LOCAL_GATE_KM
        }

        private const val POLL_MS = 100L

        /**
         * 信号强度的平滑系数：新帧只占 20%。
         *
         * 位置帧每秒 2 帧左右，这个系数对应的时间常数约 5 帧（2–3 秒），
         * 既跟得上飞机掠过的变化，也不会让逐帧峰值抖动直接跳到界面上。
         */
        private const val RSSI_SMOOTH_KEEP = 0.8f

        /**
         * 信号强度的逐帧平滑：新样本占 20%。
         *
         * 抽成纯函数是为了让"当前值取平均、峰值才取最大"这条规则能被单测钉住——
         * 之前两处都用 `maxOf`，结果就是列表里的信号强度从头到尾一个数。
         */
        internal fun smoothRssi(prevDb: Float, sampleDb: Float): Float =
            prevDb * RSSI_SMOOTH_KEEP + sampleDb * (1f - RSSI_SMOOTH_KEEP)

        /**
         * 每条轨迹最多保留的点数。规则与实现都在 [TrailBuilder]，这里只是
         * 给界面/模型引用一个稳定名字。
         */
        const val TRAIL_MAX = TrailBuilder.MAX
    }

    // ---------------------------------------------------------------- 开关

    fun start() {
        if (job?.isActive == true) return
        if (!SdrNative.available) {
            _state.value = _state.value.copy(
                enabled = false,
                error = tr("native 库不可用，无法解码")
            )
            return
        }
        val ok = runCatching { SdrNative.adsbStart() }.getOrDefault(false)
        if (!ok) {
            _state.value = _state.value.copy(enabled = false, error = tr("启动 ADS-B 解调失败"))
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
        // 时间戳只在这里记：参考点"有多新"直接决定本地解码还能不能用
        receiverAtMs = SystemClock.elapsedRealtime()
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
            // 当前强度走指数滑动平均，峰值单独记一个最大值。
            // 原来两件事都用 maxOf：数字只会涨不会降，目标飞远也停在过顶时的读数，
            // 看起来就是"信号强度从来不变化"。
            rssiDb = smoothRssi(prev.rssiDb, frame.rssiDb),
            rssiPeakDb = maxOf(prev.rssiPeakDb, frame.rssiDb)
        ) ?: Aircraft(
            icao = frame.icao,
            messages = 1,
            firstSeenMs = nowMs,
            lastSeenMs = nowMs,
            rssiDb = frame.rssiDb,
            rssiPeakDb = frame.rssiDb,
            // 机型只在首次出现时查一次：结果由 ICAO 地址决定，之后不会再变；
            // 查不到就一直是 null（界面画通用剪影），不会因为后续报文突然换一个型号
            typeCode = AircraftDb.lookup(frame.icao)?.code,
            typeName = AircraftDb.lookup(frame.icao)?.name
        )

        // 机型库是后台线程解析的：启动后最初几秒进来的目标首次查表会落空。
        // 这里补一次查表，避免它们整个生命周期都停在"机型未知"。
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
        if (u.emitterCat > 0) out = out.copy(emitterCat = u.emitterCat)
        u.altitudeFt?.let { out = out.copy(altitudeFt = it) }
        u.groundSpeedKt?.let { out = out.copy(groundSpeedKt = it) }
        u.trackDeg?.let { out = out.copy(trackDeg = it) }
        u.verticalRateFpm?.let { out = out.copy(verticalRateFpm = it) }
        u.squawk?.let { out = out.copy(squawk = it) }

        val cpr = u.cpr
        if (cpr != null) {
            // 位置报文是"空中/地面"的权威：起飞后 TC 从 5-8 变 9-18，必须跟着翻回来。
            // 只置 true 不复位的话，刚起飞的飞机会在列表里挂一辈子"地面"
            out = out.copy(onGround = u.onGround)
            if (u.onGround) {
                // 地面位置走 90° 网格，**不能**塞进空中的奇偶配对里 ——
                // 混进去会把同一架飞机的纬度算到另一个半球去。
                // 地面目标没有全局解可用，只能靠参考点：那就必须要求参考点是新的，
                // 否则机场边的车一动，停机坪上的目标就整体搬到几十公里外
                val rLat = receiverLat
                val rLon = receiverLon
                val fresh = SystemClock.elapsedRealtime() - receiverAtMs <= RECEIVER_TTL_MS
                if (rLat != null && rLon != null && fresh) {
                    val p = AdsbDecoder.decodeSurfaceCpr(cpr, rLat, rLon)
                    if (p != null) {
                        // 位置是否采纳由 TrailBuilder 统一裁决（跳点不挪当前位置），
                        // 不能先写 lat/lon 再判 —— 那样一帧坏解码就会把图标瞬移走
                        out = TrailBuilder.append(out, p, nowMs)
                    }
                }
            } else {
                if (cpr.odd) cprOdd[u.icao] = cpr else cprEven[u.icao] = cpr
                val pos = resolvePosition(u.icao, cpr)
                if (pos != null) {
                    out = TrailBuilder.append(out, pos, nowMs)
                }
            }
        }
        return out
    }

    /**
     * 解位置：**全局优先**，局部只作兜底。
     *
     * 全局解码（奇偶帧配对）不需要任何参考点，因此是唯一"设备在移动也不会算错"的路径；
     * 局部解码（单帧 + 参考点）快，但参考点一旦过期或设备在动，就会按错的分区解出
     * 几百公里外的坐标。所以：
     *
     * 1. 奇偶帧能配上就只用全局解，局部解连试都不试；
     * 2. 配不上对时才用局部解，且必须同时满足 [localFixAcceptable]：参考点足够新、
     *    解出来的点能接上这条航迹的上一位置。宁可这一帧没有位置，也不要让飞机在地图上
     *    跳到一个错的分区去。
     */
    private fun resolvePosition(icao: String, cpr: CprFrame): LatLon? {
        val even = cprEven[icao]
        val odd = cprOdd[icao]
        if (even != null && odd != null) {
            AdsbDecoder.decodeGlobalCpr(even, odd, cpr.odd)?.let { return it }
        }

        val rLat = receiverLat ?: return null
        val rLon = receiverLon ?: return null
        val p = AdsbDecoder.decodeLocalCpr(cpr, rLat, rLon) ?: return null
        val prev = aircraft[icao]?.let { a ->
            val la = a.lat
            val lo = a.lon
            if (la != null && lo != null) LatLon(la, lo) else null
        }
        val age = SystemClock.elapsedRealtime() - receiverAtMs
        return if (localFixAcceptable(prev, p, age)) p else null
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
        // 只把收到至少 2 帧的目标交给界面：单帧的幽灵不进列表、不上地图。
        // 过滤放在映射之前，省掉对不可见目标算距离/方位。
        val list = aircraft.values.filter { it.messages >= MIN_MESSAGES_TO_SHOW }.map { a ->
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
