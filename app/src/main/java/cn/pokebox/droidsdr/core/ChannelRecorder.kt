package cn.pokebox.droidsdr.core

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.util.Log
import cn.pokebox.droidsdr.core.channel.AudioConsumer
import cn.pokebox.droidsdr.core.channel.ChannelHub
import cn.pokebox.droidsdr.core.channel.ChannelSource
import cn.pokebox.droidsdr.core.channel.MixAudioBackend
import cn.pokebox.droidsdr.core.channel.VfoAudioBackend
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 单个通道的音频录制。
 *
 * 数据来源是 native 侧该 VFO 的**录制抽头**（静噪之后、音量与静音之前），
 * 所以：静音只让扬声器闭嘴，录下来的内容不变；静噪是解调级决定，录下来也是静音。
 *
 * 格式：
 *  - WAV：直接写 PCM16，采样率可选（native 侧用多相重采样器转换）。
 *  - OGG：系统 `MediaCodec` 的 Opus 编码器 + `MediaMuxer(MUXER_OUTPUT_OGG)`。
 *    Opus 编码器固定 48k，所以 OGG 只提供 48k。
 *
 * 保存位置：先写 app 私有目录（native 与 WAV 回填都需要真实路径），
 * 停止后若用户选了自定义目录，再复制过去并从暂存删除，见 [RecordStorage]。
 */
class ChannelRecorder(private val ctx: Context) {

    companion object {
        private const val TAG = "ChannelRecorder"
        /** native 侧一次最多给多少帧；20ms@48k = 960，取 4 倍减少调用次数 */
        private const val PULL_FRAMES = 3840
    }

    private var thread: Thread? = null

    @Volatile
    private var running = false

    private var sink: Sink? = null

    /** 通道消费者（挂在电台通道上，由通道的取数线程驱动）。 */
    private var consumer: AudioConsumer? = null
    private var sinkRef: Sink? = null
    private var outRef: File? = null
    private var treeRef: Uri? = null
    private var skipSilenceRef = false
    var file: File? = null
        private set

    /**
     * 最终的落盘位置：自定义目录时是 `content://` URI，否则就是暂存文件路径。
     * 停止后才有值。
     */
    @Volatile
    var location: String? = null
        private set

    /**
     * 自定义目录搬运失败。此时文件仍在 app 私有目录，[location] 指向那里，
     * 界面要把这件事说清楚——否则用户会以为文件已经在 /SDR 下面。
     */
    @Volatile
    var copyFailed: Boolean = false
        private set

    var vfoId: Int = -1
        private set

    /** 是否内录（混音总线），决定取数通道与文件名前缀。 */
    private var isMaster: Boolean = false

    var format: AudioEncoders.Format = AudioEncoders.Format.WAV
        private set

    var sampleRate: Int = 48000
        private set

    var startedAt: Long = 0L
        private set

    /** 正在因为静音而跳过写入（界面用它显示"静默中"）。 */
    @Volatile
    var paused: Boolean = false
        private set

    /** 因静音跳过的帧数，用来在停止后如实说明"这段录音比实际时长短"。 */
    @Volatile
    var skippedFrames: Long = 0L
        private set

    val isRecording: Boolean get() = running

    /** 已写入的帧数（按录制采样率算），UI 用它算时长，比帧计时更稳。 */
    @Volatile
    var framesWritten: Long = 0L
        private set

    fun start(
        vfoId: Int,
        format: AudioEncoders.Format,
        sampleRate: Int,
        bitrate: Int = 64_000,
        /** 用户选的保存目录（SAF 树 URI）；null 表示就存 app 私有目录。 */
        treeUri: Uri? = null,
        /** 单声道（只写左声道）。OGG 走 Opus 立体声，忽略此项。 */
        mono: Boolean = false,
        /** 整块全零时不写入。 */
        skipSilence: Boolean = false,
        /**
         * 内录：录的是所有通道推完之后的最终混音，而不是单个通道。
         * 文件名用 `mix_` 前缀，取数走混音总线抽头。
         */
        master: Boolean = false
    ): Boolean {
        if (running) return false
        if (!AudioEncoders.isAvailable(format)) return false
        if (!SdrNative.available) return false

        val dir = RecordStorage.defaultDir(ctx)
        if (!dir.exists() && !dir.mkdirs()) return false

        // 混音总线固定 48k（没有重采样级），OGG 的 Opus 编码器同样固定 48k
        val outRate = if (master || format == AudioEncoders.Format.OGG) 48000 else sampleRate

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val prefix = if (master) "mix" else "ch$vfoId"
        val stem = "${prefix}_${format.label.lowercase()}_${outRate / 1000}k_$stamp"
        // 同一秒内停掉又开录会撞名，WavSink 会截断文件 —— 加序号避让
        var out = File(dir, "$stem.${format.ext}")
        var n = 1
        while (out.exists()) {
            out = File(dir, "${stem}_$n.${format.ext}")
            n++
        }

        val monoWav = mono && format == AudioEncoders.Format.WAV
        val s = try {
            when (format) {
                AudioEncoders.Format.WAV -> WavSink(out, outRate, monoWav)
                AudioEncoders.Format.OGG -> OggOpusSink(out, 48000, bitrate)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "open sink failed: ${t.message}")
            return false
        }

        sink = s
        file = out
        location = out.absolutePath
        this.vfoId = vfoId
        this.format = format
        this.sampleRate = outRate
        framesWritten = 0
        startedAt = System.currentTimeMillis()

        // 先配 native 抽头（要带重采样率），再挂消费者：反过来的话前几毫秒会丢
        if (!master) {
            SdrNative.vfoSetRecord(vfoId, true, this.sampleRate)
        }
        running = true
        sinkRef = s
        outRef = out
        treeRef = treeUri
        skipSilenceRef = skipSilence
        isMaster = master

        // 录音也只是"通道"上的一个消费者，和 SSTV、扬声器同构
        consumer = object : AudioConsumer {
            override val name = if (master) "rec-mix" else "rec-$vfoId"
            override fun onAudio(pcm: ShortArray, frames: Int) {
                if (!running) return
                if (skipSilenceRef) {
                    if (ChannelAudio.isDigitalSilence(pcm, frames)) {
                        // 整块数字静音：不写。时间轴会因此"压缩"，
                        // 这是该功能的定义，不是 bug——界面要说明。
                        paused = true
                        skippedFrames += frames
                        return
                    }
                }
                paused = false
                try {
                    sinkRef?.write(pcm, frames)
                    framesWritten += frames
                } catch (t: Throwable) {
                    Log.e(TAG, "write failed: ${t.message}")
                    running = false
                }
            }
        }.also { c ->
            val source = if (master) ChannelSource.Mix else ChannelSource.Vfo(vfoId)
            ChannelHub.audio(source) {
                if (master) MixAudioBackend() else VfoAudioBackend(vfoId, ChannelHub.TapId.RECORD)
            }.attach(c)
        }

        Log.i(TAG, "start vfo=$vfoId fmt=$format rate=${this.sampleRate} -> ${out.name}")
        return true
    }

    fun stop() {
        if (!running) return
        running = false
        consumer?.let { c ->
            val source = if (isMaster) ChannelSource.Mix else ChannelSource.Vfo(vfoId)
            ChannelHub.existing(source)?.detach(c)
        }
        consumer = null
        thread?.join(1500)
        thread = null
        if (SdrNative.available && !isMaster) {
            runCatching { SdrNative.vfoSetRecord(vfoId, false, sampleRate) }
        }
        val s = sinkRef
        sinkRef = null
        try {
            s?.close()
        } catch (t: Throwable) {
            Log.e(TAG, "close failed: ${t.message}")
        }
        // 收工：选了自定义目录就搬过去。搬失败也不删暂存，location 仍指向暂存文件
        val out = outRef
        val tree = treeRef
        if (out != null && tree != null) {
            val bytes = out.length()
            val published = RecordStorage.publish(ctx, out, tree)
            if (published != null) {
                location = published.toString()
                RecordIndex.record(ctx, tree, published, out.name, bytes)
            } else {
                copyFailed = true
                Log.w(TAG, "publish failed, kept ${out.absolutePath}")
            }
        }
        sink = null
        Log.i(TAG, "stop vfo=$vfoId frames=$framesWritten")
    }

    // ---------------------------------------------------------------- Sinks

    private interface Sink {
        fun write(pcm: ShortArray, frames: Int)
        fun close()
    }

    /** WAV：44 字节头，停止时回填长度。采样率就是 native 侧转换后的速率。 */
    private class WavSink(
        private val out: File,
        private val rate: Int,
        private val mono: Boolean = false
    ) : Sink {
        private val raf = RandomAccessFile(out, "rw")

        init {
            raf.setLength(0)
            raf.write(header(0))
        }

        override fun write(pcm: ShortArray, frames: Int) {
            if (mono) {
                // 单声道：每帧只取左声道，块对齐与字节率都按 1 声道算
                val bytes = ByteArray(frames * 2)
                var i = 0
                var b = 0
                while (i < frames) {
                    val l = pcm[2 * i].toInt()
                    bytes[b++] = (l and 0xFF).toByte()
                    bytes[b++] = ((l shr 8) and 0xFF).toByte()
                    i++
                }
                raf.write(bytes)
                return
            }
            val bytes = ByteArray(frames * 4)
            var i = 0
            var b = 0
            while (i < frames) {
                val l = pcm[2 * i].toInt()
                val r = pcm[2 * i + 1].toInt()
                bytes[b++] = (l and 0xFF).toByte()
                bytes[b++] = ((l shr 8) and 0xFF).toByte()
                bytes[b++] = (r and 0xFF).toByte()
                bytes[b++] = ((r shr 8) and 0xFF).toByte()
                i++
            }
            raf.write(bytes)
        }

        override fun close() {
            val dataBytes = raf.length() - 44
            raf.seek(0)
            raf.write(header(dataBytes))
            raf.close()
        }

        // 头字段的真实来源是 ChannelAudio.wavHeader（有单测：声道数/字节率/块对齐）
        private fun header(dataBytes: Long): ByteArray =
            ChannelAudio.wavHeader(rate, if (mono) 1 else 2, dataBytes)
    }

    /**
     * OGG（Ogg Opus）。
     *
     * 用系统 MediaCodec 的 Opus 编码器 + MediaMuxer 的 OGG 输出。
     * Opus 的输入固定 48 kHz，所以这个格式不接受其它采样率。
     */
    private class OggOpusSink(
        private val out: File,
        private val rate: Int,
        private val bitrate: Int
    ) : Sink {

        private val codec: MediaCodec
        private val muxer: MediaMuxer
        private var track = -1
        private var muxerStarted = false

        init {
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, rate, 2).apply {
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG)
        }

        override fun write(pcm: ShortArray, frames: Int) {
            val bytes = ByteArray(frames * 4)
            var i = 0
            var b = 0
            while (i < frames) {
                val l = pcm[2 * i].toInt()
                val r = pcm[2 * i + 1].toInt()
                bytes[b++] = (l and 0xFF).toByte()
                bytes[b++] = ((l shr 8) and 0xFF).toByte()
                bytes[b++] = (r and 0xFF).toByte()
                bytes[b++] = ((r shr 8) and 0xFF).toByte()
                i++
            }

            var offset = 0
            val info = MediaCodec.BufferInfo()
            while (offset < bytes.size) {
                val inIdx = codec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val ib = codec.getInputBuffer(inIdx)!!
                    ib.clear()
                    val n = minOf(ib.remaining(), bytes.size - offset)
                    ib.put(bytes, offset, n)
                    codec.queueInputBuffer(inIdx, 0, n, offset * 1_000_000L / (rate * 4), 0)
                    offset += n
                }
                drain(info)
            }
        }

        private fun drain(info: MediaCodec.BufferInfo) {
            while (true) {
                val outIdx = codec.dequeueOutputBuffer(info, 0)
                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        track = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    outIdx >= 0 -> {
                        val ob = codec.getOutputBuffer(outIdx)!!
                        if (info.size > 0 && muxerStarted &&
                            (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            ob.position(info.offset)
                            ob.limit(info.offset + info.size)
                            muxer.writeSampleData(track, ob, info)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                    }
                }
            }
        }

        override fun close() {
            try {
                // 送一个 EOS 把编码器里的尾巴冲出来
                val inIdx = codec.dequeueInputBuffer(100_000)
                if (inIdx >= 0) {
                    codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                }
                val info = MediaCodec.BufferInfo()
                val deadline = System.currentTimeMillis() + 500
                while (System.currentTimeMillis() < deadline) {
                    drain(info)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                }
            } catch (_: Throwable) {
            }
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { if (muxerStarted) muxer.stop() }
            runCatching { muxer.release() }
        }
    }
}
