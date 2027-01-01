package com.rabbitc.hanbao.core.summary

import java.util.Locale
import kotlin.math.ln

/**
 * 摘要的字符级信息熵。
 *
 * 只看文字 / 数字，忽略空白和标点，避免句号逗号把熵算高。
 * 单位是 bit/字：越高说明用字越分散、信息密度越高；越低说明重复用词越多。
 */
object SummaryEntropy {

    // ---- 统计结果 ----
    /** 摘要的信息熵统计结果。 */
    data class Stats(
        val bitsPerChar: Double,
        val unique: Int,
        val total: Int,
    )

    // ---- 熵计算 ----
    // 只统计字母与数字，按字符频次计算香农熵；无有效字符时返回全零，避免除零。
    /**
     * 构造实例。
     * @param text 文本
     */
    fun of(text: String): Stats {
        val chars = text.filter { it.isLetterOrDigit() }
        if (chars.isEmpty()) return Stats(0.0, 0, 0)

        val counts = HashMap<Char, Int>(chars.length)
        chars.forEach { counts[it] = (counts[it] ?: 0) + 1 }

        val total = chars.length.toDouble()
        val entropy = counts.values.sumOf { count ->
            val p = count / total
            -p * (ln(p) / ln(2.0))
        }
        return Stats(entropy.coerceAtLeast(0.0), counts.size, chars.length)
    }

    // ---- 展示标签 ----
    // 固定用 Locale.US 输出小数点，避免系统区域设置把点号换成逗号影响比对。
    /**
     * 生成标签。
     * @param stats 输入参数 stats
     */
    fun label(stats: Stats): String = String.format(
        Locale.US,
        "信息熵 %.2f bit/字 · 不同字 %d / %d",
        stats.bitsPerChar,
        stats.unique,
        stats.total,
    )
}
