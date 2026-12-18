package cn.pokebox.droidsdr.core

import cn.pokebox.droidsdr.core.i18n.tr

import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.util.Log

/**
 * 本机可用的音频编码器探测。
 *
 * 录制只提供两种格式：
 *  - **WAV**：自己写 PCM16，不依赖任何编码器；
 *  - **OGG**：系统 Opus 编码器 + `MediaMuxer` 的 OGG 输出（需要 Android 10+）。
 *
 * 没有 MP3：AOSP 从来不打包 MP3 编码器（LAME 之类要自己引入，离线环境拿不到源码），
 * 与其摆一个选了之后录不出东西的选项，不如不列出来。
 *
 * OGG 能不能用**由设备决定**，所以启动时探一次编码器列表，
 * UI 按探测结果禁用，而不是让用户选了之后录出空文件。
 */
object AudioEncoders {

    private const val TAG = "AudioEncoders"

    /** Opus 的 mime，MediaCodec 里的写法是 `audio/opus`。 */
    private const val OPUS_MIME = "audio/opus"

    /** 目标格式。 */
    enum class Format(val label: String, val ext: String) {
        WAV("WAV", "wav"),      // 自己写 PCM，不依赖任何编码器
        OGG("OGG", "ogg")       // Ogg 容器里的 Opus（Android 的 OGG muxer 只认它）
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

    private fun hasEncoder(mime: String): Boolean =
        mime.isNotEmpty() && encoderCache[mime.lowercase()] == true

    /** 该格式在**本机**能不能用。 */
    fun isAvailable(f: Format): Boolean = when (f) {
        Format.WAV -> true
        Format.OGG -> oggMuxerSupported && hasEncoder(OPUS_MIME)
    }

    /** 给 UI 的说明，格式不可用时显示原因。 */
    fun unavailableReason(f: Format): String = when {
        f == Format.WAV -> ""
        !oggMuxerSupported -> tr("系统版本低于 Android 10，无 OGG 混流器")
        else -> tr("本机没有 Opus 编码器")
    }
}
