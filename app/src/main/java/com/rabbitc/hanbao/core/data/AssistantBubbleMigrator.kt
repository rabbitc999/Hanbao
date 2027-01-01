package com.rabbitc.hanbao.core.data

import com.rabbitc.hanbao.core.data.db.MessageEntity
import com.rabbitc.hanbao.core.reply.BubbleSplitter

/**
 * 连发气泡补齐：把几段话挤在一条气泡的 AI 回复拆成多条消息。
 *
 * 新回复由 [BubbleSplitter] 实时拆开；这里保留存量消息的拆分口径。
 *
 * 当前发布版本从 schema v1 起算，不再由 Room 迁移调用；纯函数口径保留供单测参考。
 *
 * 口径：
 * - 只动 assistant 消息（user / system 不拆）；
 * - 第一条保留原 id / 附件 / 关系变化 / 情绪提示 / 引用（否则历史指向会断）；
 * - 后续条只带正文，时间按连发节奏每条 +900ms，附件与协议字段一律清空；
 * - 拆过的消息不再含空行，重跑天然幂等。
 */
object AssistantBubbleMigrator {

    /** 连发两条之间的间隔，与实时发送保持一致。 */
    private const val GAP_MS = 900L

    // ---- 拆分计划 ----
    /**
     * 纯函数：算出一条旧消息要写成哪几条。无需拆时返回空列表。
     * 抽出来是为了让 JVM 单测能直接验证字段归属，不必起 Room。
     */
    fun plan(message: MessageEntity): List<MessageEntity> {
        if (message.role != "assistant") return emptyList()
        val parts = BubbleSplitter.split(message.content)
        if (parts.size <= 1) return emptyList()

        val first = message.copy(content = parts[0])
        val rest = parts.drop(1).mapIndexed { index, part ->
            MessageEntity(
                conversationId = message.conversationId,
                role = "assistant",
                content = part,
                // 附件 / 关系 / 情绪 / 引用只属于第一条，别在连发里重复计数
                attachmentIds = "",
                // 原文已经被分析过一次，拆出来的片段不再重复提取记忆
                analyzed = true,
                createdAt = message.createdAt + GAP_MS * (index + 1),
                senderName = message.senderName,
            )
        }
        return listOf(first) + rest
    }
}
