package cn.pokebox.droidsdr.core.channel

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log

/**
 * 麦克风通道后端：把设备麦克风当成一条独立音频通道。
 *
 * 和电台通道一样，挂在通道上的消费者只关心"收到数据"，不关心数据从哪来。
 * 这样自环、外放解码、以后的任何麦克风消费者都走同一层。
 */
class MicAudioBackend(
    private val raw: Boolean,
    private val rate: Int = 48_000,
    private val chunkFrames: Int = 2048,
    private val tag: String = "MicChannel"
) : AudioBackend {

    private var rec: AudioRecord? = null
    private val fbuf = FloatArray(chunkFrames)

    /** 实际打开后的采样率（设备可能给 44.1k）。 */
    var sampleRate: Int = rate
        private set

    /**
     * 先把麦克风打开，拿到真实采样率——解码器必须按这个速率建，
     * 否则 1500 Hz 会被当成 1378 Hz 解释，灰度全错。
     */
    @SuppressLint("MissingPermission")
    fun prepare(): Boolean {
        if (rec != null) return true
        val minBuf = AudioRecord.getMinBufferSize(
            rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT
        )
        if (minBuf <= 0) return false
        val sources = if (raw) {
            intArrayOf(MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.MIC)
        } else {
            intArrayOf(MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.UNPROCESSED)
        }
        for (src in sources) {
            val r = runCatching {
                AudioRecord(
                    src, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_FLOAT, minBuf * 8
                )
            }.getOrNull() ?: continue
            if (r.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { r.release() }
                continue
            }
            val started = runCatching {
                r.startRecording()
                r.recordingState == AudioRecord.RECORDSTATE_RECORDING
            }.getOrDefault(false)
            if (!started) {
                runCatching { r.release() }
                continue
            }
            Log.i(tag, "麦克风音源 = $src, rate=${r.sampleRate}")
            rec = r
            sampleRate = r.sampleRate.takeIf { it > 0 } ?: rate
            return true
        }
        return false
    }

    override fun open() {
        prepare()
    }

    override fun close() {
        rec?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        rec = null
    }

    override fun read(buf: ShortArray): Int {
        val r = rec ?: return 0
        val want = minOf(fbuf.size, buf.size / 2)
        val n = try {
            r.read(fbuf, 0, want, AudioRecord.READ_BLOCKING)
        } catch (t: Throwable) {
            return -1
        }
        if (n <= 0) return n
        for (i in 0 until n) {
            val v = (fbuf[i] * 32767f).coerceIn(-32768f, 32767f).toInt()
            buf[i * 2] = v.toShort()
            buf[i * 2 + 1] = v.toShort()
        }
        return n
    }

    /** 把 int16 还原成浮点（-1..1），给解码器和 WAV 写入用。 */
    fun toFloat(pcm: ShortArray, frames: Int, out: FloatArray) {
        for (i in 0 until frames) out[i] = pcm[i * 2] / 32768f
    }
}
