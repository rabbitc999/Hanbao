package com.rabbitc.hanbao.core.plugin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 消息长按菜单插件扩展点：资格判定与结构化参数合并的纯 JVM 回归。 */
class MessageActionProtocolTest {

    private val manifest = PluginManifest.parse(
        """
        {
          "id": "translate",
          "name": "翻译助手",
          "kind": ["tool"],
          "tools": ["translate_message"],
          "ui": [{
            "point": "message_action",
            "label": "翻译",
            "launch": { "tool": "translate_message", "args": "{\"to\":\"en\"}", "direct": true }
          }]
        }
        """.trimIndent(),
    )

    @Test
    fun `eligible extension requires enabled plugin exported tool and message_action point`() {
        val ext = MessageActionProtocol.eligibleExtension(manifest, enabled = true)
        assertNotNull(ext)
        assertEquals("翻译", ext!!.label)
        assertEquals("translate_message", ext.launch!!.tool)
        assertNull(MessageActionProtocol.eligibleExtension(manifest, enabled = false))

        val wrongTool = manifest.copy(tools = listOf("other"))
        assertNull(MessageActionProtocol.eligibleExtension(wrongTool, enabled = true))
        val wrongPoint = manifest.copy(ui = listOf(ext.copy(point = "chat_more")))
        assertNull(MessageActionProtocol.eligibleExtension(wrongPoint, enabled = true))
    }

    @Test
    fun `mergeArgs preserves base args and injects bounded selected message object`() {
        val selected = MessageActionProtocol.SelectedMessage(
            id = 42L,
            role = "assistant",
            text = "你好".repeat(3000),
            display = "[图片] 你好",
            createdAt = 1_800_000_000_000L,
            sender = "小雪",
            conversationId = 7L,
        )
        val merged = Json.parseToJsonElement(
            MessageActionProtocol.mergeArgs("""{"to":"en","mode":"brief"}""", selected),
        ).jsonObject
        assertEquals("en", merged["to"]?.jsonPrimitive?.content)
        assertEquals("brief", merged["mode"]?.jsonPrimitive?.content)
        val msg = merged["message"]?.jsonObject ?: error("missing message object")
        assertEquals("42", msg["id"]?.jsonPrimitive?.content)
        assertEquals("assistant", msg["role"]?.jsonPrimitive?.content)
        assertEquals("[图片] 你好", msg["display"]?.jsonPrimitive?.content)
        assertEquals("小雪", msg["sender"]?.jsonPrimitive?.content)
        assertEquals("7", msg["conversationId"]?.jsonPrimitive?.content)
        assertEquals(
            MessageActionProtocol.MAX_MESSAGE_CHARS,
            msg["text"]?.jsonPrimitive?.content?.length,
        )
    }

    @Test
    fun `invalid base args fall back safely to message only`() {
        val merged = Json.parseToJsonElement(
            MessageActionProtocol.mergeArgs("{not json", MessageActionProtocol.SelectedMessage(
                id = 1L, role = "user", text = "hi", display = "hi",
                createdAt = 0L, sender = "我", conversationId = 2L,
            )),
        ).jsonObject
        assertEquals("hi", merged["message"]?.jsonObject?.get("text")?.jsonPrimitive?.content)
        assertTrue(merged.size == 1)
    }
}
