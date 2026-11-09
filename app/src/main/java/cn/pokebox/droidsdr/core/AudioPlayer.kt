package cn.pokebox.droidsdr.core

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

    /** 只有“标志位为真且线程真的还活着”才算在跑。 */
    val isRunning: Boolean get() = running && thread?.isAlive == true

    fun start(): Boolean {
        if (isRunning) { return true }
        // 线程可能因 AudioTrack.write 返回错误或路由重建而退出，但 running 仍停在 true。
        // 先把残留的 track/thread 收干净，再重建；否则 start() 会误判“已经在跑”，
        // 表现就是设备仍在接收、界面电平也在动，却永久没有声音。
        if (running || track != null || thread != null) { stop() }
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

        Log.i(TAG, "start: sr=$sr minBuf=$minBuf")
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

        Log.i(TAG, "AudioTrack playing")
        thread = Thread({
            // native 每 2ms 只产出几十帧（解调链的块很小），直接一首一首写会让
            // AudioTrack 几乎持续处于欠载状态（表现为轻微断续/爆音）。
            // 这里先攒满一个 20ms 的整块再写，写出去的是均匀的块。
            val chunk = ShortArray(CHUNK_FRAMES * 2)
            val tmp = ShortArray(CHUNK_FRAMES * 2)
            var acc = 0
            var totalFrames = 0L
            var emptyReads = 0
            var lastReport = System.currentTimeMillis()
            // 正常的"这一瞬间没数据"不算异常（native 按块产出），只有持续断流才值得报警，
            // 否则每 0.6s 一条 W 会把 logcat 里真正有用的东西刷掉
            var lastAudioAt = System.currentTimeMillis()
            var lastStarveWarn = 0L

            while (running) {
                val got = try {
                    SdrNative.readAudio(tmp)
                } catch (t2: Throwable) {
                    0
                }
                if (got <= 0) {
                    emptyReads++
                    val t = System.currentTimeMillis()
                    val starvedMs = t - lastAudioAt
                    if (starvedMs > 2000 && t - lastStarveWarn > 5000) {
                        lastStarveWarn = t
                        Log.w(TAG, "no audio for ${starvedMs}ms (frames=$totalFrames, idlePolls=$emptyReads)")
                    }
                    Thread.sleep(3)
                    continue
                }
                lastAudioAt = System.currentTimeMillis()
                // 每 5 秒报一次 AudioTrack 自己的欠载计数：这是"有没有爆音/断续"的唯一可信指标
                val now = System.currentTimeMillis()
                if (now - lastReport > 5000) {
                    lastReport = now
                    val ur = try {
                        if (android.os.Build.VERSION.SDK_INT >= 24) track?.underrunCount ?: -1 else -1
                    } catch (t3: Throwable) {
                        -1
                    }
                    Log.i(TAG, "audio: frames=$totalFrames trackUnderrun=$ur idlePolls=$emptyReads")
                }
                var copied = 0
                while (copied < got) {
                    val n = minOf(got - copied, CHUNK_FRAMES - acc)
                    System.arraycopy(tmp, copied * 2, chunk, acc * 2, n * 2)
                    acc += n
                    copied += n
                    if (acc == CHUNK_FRAMES) {
                        val written = try {
                            track?.write(chunk, 0, chunk.size) ?: -1
                        } catch (e: Throwable) {
                            Log.w(TAG, "write threw: ${e.message}")
                            -1
                        }
                        if (written < 0) {
                            Log.w(TAG, "write failed: $written")
                            // 让 isRunning 立刻变假，控制器下一拍会重建 AudioTrack；
                            // 只退出线程而不清标志，会得到“永远没声但看起来一切正常”。
                            running = false
                            return@Thread
                        }
                        acc = 0
                        totalFrames += CHUNK_FRAMES
                    }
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
