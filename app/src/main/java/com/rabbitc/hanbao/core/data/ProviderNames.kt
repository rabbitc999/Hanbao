package com.rabbitc.hanbao.core.data

/**
 * 伙伴能力名称互斥规则：所有已保存服务的名称不能重复。
 *
 * 与已有名称重复时在原名后追加从 2 开始的最小可用数字（DeepSeek → DeepSeek2 → DeepSeek3），
 * 比较时忽略首尾空白与大小写；纯函数，供编辑页退出保存时调用，便于单测。
 */
object ProviderNames {

    /**
     * 生成不与 [taken] 冲突的名称。
     *
     * @param wanted 想要显示的名称（空名原样返回）
     * @param taken 其它已保存服务的名称
     * @return 不重名的名称
     */
    fun unique(wanted: String, taken: Collection<String>): String {
        val base = wanted.trim()
        if (base.isEmpty()) return base
        val used = taken.map { it.trim().lowercase() }.toSet()
        if (base.lowercase() !in used) return base
        var suffix = 2
        while ("${base.lowercase()}$suffix" in used) suffix++
        return "$base$suffix"
    }
}
