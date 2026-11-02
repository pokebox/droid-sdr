package cn.pokebox.droidsdr.core.actions

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import cn.pokebox.droidsdr.core.SdrController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

    data class PressEvent(val input: String, val seq: Long)

    /** 按住中的输入端 → 按下时刻；用于长按判定与重复。 */
    private val holding = HashMap<String, Long>()
    private val holdingFired = HashSet<String>()

    /** 摇杆当前值，轴 → -1..1。 */
    private val axes = HashMap<String, Float>()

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
                isActive = true
            }
        }
        applyFocusPolicy()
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
        return handleKey(e, src)
    }

    /** 摇杆与扳机轴。返回 true 表示已消费。 */
    fun onMotionEvent(e: MotionEvent): Boolean {
        val dev = e.device ?: return false
        if (dev.sources and InputDevice.SOURCE_JOYSTICK == 0 &&
            dev.sources and InputDevice.SOURCE_GAMEPAD == 0
        ) return false

        var consumed = false
        fun axis(id: String, value: Float) {
            axes[id] = value
            consumed = true
        }
        axis("gamepad:AXIS_LX", e.getAxisValue(MotionEvent.AXIS_X))
        axis("gamepad:AXIS_LY", e.getAxisValue(MotionEvent.AXIS_Y))
        axis("gamepad:AXIS_RX", e.getAxisValue(MotionEvent.AXIS_RX))
        axis("gamepad:AXIS_RY", e.getAxisValue(MotionEvent.AXIS_RY))
        return consumed
    }

    // ---------------------------------------------------------------- 内部

    private fun handleKey(e: KeyEvent, sourceType: String): Boolean {
        val id = inputIdOf(e, sourceType) ?: return false
        val devId = deviceIdOf(e)
        val profile = store.resolve(sourceType, devId)
        val b = profile.bindingOf(id)
        Log.d(TAG, "key ${e.keyCode} src=$sourceType id=$id dev=$devId profile=${profile.name} bound=${b?.action}")
        if (b == null) return false
        if (b.action == "none") return true

        when (e.action) {
            KeyEvent.ACTION_DOWN -> {
                if (holding.putIfAbsent(id, System.nanoTime()) == null) {
                    holdingFired.remove(id)
                }
                return true
            }

            KeyEvent.ACTION_UP -> {
                val start = holding.remove(id) ?: return true
                val held = (System.nanoTime() - start) / 1_000_000
                if (!holdingFired.remove(id) && held < HOLD_MS) {
                    // 短按
                    runner.trigger(b.action, b, hold = false)
                }
                return true
            }
        }
        return false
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
        // 摇杆
        if (axes.isEmpty()) return
        axes.forEach { (id, raw) ->
            val profile = store.resolve("gamepad", "")
            val b = profile.bindingOf(id) ?: return@forEach
            val spec = ActionCatalog.byId(b.action) ?: return@forEach
            if (!spec.analog) return@forEach
            val shaped = b.shape(raw)
            if (shaped == 0f) {
                if (raw == 0f) axes.remove(id)
                return@forEach
            }
            runner.analog(b.action, b, shaped, dtMs)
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
        private const val HOLD_MS = 500L
        private const val REPEAT_MS = 120L
    }
}
