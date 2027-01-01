package com.rabbitc.hanbao.core.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** 本地合成音频首尾静音裁剪回归。 */
class KokoroSpeechOutputTest {

    @Test
    fun `trimSilence removes leading and trailing silence with pad`() {
        val samples = floatArrayOf(0f, 0f, 0f, 0.1f, 0.2f, 0f, 0f, 0f)
        // 采样率 1000、留 1ms 过渡：首尾各保留 1 个静音采样
        val trimmed = trimSilence(samples, sampleRate = 1000, threshold = 0.004f, padMs = 1)
        assertArrayEquals(floatArrayOf(0f, 0.1f, 0.2f, 0f), trimmed, 0f)
    }

    @Test
    fun `trimSilence returns empty for all silence`() {
        val trimmed = trimSilence(FloatArray(20), sampleRate = 24_000)
        assertEquals(0, trimmed.size)
    }

    @Test
    fun `trimSilence keeps audio without silence untouched`() {
        val samples = floatArrayOf(0.1f, -0.2f, 0.3f)
        val trimmed = trimSilence(samples, sampleRate = 24_000)
        assertArrayEquals(samples, trimmed, 0f)
    }

    @Test
    fun `trimSilence trims low level noise below default threshold`() {
        val samples = floatArrayOf(0.006f, -0.008f, 0.12f, -0.1f, 0.009f, 0.002f)
        val trimmed = trimSilence(samples, sampleRate = 1000, padMs = 0)
        assertArrayEquals(floatArrayOf(0.12f, -0.1f), trimmed, 0f)
    }
}
