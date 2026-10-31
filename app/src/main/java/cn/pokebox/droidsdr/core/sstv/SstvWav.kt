package cn.pokebox.droidsdr.core.sstv

import cn.pokebox.droidsdr.core.ChannelAudio
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * SSTV 音频的 WAV 读写。
 *
 * 存在的理由是**互操作测试**：手机上的 SSTV App 能把图像存成 WAV，
 * 这边能直接读进来解码；这边也能导出 WAV 让对方的 App 去解。
 * 不经过电台、不经过声卡，一次就能判断编解码到底哪一侧错了。
 *
 * 写：48 kHz（或工程设定的采样率）单声道 16 bit，头 44 字节，长度停止时回填。
 * 读：RIFF/PCM 8/16/24/32 bit 与 IEEE float 32，单/双声道统一混成单声道。
 */
object SstvWav {

    class Audio(val samples: FloatArray, val rate: Int)

    /** 流式写：Scottie DX 一幅 4 分半、20 MB，不适合先攒在内存里再落盘。 */
    class Writer(private val file: File, private val rate: Int) {

        private val raf = RandomAccessFile(file, "rw")
        private var frames = 0L
        private var closed = false

        init {
            raf.setLength(0)
            raf.write(ChannelAudio.wavHeader(rate, 1, 0))
        }

        fun write(buf: FloatArray, count: Int) {
            if (closed || count <= 0) return
            val bytes = ByteArray(count * 2)
            var b = 0
            for (i in 0 until count) {
                val v = (buf[i] * 32767f).toInt().coerceIn(-32768, 32767)
                bytes[b++] = (v and 0xFF).toByte()
                bytes[b++] = ((v shr 8) and 0xFF).toByte()
            }
            raf.write(bytes)
            frames += count
        }

        fun close() {
            if (closed) return
            closed = true
            runCatching {
                raf.seek(0)
                raf.write(ChannelAudio.wavHeader(rate, 1, frames * 2))
            }
            runCatching { raf.close() }
        }
    }

    fun write(file: File, samples: FloatArray, rate: Int) {
        val w = Writer(file, rate)
        try {
            w.write(samples, samples.size)
        } finally {
            w.close()
        }
    }

    /** 读成 48k 单声道（调用方按需再降采样，解码器本身支持任意 ≥16k 的速率）。 */
    fun read(file: File): Audio? = runCatching {
        val raf = RandomAccessFile(file, "r")
        try {
            val len = raf.length().toInt()
            if (len < 44) return null
            val head = ByteArray(min(len, 4096))
            raf.readFully(head)
            if (String(head, 0, 4) != "RIFF" || String(head, 8, 4) != "WAVE") return null

            var p = 12
            var fmtChannels = 1
            var fmtRate = 48000
            var fmtBits = 16
            var fmtFloat = false
            var dataOff = -1
            var dataLen = 0
            while (p + 8 <= head.size) {
                val id = String(head, p, 4)
                val size = ByteBuffer.wrap(head, p + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
                if (id == "fmt ") {
                    val bb = ByteBuffer.wrap(head, p + 8, min(size, head.size - p - 8))
                        .order(ByteOrder.LITTLE_ENDIAN)
                    val tag = bb.short.toInt()
                    fmtChannels = bb.short.toInt()
                    fmtRate = bb.int
                    bb.int // byteRate
                    bb.short // blockAlign
                    fmtBits = bb.short.toInt()
                    fmtFloat = tag == 3
                } else if (id == "data") {
                    dataOff = p + 8
                    dataLen = min(size, len - dataOff)
                    break
                }
                p += 8 + size + (size and 1)
            }
            if (dataOff < 0 || dataLen <= 0) return null

            raf.seek(dataOff.toLong())
            val raw = ByteArray(dataLen)
            raf.readFully(raw)
            val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            val bytesPer = fmtBits / 8
            val frames = dataLen / (bytesPer * fmtChannels).coerceAtLeast(1)
            val out = FloatArray(frames)
            for (i in 0 until frames) {
                var acc = 0f
                for (c in 0 until fmtChannels) {
                    acc += when {
                        fmtFloat && fmtBits == 32 -> bb.float
                        fmtBits == 16 -> bb.short / 32768f
                        fmtBits == 8 -> ((bb.get().toInt() and 0xFF) - 128) / 128f
                        fmtBits == 24 -> {
                            val b0 = bb.get().toInt() and 0xFF
                            val b1 = bb.get().toInt() and 0xFF
                            val b2 = bb.get().toInt()
                            ((b0 or (b1 shl 8) or (b2 shl 16)) shl 8 shr 8) / 8388608f
                        }
                        fmtBits == 32 -> bb.int / 2147483648f
                        else -> 0f
                    }
                }
                out[i] = acc / fmtChannels
            }
            Audio(out, fmtRate)
        } finally {
            runCatching { raf.close() }
        }
    }.getOrNull()
}
