package org.sdrpp.nativeapp.core

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaMuxer
import android.os.Build
import android.util.Log

/**
 * 本机可用的音频编码器探测。
 *
 * 录 MP3 与 OGG 走系统 MediaCodec（离线环境拿不到 LAME/libvorbis 源码，不能自己编），
 * 所以哪些格式能用**由设备决定**：AOSP 只保证 AAC/Opus/FLAC 编码器，MP3 编码器
 * 只有部分厂商机型带。UI 必须按探测结果禁用没有的格式，而不是选了之后录出空文件。
 */
object AudioEncoders {

    private const val TAG = "AudioEncoders"

    /** 目标格式。 */
    enum class Format(val label: String, val ext: String, val mime: String) {
        WAV("WAV", "wav", ""),                 // 自己写 PCM，不依赖任何编码器
        MP3("MP3", "mp3", "audio/mpeg"),
        OGG("OGG", "ogg", "audio/opus")         // Ogg 容器里的 Opus（Android 的 OGG muxer 只认它）
    }

    /** 探测结果：mime → 是否有编码器。 */
    private val encoderCache = HashMap<String, Boolean>()

    val oggMuxerSupported: Boolean = Build.VERSION.SDK_INT >= 29

    init {
        probe()
    }

    private fun probe() {
        val infos = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        } catch (t: Throwable) {
            Log.w(TAG, "MediaCodecList failed: ${t.message}")
            emptyArray<MediaCodecInfo>()
        }
        for (info in infos) {
            if (!info.isEncoder) continue
            for (t in info.supportedTypes) {
                encoderCache[t.lowercase()] = true
            }
        }
        Log.i(TAG, "encoders: " + encoderCache.keys.sorted().joinToString(","))
        Log.i(TAG, "oggMuxer=${Build.VERSION.SDK_INT} supported=$oggMuxerSupported")
    }

    fun hasEncoder(mime: String): Boolean =
        mime.isNotEmpty() && encoderCache[mime.lowercase()] == true

    /** 该格式在**本机**能不能用。 */
    fun isAvailable(f: Format): Boolean = when (f) {
        Format.WAV -> true
        Format.MP3 -> hasEncoder(f.mime)
        Format.OGG -> oggMuxerSupported && hasEncoder(f.mime)
    }

    /** 给 UI 的说明，格式不可用时显示原因。 */
    fun unavailableReason(f: Format): String = when {
        f == Format.WAV -> ""
        f == Format.MP3 -> "本机没有 MP3 编码器"
        !oggMuxerSupported -> "系统版本低于 Android 10，无 OGG 混流器"
        else -> "本机没有 Opus 编码器"
    }

    @Suppress("unused")
    private fun muxerExists(): Boolean = try {
        MediaMuxer::class.java // 仅用于确认 API 存在
        true
    } catch (t: Throwable) {
        false
    }
}
