package com.rabbitc.hanbao.core.chat

/**
 * 会话列表的一行预览兜底。
 *
 * 纯图片 / 语音 / 文件消息的正文本来就是空串（用户发图、AI 发文档都是只挂附件不写正文），
 * 只按正文取预览会得到空串，有聊天的角色就被误显示成“还没有聊天”。
 * 正文为空时按第一个附件兜底：图片 `[图片]`、语音 `[语音]`、文件 `[文件: 文件名]`，
 * 与草稿预览（[ChatDrafts.Draft.preview]）同一口径。
 */
object ChatListPreview {

    private val IMAGE_EXTS = listOf(".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp")

    // ---- 预览兜底 ----
    /**
     * 取最后一条消息的展示文本。
     *
     * @param content 消息正文，可为空
     * @param attachmentMime 第一个附件的 mimeType
     * @param attachmentPath 第一个附件的 localPath
     * @return 可展示的文本；正文为空且没有附件时返回 null（列表回退到“还没有聊天”）
     */
    fun of(content: String?, attachmentMime: String?, attachmentPath: String?): String? {
        if (!content.isNullOrBlank()) return content
        val mime = attachmentMime.orEmpty().trim().lowercase()
        val path = attachmentPath.orEmpty()
        if (mime.isEmpty() && path.isEmpty()) return null
        val isImage = mime.startsWith("image/") ||
            (mime.isEmpty() && IMAGE_EXTS.any { path.lowercase().endsWith(it) })
        if (isImage) return "[图片]"
        if (mime.startsWith("audio/")) return "[语音]"
        val name = fileName(path)
        return if (name.isEmpty()) "[文件]" else "[文件: $name]"
    }

    // ---- 文件名提取 ----
    /** 路径取文件名，兼容 Windows 反斜杠；空路径返回空串。 */
    private fun fileName(path: String): String =
        path.substringAfterLast('/').substringAfterLast('\\')
}
