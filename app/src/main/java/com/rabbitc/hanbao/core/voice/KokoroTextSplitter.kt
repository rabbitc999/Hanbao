package com.rabbitc.hanbao.core.voice

/**
 * 文本切句工具：把待朗读正文切成适合本地模型逐句合成的短句。
 *
 * 本地合成一口气送整段长文会让首字延迟变得很长，这里先在句末标点处断句并保留标点给韵律；
 * 单句仍超过上限时优先在逗号、顿号处再分，找不到软断点才硬切。
 * 纯 Kotlin 实现，不依赖 Android，便于 JVM 单测覆盖。
 */
object KokoroTextSplitter {

    /** 单句默认上限字符数。 */
    const val DEFAULT_MAX_CHARS = 100

    /** 句末标点：遇到即断句，标点本身保留在句尾。 */
    private val SENTENCE_ENDS = setOf('。', '！', '？', '!', '?', '；', ';', '…', '\n')

    /** 紧跟句末标点的收尾符号，和标点一起留在前一句。 */
    private val TRAILING = setOf('”', '’', '"', '\'', '\u300D', '\u300F', '）', ')', '》', '】')

    /** 超长句的次级断点。 */
    private val SOFT_BREAKS = setOf('，', ',', '、')

    /** 本地合成前替换成停顿逗号的符号：句号、感叹号、问号、分号、省略号、冒号与换行。 */
    private val PAUSE_MARKS = setOf('。', '！', '？', '!', '?', '；', ';', '…', '：', ':', '\n', '\r')

    // ---- 停顿归一 ----
    /**
     * 把句读符号统一替换成一个逗号，给本地模型同一套停顿与语调。
     *
     * 连续出现的多个停顿符号只替换一次，避免生成一串逗号；
     * 逗号、顿号本身保持不变（它们已经是逗号停顿）。
     */
    fun softenPauses(text: String): String {
        if (text.isEmpty()) return text
        val sb = StringBuilder(text.length + 16)
        var lastWasPause = false
        for (ch in text) {
            if (ch in PAUSE_MARKS) {
                if (!lastWasPause) sb.append('，')
                lastWasPause = true
            } else {
                sb.append(ch)
                lastWasPause = false
            }
        }
        return sb.toString()
    }

    // ---- 切句与超长处理 ----
    /**
     * 把正文切成若干非空短句。
     *
     * @param text 已经过 SpeechText.clean 的纯文本
     * @param maxChars 单句最大字符数，必须为正数
     * @return 按原顺序排列的短句列表；空文本返回空列表
     */
    fun split(text: String, maxChars: Int = DEFAULT_MAX_CHARS): List<String> {
        require(maxChars > 0) { "单句上限必须为正数" }
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return emptyList()

        val sentences = mutableListOf<String>()
        val buf = StringBuilder()
        var i = 0
        while (i < trimmed.length) {
            val c = trimmed[i]
            buf.append(c)
            i++
            if (c in SENTENCE_ENDS) {
                // 连续的句末标点（……、？！）和紧跟的右引号 / 右括号一起收进本句
                while (i < trimmed.length && (trimmed[i] in SENTENCE_ENDS || trimmed[i] in TRAILING)) {
                    buf.append(trimmed[i])
                    i++
                }
                flush(buf, sentences)
            }
        }
        flush(buf, sentences)

        val result = mutableListOf<String>()
        for (sentence in sentences) {
            chunkLong(sentence, maxChars, result)
        }
        return result
    }

    /** 把缓冲区里攒够的一句收进列表并清空。 */
    private fun flush(buf: StringBuilder, out: MutableList<String>) {
        val s = buf.toString().trim()
        if (s.isNotEmpty()) out.add(s)
        buf.setLength(0)
    }

    /** 单句超过上限时先找逗号顿号，再硬切。 */
    private fun chunkLong(sentence: String, maxChars: Int, out: MutableList<String>) {
        var rest = sentence
        while (rest.length > maxChars) {
            val window = rest.substring(0, maxChars)
            val soft = window.indexOfLast { it in SOFT_BREAKS }
            val end = if (soft > 0) soft + 1 else maxChars
            val head = rest.substring(0, end).trim()
            if (head.isNotEmpty()) out.add(head)
            rest = rest.substring(end).trimStart()
        }
        val tail = rest.trim()
        if (tail.isNotEmpty()) out.add(tail)
    }
}
