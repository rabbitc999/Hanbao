package com.rabbitc.hanbao.core.forward

import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.core.data.db.ConversationEntity
import com.rabbitc.hanbao.core.data.db.MessageEntity

/** 转发目标：按角色认会话（一个角色一段）。 */
data class ForwardTarget(val companionId: Long, val name: String)

// ---- 回执模型 ----
/** 一次转发的落库回执：调用方据此让被转发的角色自动回复。 */
data class ForwardReceipt(
    /** 被转发的角色 id。 */
    val companionId: Long,
    /** 写入的目标会话 id。 */
    val conversationId: Long,
    /** 刚落库的转发消息 id。 */
    val messageId: Long,
)

/**
 * 把一份转发快照发到若干单聊会话。
 *
 * 只负责落库并返回每条回执；落库后由页面调用 [com.rabbitc.hanbao.ui.chat.ChatViewModel.replyToForward]，
 * 让被转发的角色读到这段记录并自动回复，这里不直接持有任何 AI 依赖。
 */
object ForwardSender {
    // ---- 转发落库 ----
    // 按角色复用最近一段会话，逐条落库并返回回执；不触发 AI 回复，由页面接续。
    /** 发送消息。 */
    suspend fun send(
        db: AppDatabase,
        targets: List<ForwardTarget>,
        snapshot: ForwardSnapshot,
        selfName: String,
    ): List<ForwardReceipt> {
        val content = ForwardSnapshot.encode(snapshot)
        return targets.map { target ->
            // 和 ChatViewModel.ensureConversation 同一口径：按角色取最新一段，没有就建一段
            val conversationId =
                db.conversationDao().getByCompanion(target.companionId).firstOrNull()?.id
                    ?: db.conversationDao().upsert(
                        ConversationEntity(
                            companionId = target.companionId,
                            title = target.name,
                        ),
                    )
            val messageId = db.messageDao().upsert(
                MessageEntity(
                    conversationId = conversationId,
                    role = ForwardSnapshot.ROLE,
                    content = content,
                    senderName = selfName,
                ),
            )
            db.conversationDao().touch(conversationId)
            ForwardReceipt(target.companionId, conversationId, messageId)
        }
    }
}
