package cn.pokebox.droidsdr.core

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 通道录音的两处纯逻辑：WAV 头、静音判定。
 *
 * 抽出来是因为这两处**错了也听不出来**：
 * - WAV 头的 `byteRate` / `blockAlign` 与声道数不一致时，大多数播放器照样能放，
 *   只是时长显示错一倍——正是这种"看起来正常"的错误最难发现；
 * - 静音判定放宽一点就会把低电平噪声尾巴切掉，听感上是"语音开头被吃掉"。
 *
 * 所以用单测钉住，而不是上机听。
 */
object ChannelAudio {

    /**
     * 44 字节 PCM WAV 头。
     *
     * @param channels 1（单声道）或 2（立体声）。16 bit，所以每样本 2 字节。
     */
    fun wavHeader(sampleRate: Int, channels: Int, dataBytes: Long): ByteArray {
        require(channels == 1 || channels == 2) { "channels 只能是 1 或 2" }
        val bb = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        val blockAlign = 2 * channels
        val byteRate = sampleRate.toLong() * blockAlign
        bb.put("RIFF".toByteArray())
        bb.putInt((36 + dataBytes).toInt())
        bb.put("WAVE".toByteArray())
        bb.put("fmt ".toByteArray())
        bb.putInt(16)
        bb.putShort(1)                                  // PCM
        bb.putShort(channels.toShort())
        bb.putInt(sampleRate)
        bb.putInt(byteRate.toInt())                     // byte rate = rate × blockAlign
        bb.putShort(blockAlign.toShort())               // block align = 2 × channels
        bb.putShort(16)                                 // bits per sample
        bb.put("data".toByteArray())
        bb.putInt(dataBytes.toInt())
        return bb.array()
    }

    /**
     * 这一块是不是"数字静音"。
     *
     * 判定用**全零**而不是"小于某个阈值"：上游 recorder 的阈值是 10e-6（float 满幅），
     * 换算到 int16 只有 0.33 LSB——也就是说它实际只会在采样真的是 0 时触发
     * （静噪关断、静音、解调输出为 0）。放宽到"小于 2 LSB"会把弱信号的噪声尾巴也切掉，
     * 表现为语音开头少一截。
     */
    fun isDigitalSilence(pcm: ShortArray, frames: Int): Boolean {
        val n = frames * 2
        for (i in 0 until n) {
            if (pcm[i].toInt() != 0) return false
        }
        return true
    }
}
