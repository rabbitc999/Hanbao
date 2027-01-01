package com.rabbitc.hanbao.core.context

import com.rabbitc.hanbao.core.data.db.MessageEntity
import java.time.ZoneId

/**
 * 把同一轮合并处理的连续用户消息并成一条当前发言。
 *
 * 等待 AI 回复期间用户继续发出的多条消息会各自落库、各自显示一个用户气泡；
 * 但下一轮模型只该收到一次请求，所以组装上下文前把这一批并成一条 current：
 * 正文按发送顺序换行拼接，每条消息自己的引用块保留在各自正文前，
 * 附件 id 合并后交给 [DshContext] 统一生成 `[图片]` / `[文件]` 占位。
 *
 * 纯函数，不碰数据库，便于单测直接覆盖合并口径。
 */
object QueuedUserMerge {

    /**
     * 合并一批用户消息；空列表返回 null，单条原样返回（保留引用字段，走原有单条路径）。
     *
     * @param messages 同一批待发消息落库后的行（按发送顺序）
     * @param zoneId 渲染引用时间用的时区，测试可传固定值
     */
    fun merge(messages: List<MessageEntity>, zoneId: ZoneId = ZoneId.systemDefault()): MessageEntity? {
        if (messages.isEmpty()) return null
        if (messages.size == 1) return messages.first()
        val base = messages.last()
        val content = messages.mapNotNull { m ->
            val quote = QuoteNote.render(m.quoteSender, m.quoteTime, m.quoteContent, zoneId)
            val body = m.content.trim()
            val text = when {
                quote.isEmpty() -> body
                body.isEmpty() -> quote
                else -> quote + "\n\n" + body
            }
            text.takeIf { it.isNotBlank() }
        }.joinToString("\n")
        val attachmentIds = messages.asSequence()
            .flatMap { it.attachmentIds.split(",").asSequence() }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .joinToString(",")
        return base.copy(
            content = content,
            attachmentIds = attachmentIds,
            // 引用块已经逐条写进正文，清掉字段避免 DshContext 再把最后一条的引用前置一遍
            quoteId = 0,
            quoteSender = "",
            quoteTime = 0,
            quoteContent = "",
        )
    }
}
