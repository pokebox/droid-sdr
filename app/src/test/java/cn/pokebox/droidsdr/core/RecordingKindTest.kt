package cn.pokebox.droidsdr.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 文件名 → 类型 / 列表可见性 / 时长解析的纯 JVM 测试。
 *
 * 这几个判断都是"看起来对但很容易错"的地方：
 *  - 类型判断错 → 列表把 IQ 录音归到音频组，色条也是错的；
 *  - `isRecordingName` 太窄 → 文件明明在目录里却不显示（"移动后文件消失了"就是这一类）；
 *  - WAV 头偏移算错 → 时长显示成 0 或者几十小时。
 */
class RecordingKindTest {

    @Test
    fun iqName_isIq() {
        val name = "iq_101851k_20000k_20261022_233210.wav"
        assertTrue(RecordingFiles.isRecordingName(name))
        assertEquals(Kind.IQ, RecordingFiles.kindOf(name))
    }

    @Test
    fun channelWav_isAudio() {
        val name = "ch1_wav_48k_20261023_150804.wav"
        assertTrue(RecordingFiles.isRecordingName(name))
        assertEquals(Kind.AUDIO, RecordingFiles.kindOf(name))
    }

    @Test
    fun channelOggWithSequence_isAudio() {
        val name = "ch2_ogg_48k_20261023_150804_1.ogg"
        assertTrue(RecordingFiles.isRecordingName(name))
        assertEquals(Kind.AUDIO, RecordingFiles.kindOf(name))
    }

    /** 重名时"改成新名字"就是加序号；加了序号必须仍在模式内，否则文件会从列表里消失。 */
    @Test
    fun sequencedNames_stayVisible() {
        assertTrue(RecordingFiles.isRecordingName("ch1_wav_48k_20261023_150804_2.wav"))
        assertTrue(RecordingFiles.isRecordingName("iq_101851k_20000k_20261022_233210_3.wav"))
    }

    /**
     * 改过名的录制文件必须仍然可见。
     *
     * 这是实测踩到的：用户把 `iq_433500k_4000k_….wav` 在列表里改成
     * `iq_433500k_4000k_解锁Honda.wav`，文件在磁盘上好好的，但白名单要求
     * 整串匹配原始命名格式 → 列表里没有它，用户以为文件被删了。
     * 判据只能是前缀（那是"本应用录的哪一类"的唯一凭据）。
     */
    @Test
    fun renamedFiles_stayVisible() {
        assertTrue(RecordingFiles.isRecordingName("iq_433500k_4000k_解锁Honda.wav"))
        assertTrue(RecordingFiles.isRecordingName("iq_433825k_2000k_3s解锁后备箱.wav"))
        assertTrue(RecordingFiles.isRecordingName("iq_解锁.wav"))
        assertTrue(RecordingFiles.isRecordingName("ch1_我的录音.wav"))
        // SAF 撞名后静默加序号的结果也要可见，否则文件从列表里"消失"
        assertTrue(RecordingFiles.isRecordingName("ch1_wav_48k_20261023_150804 (1).wav"))
    }

    @Test
    fun foreignNames_areNotRecordingNames() {
        assertFalse(RecordingFiles.isRecordingName("foo.wav"))
        assertFalse(RecordingFiles.isRecordingName("iq_101851k_20000k_20261022_233210.json"))
        // 别的应用的音频文件不能被列进来（列表里有删除按钮，误删代价太高）
        assertFalse(RecordingFiles.isRecordingName("recording_2026.mp3"))
        // 前缀必须在开头，不能出现在中间
        assertFalse(RecordingFiles.isRecordingName("my_iq_notes.wav"))
    }

    @Test
    fun sidecarName_replacesExtension() {
        assertEquals(
            "iq_101851k_20000k_20261022_233210.json",
            RecordingFiles.sidecarName("iq_101851k_20000k_20261022_233210.wav")
        )
        assertEquals("ch1_wav_48k_20261023_150804.json", RecordingFiles.sidecarName("ch1_wav_48k_20261023_150804.wav"))
        // 没有扩展名时直接补
        assertEquals("abc.json", RecordingFiles.sidecarName("abc"))
    }

    @Test
    fun wavDuration_readsByteRateAndDataSize() {
        // 2 MS/s、cs16 立体声（IQ 录制的真实参数）：byteRate = 2M * 4 = 8 MB/s
        val head = wavHeader(byteRate = 8_000_000, dataBytes = 1_000_000)
        // 1 MB / 8 MB/s = 0.125 s
        assertEquals(125L, RecordingFiles.wavDurationMsOf(head, head.size + 1_000_000L))

        // 48 kHz 单声道 PCM16：byteRate = 96000
        val audio = wavHeader(byteRate = 96_000, dataBytes = 960_000)
        assertEquals(10_000L, RecordingFiles.wavDurationMsOf(audio, audio.size + 960_000L))
    }

    @Test
    fun wavDuration_returnsNullForNonWav() {
        assertNull(RecordingFiles.wavDurationMsOf(ByteArray(0), 1000L))
        assertNull(RecordingFiles.wavDurationMsOf("OggS....".toByteArray(), 1000L))
        // RIFF 但不是 WAVE 头（比如缺 fmt 块）：宁可不显示时长，也不显示一个错的值
        assertNull(RecordingFiles.wavDurationMsOf(ByteArray(64), 1000L))
    }

    /** 拼一个合法的 WAV 头（44 字节）。 */
    private fun wavHeader(byteRate: Int, dataBytes: Int): ByteArray {
        val b = ByteArray(44)
        fun ascii(at: Int, s: String) = s.forEachIndexed { i, ch -> b[at + i] = ch.code.toByte() }
        fun le32(at: Int, v: Int) {
            b[at] = (v and 0xFF).toByte()
            b[at + 1] = ((v shr 8) and 0xFF).toByte()
            b[at + 2] = ((v shr 16) and 0xFF).toByte()
            b[at + 3] = ((v shr 24) and 0xFF).toByte()
        }
        ascii(0, "RIFF")
        le32(4, 36 + dataBytes)
        ascii(8, "WAVE")
        ascii(12, "fmt ")
        le32(16, 16)                 // fmt 块长度
        b[20] = 1; b[21] = 0         // PCM
        b[22] = 2; b[23] = 0         // 2 声道
        le32(24, 2_000_000)          // sampleRate
        le32(28, byteRate)           // byteRate ← 解析就靠这一格
        b[32] = 4; b[33] = 0         // blockAlign
        b[34] = 16; b[35] = 0        // bits
        ascii(36, "data")
        le32(40, dataBytes)
        return b
    }
}
