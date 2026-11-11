package cn.pokebox.droidsdr.core.channel

import cn.pokebox.droidsdr.core.SdrNative

/**
 * 混音总线后端：从 native 的总输出抽头取音频。
 *
 * 抽头位置在各通道的音量/静音/独奏之后、系统音量之前，所以这里拿到的
 * 就是"送去扬声器的最终混音"——通道推子、静音、独奏都会体现在里面，
 * 手机音量不会（那是 Android 在应用之后施加的）。
 */
class MixAudioBackend : AudioBackend {

    override fun open() {
        runCatching { SdrNative.setMixRecord(true) }
    }

    override fun close() {
        runCatching { SdrNative.setMixRecord(false) }
    }

    override fun read(buf: ShortArray): Int =
        runCatching { SdrNative.mixRecordPull(buf) }.getOrDefault(0)
}
