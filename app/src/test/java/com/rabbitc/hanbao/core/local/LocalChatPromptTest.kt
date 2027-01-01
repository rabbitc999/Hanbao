package com.rabbitc.hanbao.core.local

import com.rabbitc.hanbao.core.ai.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 本机模型提示词拼装、上下文裁剪与思考块清洗。 */
class LocalChatPromptTest {

    @Test
    fun `中文按字英文按四字符估token`() {
        assertEquals(0, LocalChatPrompt.estimateTokens(""))
        assertEquals(4, LocalChatPrompt.estimateTokens("你好世界"))
        assertEquals(2, LocalChatPrompt.estimateTokens("abcdefgh"))
        assertEquals(4, LocalChatPrompt.estimateTokens("你好abcdefg"))
    }

    @Test
    fun `拼出的提示词是ChatML且以assistant开头收尾`() {
        val built = LocalChatPrompt.build(
            listOf(
                ChatMessage("system", "你是小满"),
                ChatMessage("user", "你好"),
                ChatMessage("assistant", "在的"),
                ChatMessage("user", "今天吃什么"),
            ),
            promptBudgetTokens = 2000,
        )
        assertTrue(built.prompt.startsWith("<|im_start|>system\n你是小满<|im_end|>\n"))
        assertTrue(built.prompt.contains("<|im_start|>user\n今天吃什么<|im_end|>\n"))
        assertTrue(built.prompt.contains("<|im_start|>assistant\n在的<|im_end|>\n"))
        assertTrue(built.prompt.endsWith("<|im_start|>assistant\n"))
        assertEquals(3, built.keptMessages)
        assertEquals(0, built.droppedMessages)
    }

    @Test
    fun `超出预算时丢掉最旧的消息保留最新一条`() {
        val messages = listOf(
            ChatMessage("system", "系统提示"),
            ChatMessage("user", "旧问题" + "啊".repeat(600)),
            ChatMessage("assistant", "旧回答" + "嗯".repeat(600)),
            ChatMessage("user", "新问题"),
        )
        val built = LocalChatPrompt.build(messages, promptBudgetTokens = 400)
        assertTrue(built.prompt.contains("新问题"))
        assertFalse(built.prompt.contains("旧回答"))
        assertTrue(built.prompt.contains("系统提示"))
        assertEquals(1, built.keptMessages)
        assertEquals(2, built.droppedMessages)
    }

    @Test
    fun `最新一条过长时截断并保留结尾内容`() {
        val long = "开头".repeat(300) + "真正的问题"
        val built = LocalChatPrompt.build(listOf(ChatMessage("user", long)), promptBudgetTokens = 300)
        assertTrue(built.prompt.contains("真正的问题"))
        assertTrue(built.prompt.length < long.length)
        assertTrue(built.prompt.length < 400)
        assertEquals(1, built.keptMessages)
    }

    @Test
    fun `思考块被剥离只留正文`() {
        assertEquals("你好", LocalChatPrompt.stripThink("<think>先想想</think>\n你好"))
        assertEquals("", LocalChatPrompt.stripThink("<think>没闭合的思考"))
        assertEquals("直接回答", LocalChatPrompt.stripThink("直接回答<|im_end|>"))
        assertEquals("", LocalChatPrompt.stripThink(""))
    }
}
