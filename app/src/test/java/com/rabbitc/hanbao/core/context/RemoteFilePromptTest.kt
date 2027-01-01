package com.rabbitc.hanbao.core.context

import com.rabbitc.hanbao.core.data.db.CompanionEntity
import com.rabbitc.hanbao.core.data.db.MessageEntity
import com.rabbitc.hanbao.core.files.FileDoc
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 模型文件解析：附件以服务商 file_id 进入消息，而不是本地抽出来的正文。
 *
 * 历史也要带 file_id，否则用户第二轮追问同一份文档时模型已经忘了。
 */
class RemoteFilePromptTest {

    /** 构造空关系档案的角色实体，聚焦服务商文件标识的传递。 */
    private fun companion() = CompanionEntity(id = 1, name = "小雪", personalityJson = "{}")

    /**
     * 构造一条会话消息，编号同时用作创建时间。
     *
     * @param id 消息编号
     * @param role 发送角色
     * @param content 消息正文
     * @param attachments 逗号分隔的附件编号字符串
     */
    private fun msg(id: Long, role: String, content: String, attachments: String = "") =
        MessageEntity(
            id = id,
            conversationId = 1,
            role = role,
            content = content,
            attachmentIds = attachments,
            createdAt = id,
        )

    @Test
    fun `current remote file goes as file block and skips local text`() {
        val plan = DshContext.assemble(
            companion = companion(),
            relationLocked = false,
            history = emptyList(),
            current = msg(9, "user", "总结这份报告"),
            currentFiles = listOf(
                FileDoc(name = "报告.pdf", text = "", kind = FileDoc.Kind.PDF, remoteFileId = "file-9"),
            ),
        )

        val current = plan.messages.last()
        assertTrue(current.fileIds.contains("file-9"))
        assertTrue(current.content.contains("服务商解析"))
    }

    @Test
    fun `history attachments keep their remote file id`() {
        val plan = DshContext.assemble(
            companion = companion(),
            relationLocked = false,
            history = listOf(
                msg(1, "user", "看这份", attachments = "7"),
                msg(2, "assistant", "好"),
            ),
            current = msg(3, "user", "再说说第二页"),
            attachmentFileIds = mapOf(7L to "file-7"),
        )

        assertTrue(plan.messages[1].fileIds.contains("file-7"))
    }
}
