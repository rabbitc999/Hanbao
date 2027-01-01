package com.rabbitc.hanbao.core.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

/** 本地 SenseVoice 识别的输入转换与下载进度口径。 */
class SenseVoiceTranscriberTest {

    // ---- PCM 转浮点采样 ----
    /** 拼一个小端 16 位 PCM 字节流，入参是各采样值。 */
    private fun pcm16(vararg samples: Int): ByteArray {
        val out = ByteArray(samples.size * 2)
        samples.forEachIndexed { i, value ->
            out[i * 2] = (value and 0xFF).toByte()
            out[i * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        return out
    }

    @Test
    fun `pcm16 mono converts to normalized float samples`() {
        val out = pcm16ToFloatMono(pcm16(0, 16_384, -16_384, 32_767), channelCount = 1)
        assertEquals(4, out.size)
        assertEquals(0f, out[0], 0f)
        assertEquals(0.5f, out[1], 0f)
        assertEquals(-0.5f, out[2], 0f)
        assertEquals(32_767 / 32_768f, out[3], 0f)
    }

    @Test
    fun `pcm16 stereo mixes channels by frame average`() {
        val out = pcm16ToFloatMono(pcm16(10_000, 20_000, -10_000, -20_000), channelCount = 2)
        assertEquals(2, out.size)
        assertTrue(abs(out[0] - 15_000 / 32_768f) < 1e-6f)
        assertTrue(abs(out[1] - (-15_000) / 32_768f) < 1e-6f)
    }

    @Test
    fun `pcm16 ignores trailing partial frame`() {
        // 5 个字节只够 2 个完整单声道采样，最后 1 个字节丢弃
        val out = pcm16ToFloatMono(byteArrayOf(0, 0, 0, 64, 7), channelCount = 1)
        assertEquals(2, out.size)
        assertEquals(0f, out[0], 0f)
        assertEquals(0.5f, out[1], 0f)
        assertEquals(0, pcm16ToFloatMono(ByteArray(0), channelCount = 1).size)
    }

    // ---- WAV 读取 ----
    @Test
    fun `read wav samples keeps sample rate and pcm values`() {
        val pcmBytes = pcm16(0, 16_384, -16_384)
        val file = File.createTempFile("sensevoice_", ".wav")
        try {
            file.writeBytes(WavConverter.wavHeader(pcmBytes.size, 8_000) + pcmBytes)
            val (samples, sampleRate) = readWavSamples(file)
            assertEquals(8_000, sampleRate)
            assertEquals(3, samples.size)
            assertEquals(0f, samples[0], 0f)
            assertEquals(0.5f, samples[1], 0f)
            assertEquals(-0.5f, samples[2], 0f)
        } finally {
            file.delete()
        }
    }

    @Test
    fun `read wav samples rejects non wav file`() {
        val file = File.createTempFile("sensevoice_bad_", ".wav")
        try {
            file.writeBytes("not a wav file".toByteArray())
            val error = assertThrows(OnlineTranscriber.TranscribeException::class.java) {
                readWavSamples(file)
            }
            assertEquals(400, error.status)
        } finally {
            file.delete()
        }
    }

    // ---- 下载进度 ----
    @Test
    fun `downloading percent rounds and clamps`() {
        assertEquals(0, LocalAsrState.Downloading(0, 1_000).percent)
        assertEquals(33, LocalAsrState.Downloading(1, 3).percent)
        assertEquals(100, LocalAsrState.Downloading(1_000, 1_000).percent)
        assertEquals(100, LocalAsrState.Downloading(2_000, 1_000).percent)
        assertEquals(0, LocalAsrState.Downloading(500, 0).percent)
    }
}
