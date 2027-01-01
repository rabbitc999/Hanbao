package com.rabbitc.hanbao.core.voice

import java.util.Locale

/**
 * 语音气泡波形柱的落库编码（纯 JVM）。
 *
 * 波形柱是 0..1 的浮点数组，按 CSV 存进 `voice_waveforms.data`：
 * 体积小（16 个数约 100 字符）、无 JSON 依赖、读坏了直接判 null 重算。
 */
object VoiceWaveformCodec {

    /**
     * 编码：柱值保留 4 位小数，逗号分隔。
     *
     * @param bars 柱值数组（0..1）
     */
    fun encode(bars: FloatArray): String =
        bars.joinToString(",") { String.format(Locale.ROOT, "%.4f", it.coerceIn(0f, 1f)) }

    /**
     * 解码：柱数必须与 [count] 一致，每项须是 0..1 的合法数字，否则返回 null 让调用方重算。
     *
     * @param raw 落库字符串
     * @param count 期望柱数（与 [VoiceSpectrum.BAR_COUNT] 对齐）
     */
    fun decode(raw: String?, count: Int): FloatArray? {
        if (raw.isNullOrBlank() || count <= 0) return null
        val parts = raw.split(",")
        if (parts.size != count) return null
        val out = FloatArray(count)
        for (i in 0 until count) {
            val v = parts[i].trim().toFloatOrNull() ?: return null
            if (v.isNaN() || v < 0f || v > 1f) return null
            out[i] = v
        }
        return out
    }
}
