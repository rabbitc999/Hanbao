package com.rabbitc.hanbao.core.voice

import com.rabbitc.hanbao.core.data.db.MessageEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 播报基线：打开播报不补读已有消息，只读之后新到的回复。 */
class SpeechBaselineTest {

    /** 构造语音播报基线测试用的消息，正文默认按编号生成。 */
    private fun msg(id: Long, role: String, content: String = "内容$id") =
        MessageEntity(id = id, conversationId = 1L, role = role, content = content)

    private val history = listOf(msg(1, "user"), msg(2, "assistant"))

    @Test
    fun `empty first snapshot does not count as baseline`() {
        val baseline = SpeechBaseline()
        // 进聊天页的第一帧：StateFlow 初值，数据库还没查完
        assertTrue(baseline.consumeAll(emptyList()).isEmpty())
        // 历史到齐：不应该念最后一条
        val full = listOf(msg(1, "user"), msg(2, "assistant"), msg(3, "user"), msg(4, "assistant"))
        assertTrue(baseline.consumeAll(full).isEmpty())
    }

    @Test
    fun `new reply after history is spoken once`() {
        val baseline = SpeechBaseline()
        baseline.consumeAll(emptyList())
        baseline.consumeAll(history)
        // 新回复到达
        val withReply = history + listOf(msg(3, "user"), msg(4, "assistant", "新回复"))
        assertEquals(listOf("新回复"), baseline.consumeAll(withReply))
        // 同一批消息再推一次（重组、重绘）不重复念
        assertTrue(baseline.consumeAll(withReply).isEmpty())
    }

    @Test
    fun `first reply in an empty chat is spoken`() {
        val baseline = SpeechBaseline()
        baseline.consumeAll(emptyList())
        baseline.startFresh() // 空会话里发出第一条
        val withReply = listOf(msg(1, "user"), msg(2, "assistant", "第一句"))
        assertEquals(listOf("第一句"), baseline.consumeAll(withReply))
    }

    @Test
    fun `user message alone does not trigger speech`() {
        val baseline = SpeechBaseline()
        baseline.consumeAll(emptyList())
        baseline.consumeAll(history)
        assertTrue(baseline.consumeAll(history + msg(3, "user")).isEmpty())
    }

    @Test
    fun `blank assistant content is not spoken`() {
        val baseline = SpeechBaseline()
        baseline.consumeAll(emptyList())
        baseline.consumeAll(listOf(msg(1, "assistant")))
        assertTrue(baseline.consumeAll(listOf(msg(1, "assistant"), msg(2, "assistant", "  "))).isEmpty())
    }

    @Test
    fun `all new bubbles in one frame are returned for merged speech`() {
        val baseline = SpeechBaseline()
        baseline.consumeAll(emptyList())
        baseline.consumeAll(history)
        // 连发的三条一起到达：全都要带回去拼起来播，不能只念最后一条
        val split = history + listOf(
            msg(3, "assistant", "第一段"),
            msg(4, "assistant", "第二段"),
            msg(5, "assistant", "第三段"),
        )
        assertEquals(listOf("第一段", "第二段", "第三段"), baseline.consumeAll(split))
        assertEquals(emptyList<String>(), baseline.consumeAll(split))
    }

    @Test
    fun `silence placeholder is not spoken`() {
        val baseline = SpeechBaseline()
        baseline.consumeAll(emptyList())
        baseline.consumeAll(history)
        val withSilence = history + listOf(
            msg(3, "assistant", "${com.rabbitc.hanbao.core.mood.MoodDirective.SILENCE_MARKER}|不想说话"),
        )
        assertEquals(emptyList<String>(), baseline.consumeAll(withSilence))
    }

    @Test
    fun `reply that arrived while muted is not spoken later`() {
        val baseline = SpeechBaseline()
        baseline.consumeAll(emptyList())
        baseline.consumeAll(history)
        // 播报关着时新回复到了：调用方拿不到打开播报的补读入口，基线只记已见
        val mutedReply = history + listOf(msg(3, "user"), msg(4, "assistant", "关着时到的"))
        assertEquals(listOf("关着时到的"), baseline.consumeAll(mutedReply))
        // 之后重新打开开关也只是再喂同一帧：不会当成新回复重播
        assertTrue(baseline.consumeAll(mutedReply).isEmpty())
        // 再下一条新回复才读
        val next = mutedReply + listOf(msg(5, "user"), msg(6, "assistant", "之后的新回复"))
        assertEquals(listOf("之后的新回复"), baseline.consumeAll(next))
    }
}
