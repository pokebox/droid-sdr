package cn.pokebox.droidsdr.core.actions

import cn.pokebox.droidsdr.core.i18n.tr

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import cn.pokebox.droidsdr.core.ConnectionState
import cn.pokebox.droidsdr.core.FreqFormat
import cn.pokebox.droidsdr.core.SdrController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * 输入分发：把蓝牙媒体键、键盘、手柄（含摇杆）翻译成 [ActionCatalog] 里的动作。
 *
 * 三件事必须同时成立才有得玩：
 * 1. **MediaSession** 处于 active —— 否则 AVRCP 按键根本不会送到本应用；
 * 2. 按键的 `deviceId` 能查到设备类型（蓝牙/键盘/手柄），据此选配置；
 * 3. 动作执行走 [ActionRunner]，与界面操作同一条路径。
 *
 * 键盘与手柄只在**应用前台**有效（Android 不允许全局键盘钩子）；蓝牙媒体键靠
 * MediaSession 可以后台生效，前提是进程还活着（SdrService 在前台跑着）。
 */
class InputDispatcher(
    private val ctx: Context,
    private val controller: SdrController,
    private val scope: CoroutineScope,
) {
    private val store = BindingStore(ctx)
    private val runner = ActionRunner(controller)
    private val audio = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var session: MediaSession? = null
    private var focusRequest: AudioFocusRequest? = null
    private var ticker: Job? = null
    private var nowPlayingJob: Job? = null

    /** 媒体卡片上显示的"现在在听什么"。[audible] 为 false 时会话整个收起来。 */
    private class NowPlaying(val audible: Boolean, val title: String, val subtitle: String)

    /**
     * 面板打开期间置 true：按键只上报用于高亮，**不执行任何动作**。
     *
     * 目的是让用户"按一下就知道这个键解析成哪一项"，而不是按一下就改了频率。
     */
    @Volatile
    var captureMode: Boolean = false

    private val _presses = MutableStateFlow<PressEvent?>(null)

    /** 最近一次按下的输入端，供界面高亮；[PressEvent.seq] 每次递增，重复按同一个键也会重新触发。 */
    val presses: StateFlow<PressEvent?> = _presses.asStateFlow()

    private var pressSeq = 0L

    /** 各轴当前"按下状态"（带方向）；松开后清空，保证下次按下还能再记一条。 */
    private val axisLogged = HashMap<String, String>()

    /** 捕获用的轴按下态：区分"还按着"与"又推了一次"。 */
    private val axisPressed = HashMap<String, String>()

    /**
     * 该轴是否属于"连续量"。
     *
     * 十字键、部分手柄的自定义键在 HID 里是轴，但取值只有 -1/0/1——它们本质是按键。
     * 判定依据：见过中间值（0.2~0.8）才认为可连续，否则按数字通道处理。
     */
    private val axisIsAnalog = HashMap<String, Boolean>()

    /** 每个轴当前处于哪个方向（`base+` / `base-` / 无）。 */
    private val axisPressState = HashMap<String, String>()

    /** 最近一次"数字通道"发布的时刻，用于捕获时让数字优先于同时到达的轴。 */
    private var lastKeyPublishNs = 0L

    /** 诊断日志限流：同一设备同一动作 120ms 内只记一条。 */
    private var lastDiagKey: String? = null
    private var lastDiagNs = 0L

    data class PressEvent(val input: String, val seq: Long)

    /**
     * 原始输入事件（调试用）：**在映射解析之前**记录，因此未绑定、无法识别的键也会出现。
     *
     * 存在的意义是回答"车机/耳机到底发了什么"：接听、挂断这类键走的是 HFP 的 AT 命令，
     * 根本不进 KeyEvent；媒体键走 AVRCP 才轮得到 MediaSession。没有这张表只能靠猜。
     */
    data class RawEvent(
        val seq: Long,
        val source: String,
        val device: String,
        val code: String,
        val action: String,
        /** 解析出的输入端 id；null 表示当前输入源下没有对应动作位。 */
        val mapped: String?,
    )

    private var rawSeq = 0L
    private val _raw = MutableStateFlow<List<RawEvent>>(emptyList())

    val rawEvents: StateFlow<List<RawEvent>> = _raw.asStateFlow()

    private fun logRaw(source: String, device: String, code: String, action: String, mapped: String?) {
        _raw.value = (_raw.value + RawEvent(++rawSeq, source, device, code, action, mapped)).takeLast(MAX_RAW)
    }

    /** 只保留最近若干条：调试面板不是日志系统，看的是"刚按下的这个"。 */
    fun clearRawEvents() {
        _raw.value = emptyList()
    }

    /** 按住中的输入端 → 按下时刻；用于长按判定与重复。 */
    private val holding = HashMap<String, Long>()
    private val holdingFired = HashSet<String>()

    /** 摇杆当前值，轴 → -1..1。 */
    /** 写入在输入事件回调，读取在 tick；用并发容器避免跨线程改动同一张表。 */
    private val axes = java.util.concurrent.ConcurrentHashMap<String, Float>()

    /**
     * 音频焦点策略：
     * - `whenIdle`：只在没有其它播放器时接收按键（不打断音乐）
     * - `force`：主动申请独占焦点，抢占按键（会让别的播放器暂停）
     */
    var focusPolicy: String = "whenIdle"
        set(v) {
            field = v
            applyFocusPolicy()
        }

    fun start() {
        if (session == null) {
            val cb = object : MediaSession.Callback() {
                override fun onMediaButtonEvent(intent: android.content.Intent): Boolean {
                    val ev = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(android.content.Intent.EXTRA_KEY_EVENT, KeyEvent::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(android.content.Intent.EXTRA_KEY_EVENT)
                    } ?: return super.onMediaButtonEvent(intent)
                    logRaw(tr("蓝牙"), "AVRCP", KeyEvent.keyCodeToString(ev.keyCode), actionName(ev.action), inputIdOf(ev, "bluetooth"))
                    handleKey(ev, "bluetooth")
                    return true
                }
            }
            session = MediaSession(ctx, "droidSDR").apply {
                setCallback(cb)
                setFlags(
                    MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                        MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
                )
                // 刻意不在这里 isActive = true：激活与否交给 [publishNowPlayingLoop]
                // 按"当前有没有声音输出"决定。否则未连接时也会先闪一下空的媒体卡片。
            }
        }
        applyFocusPolicy()
        // 媒体卡片 / 控制中心的"正在播放"卡片：ColorOS 16 的双耳机音频共享入口就挂在那张卡片上，
        // 没有 metadata + PlaybackState 的会话在系统看来只是"一个后台服务"，卡片不会出现。
        if (nowPlayingJob == null) {
            nowPlayingJob = scope.launch { publishNowPlayingLoop() }
        }
        if (ticker == null) {
            ticker = scope.launch {
                var last = System.nanoTime()
                while (isActive) {
                    delay(16)
                    val now = System.nanoTime()
                    val dtMs = (now - last) / 1_000_000
                    last = now
                    tick(dtMs)
                }
            }
        }
    }

    /**
     * 跟着控制器状态更新"正在播放"。
     *
     * 只订阅选中通道/连接状态/ADS-B 这几个会改变卡片文案的量，并 distinctUntilChanged：
     * uiState 里还有 5 Hz 的电平，直接收会把 metadata 每 200 ms 重设一次。
     */
    private suspend fun publishNowPlayingLoop() {
        controller.uiState
            .map { s ->
                val v = s.vfos.firstOrNull { it.id == s.selectedVfoId }
                NowPlaying(
                    // 只有"真的在往扬声器送声音"才让系统显示媒体卡片：
                    // 连着设备且不是 ADS-B 模式。ADS-B 占满整个带宽、根本不出声，
                    // 断开/拔线之后更没得播 —— 这两种情况都不该在状态栏留媒体窗。
                    audible = s.connection == ConnectionState.Connected && !s.adsbMode,
                    title = when {
                        s.adsbMode -> "ADS-B · 1090 MHz"
                        v != null -> "${FreqFormat.compact(v.freqHz, 3)} ${v.mode.label}"
                        else -> "droidSDR"
                    },
                    subtitle = if (s.adsbMode) tr("航空器监视") else tr("droidSDR 接收机")
                )
            }
            .distinctUntilChanged()
            .collect { pushNowPlaying(it) }
    }

    private fun pushNowPlaying(np: NowPlaying) {
        val s = session ?: return
        runCatching {
            if (!np.audible) {
                deactivateSession(s)
                return@runCatching
            }
            // 断开期间会话是失活的，重新有声音时再激活
            if (!s.isActive) s.isActive = true
            s.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, np.title)
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, np.subtitle)
                    .build()
            )
            // 不声明任何 action：卡片上没有播放/暂停按钮，就不会出现"按了没反应"。
            s.setPlaybackState(
                PlaybackState.Builder()
                    .setState(
                        PlaybackState.STATE_PLAYING,
                        PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                        1f
                    )
                    .build()
            )
        }
    }

    /**
     * 没有音频输出时把会话彻底收起来。
     *
     * 三件事缺一不可：清 metadata（卡片上的标题/封面）、置 STOPPED（不是 PAUSED——
     * 暂停态在系统看来仍是"一个媒体会话"，灵动岛和媒体卡片照样留着）、
     * 最后置 `isActive = false`，系统才会把它从媒体列表中移除。
     */
    private fun deactivateSession(s: MediaSession) {
        s.setMetadata(null)
        s.setPlaybackState(
            PlaybackState.Builder()
                .setState(
                    PlaybackState.STATE_STOPPED,
                    PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                    0f
                )
                .build()
        )
        s.isActive = false
    }

    /** 只停轮询，保留 MediaSession（退到后台时用）。 */
    fun stopTicking() {
        ticker?.cancel()
        ticker = null
        holding.clear()
        holdingFired.clear()
        axes.clear()
    }

    fun stop() {
        ticker?.cancel()
        ticker = null
        nowPlayingJob?.cancel()
        nowPlayingJob = null
        session?.isActive = false
        session?.release()
        session = null
        abandonFocus()
    }

    // ---------------------------------------------------------------- 事件入口

    /** Activity.dispatchKeyEvent 转发进来；不认识的键必须放行。 */
    fun onKeyEvent(e: KeyEvent): Boolean {
        val src = when {
            e.isFromSource(InputDevice.SOURCE_GAMEPAD) || e.isFromSource(InputDevice.SOURCE_JOYSTICK) -> "gamepad"
            else -> "keyboard"
        }
        logRaw(
            if (src == "gamepad") tr("手柄") else tr("键盘"),
            e.device?.name.orEmpty(),
            KeyEvent.keyCodeToString(e.keyCode),
            actionName(e.action),
            inputIdOf(e, src)
        )
        return handleKey(e, src)
    }

    /** 摇杆与扳机轴。返回 true 表示已消费。 */
    fun onMotionEvent(e: MotionEvent): Boolean {
        // 手柄触摸板/自定义键以"鼠标按键"形式到达，必须先于摇杆逻辑处理
        if (handlePointerButton(e)) return true

        val dev = e.device ?: return false
        if (dev.sources and InputDevice.SOURCE_JOYSTICK == 0 &&
            dev.sources and InputDevice.SOURCE_GAMEPAD == 0
        ) return false

        // 安卓会把左摇杆/十字键**合成方向键**做焦点导航，这一步发生在 View 系统里。
        // 只要本设备有任意轴被映射过，就把整条运动事件吃掉——否则小幅推动仍会被
        // 系统拿去移动 Compose 焦点，与我们的动作打架。
        val padProfile = store.resolve("gamepad", "")
        val anyAxisMapped = dev.motionRanges.any { r ->
            val base = "gamepad:AXIS_${r.axis}"
            padProfile.bindingOf("$base+") != null || padProfile.bindingOf("$base-") != null
        }

        var consumed = anyAxisMapped

        // 遍历设备声明的**全部**轴，而不是只认 X/Y/RX/RY：
        // 多通道手柄（飞行摇杆、带扳机的）会多出 Z/RZ/THROTTLE/BRAKE 等。
        dev.motionRanges.forEach { range ->
            val axis = range.axis
            val v = e.getAxisValue(axis)
            val base = "gamepad:AXIS_$axis"
            axes[base] = v

            // 方向并入输入 id：+ 与 − 是两套独立输入，可以各自绑不同动作
            val signed = when {
                v > AXIS_TRIGGER -> "$base+"
                v < -AXIS_TRIGGER -> "$base-"
                else -> null
            }
            if (v > 0.2f && v < 0.8f || v < -0.2f && v > -0.8f) {
                axisIsAnalog[base] = true
            }

            if (!captureMode) {
                // 数字型轴（只出 -1/0/1）：走按键语义，避免快按被 16ms 轮询漏掉
                val cur = axisPressState[base]
                if (signed != cur) {
                    if (cur != null) releaseAxis(cur)
                    if (signed != null && axisIsAnalog[base] != true) onPressDown(signed)
                    if (signed != null) axisPressState[base] = signed else axisPressState.remove(base)
                }
            }

            if (signed != null) {
                consumed = true
                // 边沿触发：只有在"从松到推"的那一次上报。
                // 用值变化判断会让同一个方向推第二次不再上报，表现为"第一次能绑，后面绑不上"。
                if (captureMode && axisPressed[base] != signed) {
                    axisPressed[base] = signed
                    val justKeyed = (System.nanoTime() - lastKeyPublishNs) / 1_000_000 < 200
                    if (!justKeyed) _presses.value = PressEvent(signed, ++pressSeq)
                }
            } else if (axisPressed.remove(base) != null) {
                // 回中：清掉按下态，下次同方向才能再次触发
            }

            // 日志按"按下 / 松开"成对记录，且**每按一次都记**。
            // 之前用单一变量去重，同一个自定义按键按第二次就被吞掉——
            // 而自定义按键恰恰最可能被实现成一个轴，看不出就等于"没反应"。
            val prev = axisLogged[base]
            val nowPressed = when {
                v >= AXIS_LOG_ON -> "$base+"
                v <= -AXIS_LOG_ON -> "$base-"
                else -> null
            }
            if (nowPressed != null) {
                if (prev != nowPressed) {
                    axisLogged[base] = nowPressed
                    logRaw(tr("手柄"), dev.name.orEmpty(), "AXIS_$axis", "%.2f".format(v), nowPressed)
                }
            } else if (prev != null && kotlin.math.abs(v) < AXIS_LOG_OFF) {
                axisLogged.remove(base)
                logRaw(tr("手柄"), dev.name.orEmpty(), "AXIS_$axis", tr("松开"), null)
            }
        }
        return consumed
    }

    // ---------------------------------------------------------------- 内部

    private fun handleKey(e: KeyEvent, sourceType: String): Boolean {
        val id = inputIdOf(e, sourceType) ?: return false

        // 捕获模式必须排在**查绑定之前**：键盘有上百个键，第一次绑定时该键在配置里
        // 根本不存在。先查绑定会把"按下即识别"退化成"必须已绑定才能识别"。
        if (captureMode) {
            // 返回/ESC 必须放行：捕获模式会把所有按键吃掉，连返回键也吞掉的话，
            // 面板关不掉（BackHandler 永远收不到事件）。这两个键也不适合做映射。
            if (e.keyCode == KeyEvent.KEYCODE_BACK || e.keyCode == KeyEvent.KEYCODE_ESCAPE) {
                return false
            }
            // DOWN 与 UP 都上报：部分设备/系统策略会吞掉方向键的 DOWN，只留 UP。
            // 只认 DOWN 的话，这类键在面板里既不高亮也绑不上。80ms 内同源去重。
            if (e.action == KeyEvent.ACTION_DOWN || e.action == KeyEvent.ACTION_UP) {
                publishPress(id)
            }
            if (e.action == KeyEvent.ACTION_UP) {
                holding.remove(id)
                holdingFired.remove(id)
                lastRepeat.remove(id)
            }
            return true
        }

        val b = resolveBinding(id, sourceType) ?: return false
        if (b.action == "none") return true
        // 明确选了模拟通道：数字事件只用来占位，不执行动作
        if (b.channel == "axis" && pairedAxisOf(e.keyCode) != null) return true

        when (e.action) {
            KeyEvent.ACTION_DOWN -> {
                onPressDown(id)
                return true
            }

            KeyEvent.ACTION_UP -> {
                onPressUp(id, b)
                return true
            }

            // 已映射的键，其重复/多字节等其它事件同样不许漏给系统，
            // 否则长按会一边跳频一边移动焦点。
            else -> return true
        }
    }

    /**
     * 鼠标按键（手柄触摸板 / 自定义键）。
     *
     * 这类键在 HID 里是 `BTN_MOUSE`，Android 会把它变成 `MotionEvent` 的
     * `ACTION_BUTTON_PRESS/RELEASE`，而不是 KeyEvent——只处理键盘事件的话完全看不到。
     */
    private fun handlePointerButton(e: MotionEvent): Boolean {
        if (e.action != MotionEvent.ACTION_BUTTON_PRESS && e.action != MotionEvent.ACTION_BUTTON_RELEASE) {
            return false
        }
        val id = "gamepad:POINTER_" + when (e.actionButton) {
            MotionEvent.BUTTON_PRIMARY -> "PRIMARY"
            MotionEvent.BUTTON_SECONDARY -> "SECONDARY"
            MotionEvent.BUTTON_TERTIARY -> "TERTIARY"
            MotionEvent.BUTTON_BACK -> "BACK"
            MotionEvent.BUTTON_FORWARD -> "FORWARD"
            else -> "BUTTON_${e.actionButton}"
        }
        val down = e.action == MotionEvent.ACTION_BUTTON_PRESS
        logRaw(tr("手柄"), e.device?.name.orEmpty(), id.substringAfter("gamepad:"), if (down) "DOWN" else "UP", id)

        if (captureMode) {
            if (down) _presses.value = PressEvent(id, ++pressSeq)
            return true
        }

        val b = resolveBinding(id, "gamepad") ?: return false
        if (b.action == "none") return true
        if (down) onPressDown(id) else onPressUp(id, b)
        return true
    }

    /** 上报一次"按下"，80ms 内同一输入只报一次（避免 DOWN/UP 成对重复）。 */
    private fun publishPress(id: String) {
        val now = System.nanoTime()
        val dup = _presses.value?.input == id && now - lastKeyPublishNs < 80_000_000
        if (dup) return
        lastKeyPublishNs = now
        _presses.value = PressEvent(id, ++pressSeq)
    }

    private fun resolveBinding(id: String, sourceType: String): InputBinding? {
        val profile = store.resolve(sourceType, "")
        return profile.bindingOf(id)
    }

    /** 轴回到中位：按"抬起"处理，触发一次动作（与按键一致）。 */
    private fun releaseAxis(id: String) {
        val b = resolveBinding(id, "gamepad") ?: return
        if (b.action == "none") return
        onPressUp(id, b)
    }

    private fun onPressDown(id: String) {
        if (holding.putIfAbsent(id, System.nanoTime()) == null) {
            holdingFired.remove(id)
        }
    }

    private fun onPressUp(id: String, b: InputBinding) {
        val start = holding.remove(id) ?: return
        val held = (System.nanoTime() - start) / 1_000_000
        if (!holdingFired.remove(id) && held < HOLD_MS) {
            runner.trigger(b.action, b, hold = false)
        }
    }

    /**
     * 诊断：面板打开期间，把**任何来源**的触摸/鼠标/摇杆事件按设备与动作记一条。
     *
     * 存在的意义是回答"这个键到底有没有产生事件"。只认摇杆时，手柄用鼠标或触摸
     * 形式上报的键会被完全忽略，事后无法区分"键没发"与"发了但没处理"。
     */
    fun logDiag(e: MotionEvent) {
        if (!captureMode) return
        // 触摸屏事件与输入映射无关，不进调试面板：手指点界面会把有用信息挤掉
        if (e.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) return
        val dev = e.device?.name.orEmpty()
        val key = "${e.action}|$dev"
        val now = System.nanoTime()
        if (key == lastDiagKey && now - lastDiagNs < 120_000_000) return
        lastDiagKey = key
        lastDiagNs = now

        val act = when (e.action) {
            MotionEvent.ACTION_DOWN -> "DOWN"
            MotionEvent.ACTION_UP -> "UP"
            MotionEvent.ACTION_MOVE -> "MOVE"
            MotionEvent.ACTION_HOVER_MOVE -> "HOVER"
            MotionEvent.ACTION_BUTTON_PRESS -> "BTN_DOWN"
            MotionEvent.ACTION_BUTTON_RELEASE -> "BTN_UP"
            else -> "action=${e.action}"
        }
        val src = when {
            e.isFromSource(InputDevice.SOURCE_MOUSE) -> tr("鼠标")
            e.isFromSource(InputDevice.SOURCE_JOYSTICK) -> tr("摇杆")
            e.isFromSource(InputDevice.SOURCE_TOUCHPAD) -> tr("触摸板")
            else -> "src=0x${Integer.toHexString(e.source)}"
        }
        val btn = if (e.action == MotionEvent.ACTION_BUTTON_PRESS || e.action == MotionEvent.ACTION_BUTTON_RELEASE) {
            " btn=${e.actionButton}"
        } else ""
        logRaw(tr("诊断"), dev, "$src$btn", act, null)
    }

    /** 每帧：长按重复 + 摇杆连续动作。 */
    private fun tick(dtMs: Long) {
        if (captureMode) return
        val now = System.nanoTime()
        // 长按
        holding.forEach { (id, start) ->
            val held = (now - start) / 1_000_000
            if (held < HOLD_MS) return@forEach
            val last = lastRepeat[id] ?: 0L
            if (held - last < REPEAT_MS && holdingFired.contains(id)) return@forEach
            lastRepeat[id] = held
            holdingFired.add(id)
            fire(id, hold = true)
        }
        // 摇杆：按当前方向选绑定，幅度用整形后的绝对值
        if (axes.isEmpty()) return
        val padProfile = store.resolve("gamepad", "")
        // 用迭代器删除：在 forEach 里改集合会抛 ConcurrentModificationException。
        // 摇杆回中必然走到删除分支，所以这个崩法在"一绑定就松手"时必现。
        val it = axes.entries.iterator()
        while (it.hasNext()) {
            val (base, raw) = it.next()
            if (raw == 0f) {
                it.remove()
                continue
            }
            // 数字型轴已按按键语义处理，这里不再重复执行
            if (axisIsAnalog[base] != true) continue
            val id = if (raw > 0f) "$base+" else "$base-"
            val b = padProfile.bindingOf(id) ?: continue
            val spec = ActionCatalog.byId(b.action) ?: continue
            if (!spec.analog) continue
            // 通道裁决：只认数字 → 跳过轴；自动且同源按键已绑 → 也跳过（数字优先）
            if (b.channel == "key") continue
            if (b.channel == "auto") {
                val paired = pairedKeyOf(base.substringAfter("gamepad:AXIS_").toIntOrNull() ?: -1)
                if (paired != null && padProfile.bindingOf("gamepad:BUTTON_${KeyEvent.keyCodeToString(paired).removePrefix("KEYCODE_BUTTON_")}") != null) continue
            }
            val mag = kotlin.math.abs(b.shape(raw))
            if (mag == 0f) continue
            runner.analog(b.action, b, mag, dtMs)
        }
    }

    private val lastRepeat = HashMap<String, Long>()

    private fun fire(id: String, hold: Boolean) {
        val type = id.substringBefore(':')
        val srcType = if (type == "bt") "bluetooth" else type
        val profile = store.resolve(srcType, "")
        val b = profile.bindingOf(id) ?: return
        if (hold && b.hold != 0f) {
            runner.trigger(b.action, b, hold = true)
        }
    }

    private fun inputIdOf(e: KeyEvent, sourceType: String): String? {
        val name = when (e.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> "PLAY_PAUSE"
            KeyEvent.KEYCODE_MEDIA_PLAY -> "PLAY"
            KeyEvent.KEYCODE_MEDIA_PAUSE -> "PAUSE"
            KeyEvent.KEYCODE_MEDIA_NEXT -> "NEXT"
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> "PREV"
            KeyEvent.KEYCODE_MEDIA_STOP -> "STOP"
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> "FF"
            KeyEvent.KEYCODE_MEDIA_REWIND -> "REW"
            KeyEvent.KEYCODE_HEADSETHOOK -> "HOOK"
            else -> null
        }
        if (name != null && sourceType == "bluetooth") return "bt:$name"

        // 键盘/手柄用 KeyCode 名；手柄的 A/B/X/Y 与十字键走 BUTTON_ 前缀
        val kc = KeyEvent.keyCodeToString(e.keyCode)   // 已带 KEYCODE_ 前缀
        return when (sourceType) {
            "gamepad" -> "gamepad:${kc.removePrefix("KEYCODE_")}"
            else -> "keyboard:$kc"
        }
    }

    /**
     * 数字/模拟配对表。
     *
     * Linux 手柄映射里扳机是"键 + 轴"双通道：LT 同时发 `BTN_TL2` 与 `ABS_Z`，
     * RT 发 `BTN_TR2` 与 `ABS_RZ`。其它键一般只有一路，不需要裁决。
     */
    private fun pairedAxisOf(keyCode: Int): Int? = when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_L2 -> MotionEvent.AXIS_Z
        KeyEvent.KEYCODE_BUTTON_R2 -> MotionEvent.AXIS_RZ
        else -> null
    }

    private fun pairedKeyOf(axis: Int): Int? = when (axis) {
        MotionEvent.AXIS_Z -> KeyEvent.KEYCODE_BUTTON_L2
        MotionEvent.AXIS_RZ -> KeyEvent.KEYCODE_BUTTON_R2
        else -> null
    }

    private fun actionName(action: Int): String = when (action) {
        KeyEvent.ACTION_DOWN -> "DOWN"
        KeyEvent.ACTION_UP -> "UP"
        KeyEvent.ACTION_MULTIPLE -> "MULTI"
        else -> action.toString()
    }

    private fun deviceIdOf(e: KeyEvent): String {
        val d = e.device ?: return ""
        // 蓝牙媒体键：AVRCP 走的虚拟设备拿不到 MAC，用名称做二级标识
        return if (e.isFromSource(InputDevice.SOURCE_KEYBOARD)) {
            "${d.vendorId}:${d.productId}"
        } else d.name.orEmpty()
    }

    private fun applyFocusPolicy() {
        val s = session ?: return
        s.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                        PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or
                        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS
                )
                .setState(
                    if (focusPolicy == "force") PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                    PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                    1f
                )
                .build()
        )
        if (focusPolicy == "force") requestFocus() else abandonFocus()
    }

    private fun requestFocus() {
        if (focusRequest != null) return
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { }
            .build()
        focusRequest = req
        runCatching { audio.requestAudioFocus(req) }
            .onFailure { Log.w(TAG, "requestAudioFocus: ${it.message}") }
    }

    private fun abandonFocus() {
        focusRequest?.let { runCatching { audio.abandonAudioFocusRequest(it) } }
        focusRequest = null
    }

    companion object {
        private const val TAG = "InputDispatcher"
        private const val MAX_RAW = 60

        /**
         * 轴值越过这个阈值才算"推了摇杆"。
         *
         * 定在 0.35 而不是 0.6：部分手柄的量程归一化后推到底也只有 0.5 左右，
         * 阈值过高会出现"调试面板看得到、却绑不上"的怪现象。
         */
        private const val AXIS_TRIGGER = 0.35f

        /** 调试记录阈值：比动作阈值低，避免"按了但幅度不够"的键完全不显示。 */
        private const val AXIS_LOG_ON = 0.3f

        /** 回落到这个值以下算松开。 */
        private const val AXIS_LOG_OFF = 0.15f
        private const val HOLD_MS = 500L
        private const val REPEAT_MS = 120L
    }
}
