package com.rabbitc.hanbao.core.companion

/**
 * 人格滑块归一化层。
 *
 * 只有服从倾向一个滑块；读取档案时按 `max(y - x, 0)` 把支配与服从合并成单值，
 * 编辑器、prompt、情绪画像都只看到合并后的结果。
 */
object PersonalitySliders {

    // ---- 滑块键名 ----
    const val OBEDIENCE = "服从倾向"
    const val DOMINANCE = "支配倾向"
    const val LEGACY_CONTROL = "掌控感"

    // ---- 支配与服从合并 ----
    /**
     * 归一化处理。
     * @param raw 原始输入
     * @param Int>) 输入参数 Int>)
     */
    fun normalize(raw: Map<String, Int>): Map<String, Int> {
        if (DOMINANCE !in raw) return raw
        val dominance = (raw[DOMINANCE] ?: 0).coerceIn(0, 100)
        val obedience = (raw[OBEDIENCE] ?: 0).coerceIn(0, 100)
        return raw.filterKeys { it != DOMINANCE } +
            (OBEDIENCE to maxOf(obedience - dominance, 0))
    }
}
