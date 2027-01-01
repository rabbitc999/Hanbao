package com.rabbitc.hanbao.core.mood

/**
 * 模型在回复末尾声明的一次情绪变化。
 *
 * 和 `<<REL:>>` 一样是**客户端协议**：必须从气泡、历史、导出里剥掉。
 * 哨兵格式：
 * ```
 * <<MOOD:v=-0.6,a=0.7,cause=对方,why=我觉得她根本不在乎我>>
 * ```
 * [why] 写的是评价而不是事件原文——她三小时没回是事件，
 * 我觉得她根本不在乎我才是能直接驱动台词的评价。
 */
data class MoodDirective(
    /** 愉悦度 −1..1。 */
    val v: Double,
    /** 唤醒度 0..1。 */
    val a: Double,
    /** 可选的张力覆盖 0..1；不写则由客户端按事件强度推导。 */
    val tension: Double? = null,
    /** 责任归属：对方 / 自己 / 无主体。 */
    val cause: String = "",
    /** 评价理由。 */
    val why: String = "",
) {
    companion object {
        // ---- 协议常量 ----
        const val SENTINEL = "<<MOOD:"

        /** 协议标记；只负责剥掉，不生成。 */
        private const val LEGACY_SPLIT = "<<SPLIT>>"
        const val SILENCE_MARKER = "[[SILENCE]]"

        // ---- 沉默占位 ----
        /** 从原始消息里识别历史沉默占位；不是占位返回 null。 */
        fun silenceNote(content: String): String? {
            if (!content.startsWith(SILENCE_MARKER)) return null
            val rest = content.removePrefix(SILENCE_MARKER)
            return rest.removePrefix("|").ifBlank { "她现在不想说话" }
        }
        private val PATTERN = Regex("""<<MOOD:\s*(.*?)\s*>>""")
        private val SILENCE_PATTERN = Regex("""\[\[SILENCE\]\](?:\|[^\[\]]*)?""")

        // ---- 解析与剥离 ----
        /**
         * 解析并剥离情绪哨兵，返回（正文, 指令）。
         * 解析失败时正文照样剥掉，绝不让协议行漏进气泡。
         */
        fun parseAndStrip(reply: String): Pair<String, MoodDirective?> {
            val match = PATTERN.find(reply) ?: return stripAll(reply) to null
            val body = stripAll(reply.replace(match.value, ""))
            return body to parse(match.groupValues[1])
        }

        /** 剥掉所有协议行：情绪哨兵 + 老连发分隔符 + 沉默标记。关系哨兵由 RelationDirective 负责。 */
        fun stripAll(text: String): String =
            PATTERN.replace(text, "")
                .replace(SILENCE_PATTERN, "")
                .replace(LEGACY_SPLIT, "")
                .trimEnd()

        // ---- 字段解析 ----
        // 逗号分字段、等号分键值；数值夹回合法区间，缺少或非法的 v/a 直接放弃整条指令，归属与理由做长度截断。
        /**
         * 解析。
         * @param raw 原始输入
         */
        private fun parse(raw: String): MoodDirective? {
            val fields = raw.split(',')
                .mapNotNull { part ->
                    val i = part.indexOf('=')
                    if (i <= 0) null else part.substring(0, i).trim() to part.substring(i + 1).trim()
                }
                .toMap()
            val v = fields["v"]?.toDoubleOrNull() ?: return null
            val a = fields["a"]?.toDoubleOrNull() ?: return null
            return MoodDirective(
                v = v.coerceIn(-1.0, 1.0),
                a = a.coerceIn(0.0, 1.0),
                tension = fields["t"]?.toDoubleOrNull()?.coerceIn(0.0, 1.0),
                cause = fields["cause"].orEmpty().take(20),
                why = fields["why"].orEmpty().take(80),
            )
        }
    }
}
