package com.rabbitc.hanbao.core.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 在线非流式语音识别的纯 JVM 规则：WAV 头、重采样与 HTTP 错误文案。 */
class OnlineAsrTest {

    /** 按小端序读取 32 位整数，用于核验 RIFF 头字段。 */
    private fun intAt(bytes: ByteArray, offset: Int): Int =
        ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int

    @Test
    fun `wav header writes standard riff pcm16 mono 16k`() {
        val header = WavConverter.wavHeader(3200)
        assertEquals(44, header.size)
        assertEquals("RIFF", String(header, 0, 4, Charsets.US_ASCII))
        assertEquals(36 + 3200, intAt(header, 4))
        assertEquals("WAVE", String(header, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(header, 12, 4, Charsets.US_ASCII))
        assertEquals(16, intAt(header, 16))
        assertEquals(1, ByteBuffer.wrap(header, 20, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt())
        assertEquals(1, ByteBuffer.wrap(header, 22, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt())
        assertEquals(16_000, intAt(header, 24))
        assertEquals(32_000, intAt(header, 28))
        assertEquals(2, ByteBuffer.wrap(header, 32, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt())
        assertEquals(16, ByteBuffer.wrap(header, 34, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt())
        assertEquals("data", String(header, 36, 4, Charsets.US_ASCII))
        assertEquals(3200, intAt(header, 40))
    }

    @Test
    fun `wav header rejects negative pcm size`() {
        try {
            WavConverter.wavHeader(-1)
            org.junit.Assert.fail("负 PCM 字节数应被拒绝")
        } catch (_: IllegalArgumentException) {
            assertTrue(true)
        }
    }

    @Test
    fun `resample mono downsamples 44100 to 16000 with linear interpolation`() {
        val src = ShortArray(441) { (it * 100).toShort() }
        val out = WavConverter.resampleMono(src, 44_100, 16_000)
        assertEquals(160, out.size)
        assertEquals(0, out[0].toInt())
        // 第 2 个输出点对应源位置 2.75625，插值 200 + 0.75625 * 100 ≈ 276。
        assertEquals(276, out[1].toInt())
    }

    @Test
    fun `resample mono keeps same rate and empty input`() {
        val src = shortArrayOf(1, -2, 3)
        assertEquals(src.toList(), WavConverter.resampleMono(src, 16_000, 16_000).toList())
        assertEquals(0, WavConverter.resampleMono(ShortArray(0), 44_100, 16_000).size)
    }

    @Test
    fun `describe http error covers known statuses and hides details`() {
        assertTrue(OnlineAsrRules.describeHttpError(400).contains("格式"))
        assertTrue(OnlineAsrRules.describeHttpError(401).contains("密钥"))
        assertTrue(OnlineAsrRules.describeHttpError(404).contains("语音识别接口"))
        assertTrue(OnlineAsrRules.describeHttpError(413).contains("太长"))
        assertTrue(OnlineAsrRules.describeHttpError(429).contains("正忙"))
        assertTrue(OnlineAsrRules.describeHttpError(503).contains("暂时不可用"))
        assertEquals("语音识别失败，请稍后重试", OnlineAsrRules.describeHttpError(500))
        assertEquals(8L * 1024 * 1024, OnlineAsrRules.MAX_WAV_BYTES)
    }
}
