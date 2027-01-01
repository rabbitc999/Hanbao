package com.rabbitc.hanbao.core.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WAV 头容错解析：覆盖在线合成常见的流式长度占位情况。 */
class WavPcmDecoderTest {

    /** 拼一个最小 PCM16 WAV；riffSize / dataSize 可传占位值模拟流式返回。 */
    private fun wav(
        riffSize: Int = 36 + 8,
        dataSize: Int = 8,
        format: Int = 1,
        channels: Int = 1,
        sampleRate: Int = 24_000,
        pcm: ByteArray = byteArrayOf(1, 0, 2, 0, 3, 0, 4, 0),
    ): ByteArray {
        val out = ByteArray(44 + pcm.size)
        fun str(offset: Int, value: String) {
            value.forEachIndexed { i, c -> out[offset + i] = c.code.toByte() }
        }
        fun int(offset: Int, value: Int) {
            out[offset] = (value and 0xFF).toByte()
            out[offset + 1] = ((value shr 8) and 0xFF).toByte()
            out[offset + 2] = ((value shr 16) and 0xFF).toByte()
            out[offset + 3] = ((value shr 24) and 0xFF).toByte()
        }
        fun short(offset: Int, value: Int) {
            out[offset] = (value and 0xFF).toByte()
            out[offset + 1] = ((value shr 8) and 0xFF).toByte()
        }
        str(0, "RIFF")
        int(4, riffSize)
        str(8, "WAVE")
        str(12, "fmt ")
        int(16, 16)
        short(20, format)
        short(22, channels)
        int(24, sampleRate)
        int(28, sampleRate * channels * 2)
        short(32, channels * 2)
        short(34, 16)
        str(36, "data")
        int(40, dataSize)
        System.arraycopy(pcm, 0, out, 44, pcm.size)
        return out
    }

    @Test
    fun `decode standard pcm16 wav`() {
        val pcm = WavPcmDecoder.decode(wav())
        assertEquals(24_000, pcm?.sampleRate)
        assertEquals(1, pcm?.channelCount)
        assertTrue(byteArrayOf(1, 0, 2, 0, 3, 0, 4, 0).contentEquals(pcm!!.pcm))
    }

    @Test
    fun `decode streaming wav with placeholder sizes using actual bytes`() {
        val pcmBytes = ByteArray(100) { it.toByte() }
        val raw = wav(riffSize = 0x7FFFFFFF, dataSize = 0x7FFFFFFF, pcm = pcmBytes)
        val decoded = WavPcmDecoder.decode(raw)
        assertEquals(100, decoded?.pcm?.size)
        assertTrue(pcmBytes.contentEquals(decoded!!.pcm))
    }

    @Test
    fun `reject non pcm or truncated wav`() {
        assertNull(WavPcmDecoder.decode(wav(format = 3)))
        assertNull(WavPcmDecoder.decode(wav(channels = 8)))
        assertNull(WavPcmDecoder.decode("not a wav at all".toByteArray()))
    }
}
