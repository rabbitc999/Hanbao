package com.rabbitc.hanbao.core.context

import com.rabbitc.hanbao.core.data.db.CompanionEntity
import com.rabbitc.hanbao.core.data.db.MessageEntity
import com.rabbitc.hanbao.core.relation.RelationCodec
import com.rabbitc.hanbao.core.relation.RelationKind
import com.rabbitc.hanbao.core.relation.RelationProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/**
 * 等待回复期间排队的多条用户消息：合并口径 + 与历史一起组装进同一次请求。
 */
class QueuedUserMergeTest {

    private val zone = ZoneId.of("Asia/Shanghai")

    // ---- 测试夹具 ----

    /**
     * 构造排队中的一条用户消息，并把引用快照展开到消息字段上。
     *
     * @param id 消息编号，默认兼作创建时间
     * @param content 消息正文
     * @param attachments 逗号分隔的附件编号字符串
     * @param quote 可选的引用消息快照
     * @param at 创建时间戳，默认取消息编号
     */
    private fun user(
        id: Long,
        content: String,
        attachments: String = "",
        quote: QuoteSnapshot? = null,
        at: Long = id,
    ) = MessageEntity(
        id = id,
        conversationId = 1,
        role = "user",
        content = content,
        attachmentIds = attachments,
        createdAt = at,
        quoteId = quote?.messageId ?: 0,
        quoteSender = quote?.sender.orEmpty(),
        quoteTime = quote?.time ?: 0,
        quoteContent = quote?.content.orEmpty(),
    )

    private data class QuoteSnapshot(val messageId: Long, val sender: String, val time: Long, val content: String)

    // ---- 排队消息合并 ----

    @Test
    fun `empty batch returns null and single message is untouched`() {
        assertNull(QueuedUserMerge.merge(emptyList(), zone))
        val one = user(1, "单独一条", quote = QuoteSnapshot(9, "小雪", 1_700_000_000_000L, "原文"))
        assertEquals(one, QueuedUserMerge.merge(listOf(one), zone))
    }

    @Test
    fun `queued messages merge in order with quotes and attachments`() {
        val first = user(
            1, "先看这个", attachments = "7,8",
            quote = QuoteSnapshot(3, "小雪", 1_700_000_000_000L, "引用一"),
        )
        val second = user(2, "再看这个", attachments = "8,9")
        val third = user(3, "还有这个")

        val merged = QueuedUserMerge.merge(listOf(first, second, third), zone)
        assertNotNull(merged)
        val text = merged!!.content
        assertTrue(text.indexOf("先看这个") < text.indexOf("再看这个"))
        assertTrue(text.indexOf("再看这个") < text.indexOf("还有这个"))
        assertTrue("引用块要保留在对应正文之前", text.indexOf("【引用消息 小雪") < text.indexOf("先看这个"))
        assertEquals("附件 id 合并去重", "7,8,9", merged.attachmentIds)
        assertEquals("合并后不再单独带引用字段", 0, merged.quoteId)
        assertEquals("", merged.quoteSender)
        assertEquals("最后一条的时间 / 会话作为合并后当前消息的归属", 3L, merged.id)
    }

    // ---- 与历史上下文一起组装 ----

    @Test
    fun `queued messages plus history still assemble as one current turn within 20 turns`() {
        val companion = CompanionEntity(
            id = 1,
            name = "小雪",
            personalityJson = RelationCodec.write(
                """{"longDoc":""}""",
                RelationProfile(RelationKind.BESTIE, "FEMALE", "MALE"),
            ),
        )
        val history = (1L..25L).flatMap { i ->
            listOf(
                MessageEntity(id = i * 2 - 1, conversationId = 1, role = "user", content = "u$i", createdAt = i * 10),
                MessageEntity(id = i * 2, conversationId = 1, role = "assistant", content = "a$i", createdAt = i * 10 + 1),
            )
        }
        // 排队期间用户连发的三条消息已各自落库，作为历史里的尾部连续 user
        val queued = listOf(
            MessageEntity(id = 101, conversationId = 1, role = "user", content = "第一句", createdAt = 1000),
            MessageEntity(id = 102, conversationId = 1, role = "user", content = "第二句", createdAt = 1001),
            MessageEntity(id = 103, conversationId = 1, role = "user", content = "第三句", createdAt = 1002),
        )
        val merged = QueuedUserMerge.merge(queued, zone)!!

        val plan = DshContext.assemble(
            companion = companion,
            relationLocked = false,
            history = history + queued,
            current = merged,
            maxTurns = DshContext.MAX_TURNS,
        )

        assertEquals("历史仍按 20 轮压缩", 20, plan.includedTurns)
        val current = plan.messages.last()
        assertEquals("user", current.role)
        assertEquals("第一句\n第二句\n第三句", current.content)
        val allUser = plan.messages.filter { it.role == "user" }.joinToString("\n") { it.content }
        assertTrue("旧历史按 20 轮截断", !allUser.contains("u5\n"))
        assertTrue("最新一轮历史保留", allUser.contains("u25"))
    }
}
