package com.rabbitc.hanbao.core.voice

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 语音频谱计算（纯 JVM，可在单测里直接验证）。
 *
 * 两条出口共用一套 radix-2 FFT + Hann 窗 + dB 映射：
 * - [spectrumBars]：单帧 PCM → 对数频段柱，供录音时实时频谱（约每 50ms 一帧）；
 * - [envelopeBars]：整段 PCM → 等时间分段的能量柱，供语音气泡的波形条静态展示。
 *
 * 柱值都在 0..1：按满幅正弦（幅度 32768）为 0 dB、[MIN_DB] 以下归零，
 * 所以音量大小天然反映在高度上（说话大声柱高，小声柱低，静音为 0）。
 */
object VoiceSpectrum {

    /** 柱数：气泡与录音弹窗共用一套条数口径。 */
    const val BAR_COUNT = 16

    /** 语音关注频段：低于 100Hz 是环境嗡声，高于 8kHz 基本只有齿音噪声。 */
    const val MIN_FREQ_HZ = 100f
    const val MAX_FREQ_HZ = 8_000f

    /** 最低可见电平：-50 dB 以下按静音处理。 */
    const val MIN_DB = -50f

    /**
     * 单帧 FFT 最大点数（气泡整段包络与通用频谱入口用；实时频谱只用 [REALTIME_FFT_SIZE]）。
     *
     * 包络只取 100Hz..8kHz 幅度均方根当响度，512 点约 86Hz/bin 已足够，
     * 从 2048 降下来每段计算量约 1/4，听感与观感无差别。
     */
    const val MAX_FFT_SIZE = 512

    /** 实时频谱的 FFT 点数：64 点足够看出说话强弱与频段起伏，开销可以忽略。 */
    const val REALTIME_FFT_SIZE = 64

    /** 实时频谱启动窗：录音开始先攒满 300ms 音频，之前输出全 0（平线）。 */
    const val REALTIME_WINDOW_MS = 300

    /** 气泡波形每段的保底高度，静音段也留一小截，不出现整排空白。 */
    const val FLOOR_LEVEL = 0.12f

    // ---- 对外接口 ----

    /**
     * 原地 radix-2 Cooley-Tukey FFT。
     *
     * @param re 实部，长度必须是 2 的幂
     * @param im 虚部，长度与 [re] 相同
     */
    fun fft(re: FloatArray, im: FloatArray) {
        val n = re.size
        require(n == im.size && n > 0 && n and (n - 1) == 0) { "FFT 长度必须是 2 的幂" }
        // 位反转置换
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val angle = -2.0 * PI / len
            val half = len / 2
            // 每级旋转因子按 k 现算，避免递推累积误差
            val wRe = FloatArray(half) { cos(angle * it).toFloat() }
            val wIm = FloatArray(half) { kotlin.math.sin(angle * it).toFloat() }
            var i = 0
            while (i < n) {
                for (k in 0 until half) {
                    val a = i + k
                    val b = a + half
                    val xr = re[b] * wRe[k] - im[b] * wIm[k]
                    val xi = re[b] * wIm[k] + im[b] * wRe[k]
                    val ur = re[a]
                    val ui = im[a]
                    re[a] = ur + xr
                    im[a] = ui + xi
                    re[b] = ur - xr
                    im[b] = ui - xi
                }
                i += len
            }
            len = len shl 1
        }
    }

    /**
     * 单帧 PCM → 对数频段柱（实时频谱用）。
     *
     * 帧不是 2 的幂时只取最后 [MAX_FFT_SIZE] 点里最大的 2 的幂长度；
     * 返回 [bars] 个 0..1 的值，按 [MIN_FREQ_HZ]..[MAX_FREQ_HZ] 对数均分频段，
     * 每个柱取该频段内最大幅度，再按 dB 映射。
     *
     * @param frame 16 位单声道 PCM 采样
     * @param sampleRate 采样率
     * @param bars 柱数
     */
    fun spectrumBars(frame: ShortArray, sampleRate: Int, bars: Int = BAR_COUNT): FloatArray {
        if (bars <= 0) return FloatArray(0)
        if (sampleRate <= 0 || frame.isEmpty()) return FloatArray(bars)
        val n = min(Integer.highestOneBit(frame.size), MAX_FFT_SIZE)
        if (n < 8) return FloatArray(bars)
        val offset = frame.size - n
        val mags = magnitudes(frame, offset, n)
        val high = min(MAX_FREQ_HZ, sampleRate / 2f - 1f).coerceAtLeast(MIN_FREQ_HZ + 1f)
        val ratio = high / MIN_FREQ_HZ
        val out = FloatArray(bars)
        val maxBin = n / 2
        for (i in 0 until bars) {
            val loFreq = MIN_FREQ_HZ * ratio.pow(i.toFloat() / bars)
            val hiFreq = MIN_FREQ_HZ * ratio.pow((i + 1).toFloat() / bars)
            val lo = binOf(loFreq, n, sampleRate).coerceIn(1, maxBin)
            val hi = binOf(hiFreq, n, sampleRate).coerceIn(lo, maxBin)
            var peak = 0f
            for (k in lo..hi) if (mags[k] > peak) peak = mags[k]
            out[i] = dbToUnit(peak)
        }
        return out
    }

    /**
     * 实时频谱柱（录音弹窗用）：64 点 FFT，窗未攒满时返回全 0 的平线。
     *
     * 先把最近 [REALTIME_FFT_SIZE] 点按整数倍抽取降到约 16 kHz（44.1kHz 时每 3 点取均值），
     * 再用 64 点 FFT 覆盖 100Hz..7~8kHz 的语音频段，按对数频段分成 [bars] 根柱。
     * 音频不足 `64 × 抽取倍数` 点（窗还没满）时返回全 0，界面画成完全平的。
     *
     * @param pcm 最近一段单声道 PCM（至少窗内数据；只取末尾需要的采样）
     * @param sampleRate 采样率
     * @param bars 柱数
     */
    fun realtimeBars(pcm: ShortArray, sampleRate: Int, bars: Int = BAR_COUNT): FloatArray {
        if (bars <= 0) return FloatArray(0)
        if (sampleRate <= 0) return FloatArray(bars)
        val decim = (sampleRate / 16_000f).roundToInt().coerceAtLeast(1)
        val need = REALTIME_FFT_SIZE * decim
        if (pcm.size < need) return FloatArray(bars)
        val reduced = ShortArray(REALTIME_FFT_SIZE)
        val base = pcm.size - need
        for (i in 0 until REALTIME_FFT_SIZE) {
            var sum = 0
            for (j in 0 until decim) sum += pcm[base + i * decim + j]
            reduced[i] = (sum / decim).toShort()
        }
        return spectrumBars(reduced, sampleRate / decim, bars)
    }

    /**
     * 整段 PCM → 等时间分段的能量柱（语音气泡波形用）。
     *
     * 每段取段内一段采样做 FFT，把 [MIN_FREQ_HZ]..[MAX_FREQ_HZ] 的幅度均方根
     * 转成 dB 后归一化：最大段为 1，静音段保底 [FLOOR_LEVEL]。
     *
     * @param pcm 16 位单声道 PCM
     * @param sampleRate 采样率
     * @param bars 柱数
     */
    fun envelopeBars(pcm: ShortArray, sampleRate: Int, bars: Int = BAR_COUNT): FloatArray {
        if (bars <= 0) return FloatArray(0)
        if (pcm.isEmpty() || sampleRate <= 0) return FloatArray(bars) { FLOOR_LEVEL }
        val levels = FloatArray(bars)
        val segLen = max(1, pcm.size / bars)
        val window = min(segLen, MAX_FFT_SIZE)
        for (i in 0 until bars) {
            val start = i * segLen
            if (start >= pcm.size) continue
            val len = min(window, pcm.size - start)
            // 段内取一段连续窗口做 FFT；中心优先，避免刚好切在静音头尾
            val offset = start + (segLen - len) / 2
            val n = Integer.highestOneBit(len)
            if (n < 8) continue
            val mags = magnitudes(pcm, offset, n)
            val high = min(MAX_FREQ_HZ, sampleRate / 2f - 1f).coerceAtLeast(MIN_FREQ_HZ + 1f)
            val lo = binOf(MIN_FREQ_HZ, n, sampleRate).coerceIn(1, n / 2)
            val hi = binOf(high, n, sampleRate).coerceIn(lo, n / 2)
            var sum = 0.0
            var count = 0
            for (k in lo..hi) {
                sum += mags[k].toDouble() * mags[k].toDouble()
                count++
            }
            val rms = if (count == 0) 0f else sqrt(sum / count).toFloat()
            levels[i] = dbToUnit(rms)
        }
        val peak = levels.maxOrNull() ?: 0f
        if (peak <= 0.02f) return FloatArray(bars) { FLOOR_LEVEL }
        return FloatArray(bars) { i ->
            FLOOR_LEVEL + (1f - FLOOR_LEVEL) * (levels[i] / peak).coerceIn(0f, 1f)
        }
    }

    // ---- 内部：加窗 FFT 幅度谱与映射 ----

    /**
     * 对 `pcm[offset until offset + n]` 加 Hann 窗做 FFT，返回单边幅度谱（0..n/2）。
     *
     * 幅度按满幅正弦归一：幅度为 32768 的正弦在对应 bin 上约为 1.0。
     */
    private fun magnitudes(pcm: ShortArray, offset: Int, n: Int): FloatArray {
        val re = FloatArray(n)
        val im = FloatArray(n)
        var windowSum = 0f
        val denom = max(1, n - 1)
        for (i in 0 until n) {
            val w = 0.5f * (1f - cos(2f * PI.toFloat() * i / denom))
            windowSum += w
            re[i] = pcm[offset + i] / 32768f * w
        }
        fft(re, im)
        val scale = if (windowSum > 0f) 2f / windowSum else 0f
        val out = FloatArray(n / 2 + 1)
        for (k in 0..n / 2) out[k] = sqrt(re[k] * re[k] + im[k] * im[k]) * scale
        return out
    }

    /** 频率 → FFT bin 下标（四舍五入，至少 1，避开直流）。 */
    private fun binOf(freq: Float, n: Int, sampleRate: Int): Int =
        max(1, (freq * n / sampleRate).roundToInt())

    /** 满幅为 0 dB 的幅度 → 0..1 柱值；[MIN_DB] 以下归零。 */
    private fun dbToUnit(amp: Float): Float {
        if (amp <= 1e-5f) return 0f
        val db = 20f * log10(amp)
        return ((db - MIN_DB) / -MIN_DB).coerceIn(0f, 1f)
    }
}
