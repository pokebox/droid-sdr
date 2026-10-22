package org.sdrpp.nativeapp.core

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log

/**
 * 音频输出。
 *
 * 用系统 [AudioTrack] 的流模式，而不是 openSL/AAudio：解调在 native 侧已经算完，
 * 这里只做搬运，多引一个 JNI 音频库只会增加构建风险。
 *
 * 48 kHz 立体声 16 bit 与 native 引擎的输出格式一致（见 `Engine::AUDIO_SAMPLE_RATE`）。
 * 一次 20 ms（960 帧），延迟 ≈ AudioTrack 缓冲 + 20 ms，对讲机收听足够。
 */
class AudioPlayer {

    companion object {
        private const val TAG = "AudioPlayer"
        private const val CHUNK_FRAMES = 960
    }

    private var track: AudioTrack? = null
    private var thread: Thread? = null

    @Volatile
    private var running = false

    val isRunning: Boolean get() = running

    fun start(): Boolean {
        if (running) { return true }
        if (!SdrNative.available) { return false }

        val sr = SdrNative.audioSampleRate()
        val minBuf = AudioTrack.getMinBufferSize(
            sr,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            Log.e(TAG, "getMinBufferSize failed: $minBuf")
            return false
        }

        val t = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sr)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                // 2 倍最小缓冲：既不爆音也不会积压成几百毫秒的延迟
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Throwable) {
            Log.e(TAG, "AudioTrack build failed: ${e.message}")
            return false
        }

        // 音频走媒体流音量，交给系统混音
        SdrNative.flushAudio()
        t.play()
        track = t
        running = true

        thread = Thread({
            val buf = ShortArray(CHUNK_FRAMES * 2)
            while (running) {
                val got = try {
                    SdrNative.readAudio(buf)
                } catch (t2: Throwable) {
                    0
                }
                if (got <= 0) {
                    // 没有数据就等下一轮：这里不能写 0 长度，也不能拿旧数据重复写，
                    // 否则音频会被拉长成慢放
                    Thread.sleep(5)
                    continue
                }
                // 只写真实有效的部分：write 会按 AudioTrack 的缓冲反压，节奏自然对齐
                val written = track?.write(buf, 0, got * 2) ?: -1
                if (written < 0) {
                    Log.w(TAG, "write failed: $written")
                    break
                }
            }
        }, "sdr-audio").apply { start() }

        return true
    }

    fun stop() {
        if (!running && track == null) { return }
        running = false
        thread?.join(500)
        thread = null
        track?.let {
            try {
                it.pause()
                it.flush()
                it.stop()
            } catch (_: Throwable) {
            }
            it.release()
        }
        track = null
        SdrNative.flushAudio()
    }

    /** 静音时把队列清空，重新开始收听不会有旧音频滞后。 */
    fun flush() {
        if (track == null) { return }
        try {
            track?.pause()
            track?.flush()
            track?.play()
            SdrNative.flushAudio()
        } catch (_: Throwable) {
        }
    }

    @Suppress("unused")
    private fun audioManagerHint(): Int = AudioManager.STREAM_MUSIC
}
