package cn.pokebox.droidsdr.core.channel

import cn.pokebox.droidsdr.core.SdrNative

/**
 * 电台通道后端：从 native 的某个抽头取音频。
 *
 * 抽头位置在 native 里固定在"静噪之后、音量与静音之前"，所以这里拿到的
 * 永远是解调结果——**通道静音不影响这里的消费者**（SSTV 静音照样能解）。
 */
class VfoAudioBackend(
    private val vfoId: Int,
    private val tapId: Int
) : AudioBackend {

    override fun open() {
        runCatching { SdrNative.sstvTapOn(vfoId, tapId, true) }
    }

    override fun close() {
        runCatching { SdrNative.sstvTapOn(vfoId, tapId, false) }
    }

    override fun read(buf: ShortArray): Int =
        runCatching { SdrNative.tapPull(vfoId, tapId, buf) }.getOrDefault(0)
}
