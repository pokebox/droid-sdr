package cn.pokebox.droidsdr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 通道录音的纯 JVM 测试：WAV 头字段 + 静音判定。
 *
 * 这两处错了都听不出来：头字段不一致时播放器照样能放（只是时长显示错一倍），
 * 静音判定放宽一点会把语音开头切掉。所以用断言钉死，而不是上机听。
 */
class ChannelAudioTest {

    private fun parse(h: ByteArray): Map<String, Int> {
        val bb = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        val riff = ByteArray(4).also { bb.get(it) }
        assertEquals("RIFF", String(riff))
        bb.int                                    // riff size
        bb.position(20)
        val fmt = bb.short.toInt()                // 1 = PCM
        val ch = bb.short.toInt()
        val rate = bb.int
        val byteRate = bb.int
        val blockAlign = bb.short.toInt()
        val bits = bb.short.toInt()
        return mapOf(
            "fmt" to fmt, "ch" to ch, "rate" to rate,
            "byteRate" to byteRate, "blockAlign" to blockAlign, "bits" to bits
        )
    }

    @Test
    fun stereoHeader_isPcm16WithFourByteFrames() {
        val f = parse(ChannelAudio.wavHeader(48_000, 2, 1_000))
        assertEquals(1, f["fmt"])
        assertEquals(2, f["ch"])
        assertEquals(48_000, f["rate"])
        assertEquals(48_000 * 4, f["byteRate"])
        assertEquals(4, f["blockAlign"])
        assertEquals(16, f["bits"])
    }

    /**
     * 单声道的三个派生字段必须一起变：只改 channels 而忘了 byteRate/blockAlign，
     * 播放器会把时长算错一倍（听起来"录音比实际短了一半"），但不会报错。
     */
    @Test
    fun monoHeader_halvesByteRateAndBlockAlign() {
        val f = parse(ChannelAudio.wavHeader(48_000, 1, 1_000))
        assertEquals(1, f["ch"])
        assertEquals(48_000 * 2, f["byteRate"])
        assertEquals(2, f["blockAlign"])
        assertEquals(16, f["bits"])
    }

    @Test
    fun header_recordsDataSizeInBothPlaces() {
        val h = ChannelAudio.wavHeader(16_000, 1, 12_345)
        val bb = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + 12_345, bb.getInt(4))
        assertEquals(12_345, bb.getInt(40))
        assertEquals(44, h.size)
    }

    /** 采样率也要参与 byteRate：24k 单声道 = 48000 B/s。 */
    @Test
    fun header_byteRateFollowsSampleRate() {
        val f = parse(ChannelAudio.wavHeader(24_000, 1, 0))
        assertEquals(48_000, f["byteRate"])
    }

    @Test
    fun silence_allZeroBlockIsSilent() {
        val pcm = ShortArray(960 * 2)
        assertTrue(ChannelAudio.isDigitalSilence(pcm, 960))
    }

    /** 只要有一个样本非零就不是静音——阈值放宽会把弱信号的尾巴切掉。 */
    @Test
    fun silence_singleNonZeroSampleBreaksIt() {
        val pcm = ShortArray(960 * 2)
        pcm[1919] = 1
        assertFalse(ChannelAudio.isDigitalSilence(pcm, 960))
    }

    /** 只判前 frames*2 个样本，缓冲区尾部的旧数据不能影响判定。 */
    @Test
    fun silence_onlyLooksAtRequestedFrames() {
        val pcm = ShortArray(960 * 2)
        pcm[960 * 2 - 1] = 1234      // 属于本块 → 不算静音
        assertFalse(ChannelAudio.isDigitalSilence(pcm, 960))

        val pcm2 = ShortArray(960 * 2)
        pcm2[960 * 2 - 1] = 1234
        // 只看前 100 帧时，尾部那个样本不在范围内
        assertTrue(ChannelAudio.isDigitalSilence(pcm2, 100))
    }
}
