package com.rabbitc.hanbao.core.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

/**
 * 语音频谱算法单测（纯 JVM）：FFT 定位单频峰值、频谱柱随音量变化、整段包络分段归一。
 */
class VoiceSpectrumTest {

    /** 生成一段指定频率、幅度的单声道正弦 PCM。 */
    private fun sine(
        freq: Float,
        amp: Int,
        samples: Int,
        rate: Int = 44_100,
        startAt: Int = 0,
    ): ShortArray = ShortArray(samples) { i ->
        (sin(2.0 * PI * freq * (startAt + i) / rate) * amp).toInt().toShort()
    }

    @Test
    fun fft定位单频峰值bin() {
        val n = 1024
        val rate = 16_000
        val freq = 440f
        val wave = sine(freq, 20_000, n, rate)
        val re = FloatArray(n) { wave[it] / 32768f }
        val im = FloatArray(n)
        VoiceSpectrum.fft(re, im)
        var peak = -1
        var peakMag = 0f
        for (k in 1..n / 2) {
            val mag = re[k] * re[k] + im[k] * im[k]
            if (mag > peakMag) {
                peakMag = mag
                peak = k
            }
        }
        assertEquals((freq * n / rate).toInt(), peak)
    }

    @Test
    fun 频谱柱反映音量大小与主频位置() {
        val rate = 44_100
        val n = 2048
        val loud = VoiceSpectrum.spectrumBars(sine(440f, 30_000, n, rate), rate)
        val soft = VoiceSpectrum.spectrumBars(sine(440f, 800, n, rate), rate)
        val silence = VoiceSpectrum.spectrumBars(ShortArray(n), rate)
        assertEquals(VoiceSpectrum.BAR_COUNT, loud.size)
        // 440Hz 落在 100..8000Hz 对数分段的第 4~5 柱附近（512 点 FFT 下相邻两柱可能共用峰值 bin）
        val loudPeak = loud.indices.maxByOrNull { loud[it] } ?: -1
        assertTrue("主频柱位置应在 440Hz 附近: $loudPeak", loudPeak in 4..5)
        assertTrue("大声主频柱应接近满幅: ${loud[loudPeak]}", loud[loudPeak] >= 0.85f)
        // 音量差 30dB 以上，柱高应明显更低
        assertTrue("小声应明显低于大声", loud.maxOrNull()!! - soft.maxOrNull()!! >= 0.25f)
        assertTrue("静音频谱应全为 0", silence.all { it < 1e-4f })
    }

    @Test
    fun 整段包络前弱后强并按最大值归一() {
        val rate = 44_100
        val half = 4096
        val pcm = ShortArray(half * 2)
        // 前半段轻声（800），后半段大声（16000）
        sine(440f, 800, half, rate).copyInto(pcm, 0)
        sine(440f, 16_000, half, rate).copyInto(pcm, half)
        val bars = VoiceSpectrum.envelopeBars(pcm, rate)
        assertEquals(VoiceSpectrum.BAR_COUNT, bars.size)
        assertEquals(1f, bars.maxOrNull()!!, 1e-3f)
        val first = bars.take(4).maxOrNull()!!
        val last = bars.takeLast(4).maxOrNull()!!
        assertTrue("前半段应明显低于后半段", first + 0.25f < last)
        assertTrue("柱值不低于保底", bars.all { it >= VoiceSpectrum.FLOOR_LEVEL - 1e-4f })
    }

    @Test
    fun 实时频谱窗未满输出平线攒满后按64点FFT出柱() {
        val rate = 44_100
        // 窗还没攒满（少于 64×3 个采样）：全 0 平线
        val early = VoiceSpectrum.realtimeBars(sine(440f, 20_000, 100, rate), rate)
        assertTrue("未满窗应全 0", early.all { it == 0f })
        // 攒满后：大声音出高柱，小声音柱明显更低
        val loud = VoiceSpectrum.realtimeBars(sine(440f, 30_000, 2048, rate), rate)
        val soft = VoiceSpectrum.realtimeBars(sine(440f, 1_000, 2048, rate), rate)
        assertEquals(VoiceSpectrum.BAR_COUNT, loud.size)
        assertTrue("大声应有明显柱高", loud.maxOrNull()!! >= 0.8f)
        assertTrue("小声应明显低于大声", loud.maxOrNull()!! - soft.maxOrNull()!! >= 0.2f)
        // 主频落在 100..7349Hz 对数分段的中间偏左位置，不是最边缘
        val peak = loud.indices.maxByOrNull { loud[it] }!!
        assertTrue("主频柱位置应在中间区域: $peak", peak in 2..10)
    }

    @Test
    fun 包络单段FFT上限为512点() {
        assertEquals(512, VoiceSpectrum.MAX_FFT_SIZE)
        // 实时频谱仍固定 64 点，不受包络上限下调影响
        assertEquals(64, VoiceSpectrum.REALTIME_FFT_SIZE)
    }

    @Test
    fun 静音与不足2幂的帧都安全返回() {
        assertEquals(
            VoiceSpectrum.BAR_COUNT,
            VoiceSpectrum.spectrumBars(ShortArray(1500), 44_100).size,
        )
        val bars = VoiceSpectrum.envelopeBars(ShortArray(30), 16_000)
        assertEquals(VoiceSpectrum.BAR_COUNT, bars.size)
        assertTrue(bars.all { kotlin.math.abs(it - VoiceSpectrum.FLOOR_LEVEL) < 1e-4f })
        assertTrue(VoiceSpectrum.spectrumBars(ShortArray(0), 16_000).all { it == 0f })
    }
}
