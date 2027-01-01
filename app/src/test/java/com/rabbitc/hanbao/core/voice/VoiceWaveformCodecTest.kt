package com.rabbitc.hanbao.core.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 语音波形落库编码：CSV 往返一致，坏数据/柱数不匹配判空让调用方重算。 */
class VoiceWaveformCodecTest {

    @Test
    fun `编码解码往返保留四位小数`() {
        val bars = floatArrayOf(0f, 0.1201f, 0.5f, 0.8333f, 1f)
        val decoded = VoiceWaveformCodec.decode(VoiceWaveformCodec.encode(bars), bars.size)!!
        assertEquals(bars.size, decoded.size)
        bars.indices.forEach { i -> assertEquals(bars[i], decoded[i], 1e-3f) }
    }

    @Test
    fun `柱数不匹配或坏数据返回null`() {
        val raw = VoiceWaveformCodec.encode(FloatArray(VoiceSpectrum.BAR_COUNT) { 0.5f })
        assertNull(VoiceWaveformCodec.decode(raw, VoiceSpectrum.BAR_COUNT + 1))
        assertNull(VoiceWaveformCodec.decode("", VoiceSpectrum.BAR_COUNT))
        assertNull(VoiceWaveformCodec.decode("0.1,abc", 2))
        assertNull(VoiceWaveformCodec.decode(raw, 0))
    }

    @Test
    fun `越界柱值被判定为坏数据`() {
        assertNull(VoiceWaveformCodec.decode("0.1,1.5", 2))
        assertNull(VoiceWaveformCodec.decode("-0.2,0.3", 2))
        assertNull(VoiceWaveformCodec.decode("NaN,0.3", 2))
    }
}
