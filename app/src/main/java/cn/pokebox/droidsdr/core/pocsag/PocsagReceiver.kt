package cn.pokebox.droidsdr.core.pocsag

import android.util.Log
import cn.pokebox.droidsdr.core.channel.AudioConsumer
import cn.pokebox.droidsdr.core.channel.ChannelHub
import cn.pokebox.droidsdr.core.channel.ChannelSource
import cn.pokebox.droidsdr.core.channel.VfoAudioBackend
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * POCSAG 解码器的宿主：挂在某条电台通道的抽头上，把解出来的消息留给界面。
 *
 * 抽头位置和录音一样在静噪之后、音量之前，所以静音不影响解码。
 * 一次只能挂一条通道——寻呼是单频点的事，同时盯多个频点没有意义。
 */
class PocsagReceiver {

    companion object {
        private const val TAG = "Pocsag"
        /** 列表上限，防止长期挂机把内存吃满。 */
        private const val MAX_MESSAGES = 300
    }

    data class UiState(
        val running: Boolean = false,
        val vfoId: Int = -1,
        /** 铁路模式：只留铁路寻呼号，并按字段展开。 */
        val railway: Boolean = false,
        val messages: List<PocsagMessage> = emptyList(),
        /** 累计解码条数（清空列表不清它）。 */
        val total: Int = 0,
        val lastBaud: Int = 0
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var consumer: AudioConsumer? = null
    private val decoder = PocsagDecoder()

    fun start(vfoId: Int) {
        if (_state.value.running && _state.value.vfoId == vfoId) { return }
        stop()
        decoder.reset()

        val c = object : AudioConsumer {
            override val name = "pocsag"
            override fun onAudio(pcm: ShortArray, frames: Int) {
                val out = ArrayList<PocsagMessage>(4)
                decoder.feed(pcm, frames, out)
                if (out.isEmpty()) { return }
                val st = _state.value
                val keep = if (st.railway) out.filter { RailwayLbj.isRailway(it.address) } else out
                if (keep.isEmpty()) {
                    _state.value = st.copy(total = st.total + out.size, lastBaud = decoder.lastBaud)
                    return
                }
                // 同一段音频在多个相位上可能解出同样内容，按 (地址, 内容) 去重
                val merged = (st.messages + keep).let { list ->
                    val seen = HashSet<String>()
                    list.asReversed().filter { m ->
                        seen.add("${m.address}|${m.text}|${m.rawHex}")
                    }.asReversed()
                }
                val trimmed = if (merged.size > MAX_MESSAGES) {
                    merged.subList(merged.size - MAX_MESSAGES, merged.size).toList()
                } else merged
                _state.value = st.copy(
                    messages = trimmed,
                    total = st.total + out.size,
                    lastBaud = decoder.lastBaud
                )
                Log.i(TAG, "decoded ${keep.size}: " + keep.joinToString { "${it.address}/${it.text.take(24)}" })
            }
        }
        consumer = c
        ChannelHub.audio(ChannelSource.Vfo(vfoId)) {
            VfoAudioBackend(vfoId, ChannelHub.TapId.POCSAG)
        }.attach(c)
        _state.value = _state.value.copy(running = true, vfoId = vfoId)
    }

    fun stop() {
        consumer?.let { c -> ChannelHub.existing(ChannelSource.Vfo(_state.value.vfoId))?.detach(c) }
        consumer = null
        decoder.reset()
        _state.value = _state.value.copy(running = false, vfoId = -1)
    }

    fun setRailway(on: Boolean) {
        _state.value = _state.value.copy(railway = on)
    }

    fun clear() {
        _state.value = _state.value.copy(messages = emptyList(), total = 0)
    }
}
