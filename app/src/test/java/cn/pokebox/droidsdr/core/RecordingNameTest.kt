package cn.pokebox.droidsdr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 文件名兜底解析。
 *
 * 这条路径存在的意义：自定义目录里的 IQ 文件经常没有同名 `.json`
 * （早期版本 publish 只搬主体文件），如果只认 sidecar，用户会看到
 * "查不到录制频率"而且重命名也救不回来。
 */
class RecordingNameTest {

    @Test
    fun parsesFrequencyFromRecordedName() {
        // IQ 录制的真实命名：iq_<中心频率>k_<采样率>k_<时间>.wav
        assertEquals(103_400_000L, RecordingFiles.freqFromName("iq_103400k_16000k_20261028_120000.wav"))
        assertEquals(96_100_000L, RecordingFiles.freqFromName("iq_96100k_20000k_20261027_090000.wav"))
    }

    /** 大写的扩展名/前缀不该影响判断（列表里两类都有）。 */
    @Test
    fun ignoresCaseOfExtension() {
        assertEquals(433_920_000L, RecordingFiles.freqFromName("iq_433920k_20000k_20261028.WAV"))
    }

    /** 通道录音（ch1_wav_…）名字里没有频率，返回 null 由调用方走别的路。 */
    @Test
    fun returnsNullForChannelRecordings() {
        assertNull(RecordingFiles.freqFromName("ch1_wav_48k_20261028_120000.wav"))
    }

    /** 用户改成任意名字后解析不出来，报错文案要能让用户知道该改回什么形状。 */
    @Test
    fun returnsNullForRenamedFile() {
        assertNull(RecordingFiles.freqFromName("我的录音.wav"))
        assertNull(RecordingFiles.freqFromName("iq_abc_16000k_20261028.wav"))
    }

    /** sidecar 命名规则独立于主文件扩展名大小写。 */
    @Test
    fun sidecarNameReplacesExtension() {
        assertEquals("iq_103400k_16000k_20261028_120000.json",
            RecordingFiles.sidecarName("iq_103400k_16000k_20261028_120000.wav"))
    }
}
