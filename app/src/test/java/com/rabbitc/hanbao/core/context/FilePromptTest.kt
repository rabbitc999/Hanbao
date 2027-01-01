package com.rabbitc.hanbao.core.context

import com.rabbitc.hanbao.core.data.db.CompanionEntity
import com.rabbitc.hanbao.core.data.db.MessageEntity
import com.rabbitc.hanbao.core.files.FileDoc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 文件进 prompt 的规矩（文档 §2.1 / §2.4 的硬约束）：
 * 1. **正文只进当前轮**，历史里只留 `[文件]` 占位；
 * 2. 文件排在用户文字**之后**（先他说了什么，再材料）；
 * 3. 正文绝不进稳定 system；
 * 4. 文件字数要算进预算，不能文件塞满了还硬留 20 轮历史。
 */
class FilePromptTest {

    // ---- 测试夹具 ----

    /** 构造空关系档案的角色实体，聚焦文件注入规则。 */
    private fun companion() = CompanionEntity(
        name = "小雪",
        personalityJson = "{}",
    )

    /**
     * 构造一份文本类型的文件文档夹具。
     *
     * @param name 文件名，会显示在注入块的标题里
     * @param text 抽取出的文件正文
     */
    private fun doc(name: String = "报告.txt", text: String = "第一行\n第二行") =
        FileDoc(name = name, text = text, kind = FileDoc.Kind.TEXT)

    /**
     * 构造一条会话消息，编号乘以一千作为创建时间。
     *
     * @param id 消息编号
     * @param role 发送角色
     * @param content 消息正文
     * @param attachments 逗号分隔的附件编号字符串
     * @param at 创建时间戳，默认按消息编号换算
     */
    private fun msg(
        id: Long,
        role: String,
        content: String,
        attachments: String = "",
        at: Long = id * 1000L,
    ) = MessageEntity(
        id = id,
        conversationId = 1,
        role = role,
        content = content,
        attachmentIds = attachments,
        createdAt = at,
    )

    // ---- 当前轮文件正文注入 ----

    @Test
    fun `文件正文拼在当前用户消息里`() {
        val current = msg(10, "user", "帮我看看这份东西")
        val plan = DshContext.assemble(
            companion = companion(),
            relationLocked = false,
            history = emptyList(),
            current = current,
            currentFiles = listOf(doc()),
        )
        val last = plan.messages.last()
        assertEquals("user", last.role)
        assertTrue(last.content.startsWith("帮我看看这份东西"))
        assertTrue(last.content.contains("【文件: 报告.txt（7 字）】"))
        assertTrue(last.content.contains("第一行\n第二行"))
        assertTrue(last.content.endsWith("【文件到此结束】"))
    }

    @Test
    fun `文件正文不进 system prompt`() {
        val plan = DshContext.assemble(
            companion = companion(),
            relationLocked = false,
            history = emptyList(),
            current = msg(10, "user", "看看"),
            currentFiles = listOf(doc(text = "这段文字只该出现在当前轮")),
        )
        assertFalse(plan.system.contains("这段文字只该出现在当前轮"))
        assertFalse(plan.dynamicContext.contains("这段文字只该出现在当前轮"))
    }

    // ---- 历史文件占位与空正文兜底 ----

    @Test
    fun `历史里的文件只留占位`() {
        val labels = mapOf(7L to "[文件]", 8L to "[图片]")
        val plan = DshContext.assemble(
            companion = companion(),
            relationLocked = false,
            history = listOf(
                msg(1, "user", "这是我的简历", attachments = "7"),
                msg(2, "assistant", "我看看"),
                msg(3, "user", "还有这张图", attachments = "8"),
                msg(4, "assistant", "收到"),
            ),
            current = msg(10, "user", "怎么样"),
            attachmentLabels = labels,
        )
        val historyText = plan.messages.joinToString("\n") { it.content }
        assertTrue(historyText.contains("[文件]"))
        assertTrue(historyText.contains("[图片]"))
        // 历史里不该出现正文块头（正文只在当前轮）
        assertFalse(historyText.contains("【文件到此结束】"))
    }

    @Test
    fun `拿不到标签时退回图片占位`() {
        val plan = DshContext.assemble(
            companion = companion(),
            relationLocked = false,
            history = listOf(msg(1, "user", "看看", attachments = "99"), msg(2, "assistant", "嗯")),
            current = msg(10, "user", "嗯"),
        )
        assertTrue(plan.messages.any { it.content.contains("[图片]") })
    }

    @Test
    fun `只有文件没有文字时当前轮正文不是空的`() {
        val plan = DshContext.assemble(
            companion = companion(),
            relationLocked = false,
            history = emptyList(),
            current = msg(10, "user", ""),
            currentFiles = listOf(doc()),
        )
        val last = plan.messages.last()
        assertTrue(last.content.contains("【文件: 报告.txt"))
        assertTrue(last.content.isNotBlank())
    }

    // ---- 文件字数与历史预算 ----

    @Test
    fun `文件字数会挤掉最早的轮次`() {
        // 8 轮历史，每轮约 200 字；给一份 4000 字的文件后，预算应该只留得下后面几轮
        val history = (1..16).map { i ->
            msg(i.toLong(), if (i % 2 == 1) "user" else "assistant", "第 $i 条：" + "内容".repeat(50))
        }
        val base = DshContext.assemble(
            companion = companion(),
            relationLocked = false,
            history = history,
            current = msg(100, "user", "看看"),
            maxContextChars = 3000,
        )
        val withFile = DshContext.assemble(
            companion = companion(),
            relationLocked = false,
            history = history,
            current = msg(100, "user", "看看"),
            currentFiles = listOf(doc(text = "字".repeat(4000))),
            maxContextChars = 3000,
        )
        assertTrue(
            "文件应当压缩历史轮数：${base.includedTurns} → ${withFile.includedTurns}",
            withFile.includedTurns < base.includedTurns,
        )
    }
}
