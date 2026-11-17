package cn.pokebox.droidsdr.core.channel

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 数据通道的分层模型（VFO → Sink）。
 *
 * 以前"谁能拿数据"是写死的：录音一套 JNI、SSTV 一套 JNI，再加一个消费者就再写一遍。
 * 现在统一成：**一个源 = 一条通道，通道上可以挂任意多个消费者**。
 *
 * ```
 * SDR 设备 ──IQ──> 解调器 ──音频──> AudioChannel(Vfo 1) ──┬─> 扬声器
 *                                              ├─> 录音
 *                                              └─> SSTV
 * 麦克风 ─────────────────────> AudioChannel(Mic) ──┬─> SSTV
 *                                              └─> 录音
 * ```
 *
 * 通道自己起一个取数线程，取到一块就分发给所有消费者——消费者只关心"收到数据"，
 * 不关心数据从哪来、还有谁在收。
 */
sealed interface ChannelSource {
    /** 电台通道（对应 native 里的 VFO）。 */
    data class Vfo(val id: Int) : ChannelSource

    /**
     * 混音总线：所有通道推完之后的最终输出（等于送去扬声器的那一路）。
     *
     * 独立于任何单个 VFO，所以通道增删不影响它；内录就挂在这条通道上。
     */
    data object Mix : ChannelSource

    /** 设备麦克风，作为独立通道。 */
    data object Mic : ChannelSource
}

/** 通道的消费者。回调在通道的取数线程上，不要在里面做重活以外的阻塞。 */
interface AudioConsumer {
    val name: String

    /**
     * @param pcm 交错立体声 int16（左右相同），长度 = frames * 2
     * @param frames 帧数（不是 short 数）
     */
    fun onAudio(pcm: ShortArray, frames: Int)
}

/** 数据源后端：负责打开/关闭源并从里面取数。 */
interface AudioBackend {
    fun open()
    fun close()

    /** 读一帧数据，返回帧数；0 表示暂时没数据。 */
    fun read(buf: ShortArray): Int
}

class AudioChannel internal constructor(
    val source: ChannelSource,
    private val backend: AudioBackend,
    private val bufferFrames: Int = 2048
) {
    private val consumers = CopyOnWriteArrayList<AudioConsumer>()

    @Volatile private var running = false
    private var pump: Thread? = null

    val consumerCount: Int get() = consumers.size

    fun attach(c: AudioConsumer) {
        if (consumers.none { it.name == c.name }) consumers.add(c)
        startIfNeeded()
    }

    fun detach(c: AudioConsumer) {
        consumers.removeAll { it.name == c.name }
        if (consumers.isEmpty()) stop()
    }

    fun detachAll() {
        consumers.clear()
        stop()
    }

    private fun startIfNeeded() {
        if (running) return
        running = true
        backend.open()
        pump = Thread({
            val buf = ShortArray(bufferFrames * 2)
            while (running) {
                val n = try {
                    backend.read(buf)
                } catch (t: Throwable) {
                    0
                }
                if (n <= 0) {
                    Thread.sleep(5)
                    continue
                }
                for (c in consumers) {
                    runCatching { c.onAudio(buf, n) }
                }
            }
        }, "chan-${source}").apply {
            priority = Thread.NORM_PRIORITY + 1
            isDaemon = true
            start()
        }
    }

    private fun stop() {
        running = false
        pump?.join(500)
        pump = null
        backend.close()
    }

    /** 换源（比如用户切了选中通道）：先关旧的再开新的。 */
    internal fun restart() {
        val wasRunning = running
        stop()
        if (wasRunning) startIfNeeded()
    }
}

/**
 * 全局通道表。同一条通道只存在一份，消费者按需 attach/detach。
 *
 * 用法：
 * ```
 * val ch = ChannelHub.audio(ChannelSource.Vfo(id)) { VfoAudioBackend(id, TAP_SSTV) }
 * ch.attach(sstvConsumer)
 * ```
 */
object ChannelHub {
    private val channels = ConcurrentHashMap<ChannelSource, AudioChannel>()

    fun audio(source: ChannelSource, backend: () -> AudioBackend): AudioChannel =
        channels.getOrPut(source) { AudioChannel(source, backend()) }

    fun existing(source: ChannelSource): AudioChannel? = channels[source]

    fun closeAll() {
        channels.values.forEach { it.detachAll() }
        channels.clear()
    }

    /**
     * 某个消费者要换通道时用：从所有通道上摘掉它，再挂到目标通道。
     */
    fun moveTo(consumer: AudioConsumer, source: ChannelSource) {
        channels.values.forEach { ch ->
            if (ch.source != source) ch.detach(consumer)
        }
        channels[source]?.attach(consumer)
    }

    /**
     * 抽头 id 约定（与 native 的 Tap 一致）：
     * 1 = 录音，2 = SSTV，3 = POCSAG 解码。新增消费者往后排，native 不用改。
     */
    object TapId {
        const val RECORD = 1
        const val SSTV = 2
        const val POCSAG = 3
    }
}
