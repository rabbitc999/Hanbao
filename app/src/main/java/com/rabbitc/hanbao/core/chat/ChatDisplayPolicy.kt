package com.rabbitc.hanbao.core.chat

/**
 * 聊天显示层偏好：只改变气泡看到的样子，不碰消息原文、上下文与数据库。
 *
 * 心情变化照常计算、照常写进 `messages.moodHint`，但**气泡下方固定不显示**
 * （全局隐藏、不可设置）。
 *
 * 句末标点同理：原文照常存、照常进 prompt，开关打开后只在渲染气泡时抹掉末尾标点。
 */
object ChatDisplayPolicy {
    // ---- 偏好开关与默认值 ----
    /** 标题栏是否显示关系类型（称谓）。 */
    const val KEY_SHOW_RELATION_KIND = "chat_show_relation_kind"
    /** 显示气泡时抹掉正文末尾的句读标点；消息原文不变。 */
    const val KEY_STRIP_TRAILING_PUNCTUATION = "chat_strip_trailing_punctuation"

    /** 关系类型默认照旧显示在标题栏。 */
    const val DEFAULT_SHOW_RELATION_KIND = true
    /** 默认打开：气泡里不显示句末标点；想看原文标点的人去设置里关掉。 */
    const val DEFAULT_STRIP_TRAILING_PUNCTUATION = true

    /** 会抹掉的句末标点：中英文句号 / 感叹号 / 问号 / 省略号 / 逗号 / 顿号 / 分号 / 冒号。 */
    private val TRAILING_MARKS = charArrayOf(
        '。', '．', '.', '！', '!', '？', '?', '…', '～', '~',
        '，', ',', '、', '；', ';', '：', ':',
    )

    // ---- 气泡文本清洗 ----
    // 只作用于展示文本，不写回消息表，也不影响送给模型的上下文。
    /**
     * 只处理气泡正文的尾巴，不改数据库里的消息内容。
     *
     * 末尾空白和连续标点一起去掉：好的。！ 会变成好的，但正文中间的标点、
     * 代码块里的标点都不碰。展示层统一在这里收口，不依赖上游是否已清理。
     */
    fun stripTrailingPunctuation(text: String): String {
        var end = text.length
        while (end > 0) {
            val c = text[end - 1]
            if (c.isWhitespace() || c in TRAILING_MARKS) end-- else break
        }
        return text.substring(0, end)
    }
}
