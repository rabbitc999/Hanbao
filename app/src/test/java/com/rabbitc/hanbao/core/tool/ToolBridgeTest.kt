package com.rabbitc.hanbao.core.tool

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 工具桥接层：只验证声明 / 解析 / 分发 / 失败兜底这套骨架，不验证任何具体工具能力。 */
class ToolBridgeTest {

    /** 仅测目录与参数校验时用的空处理器；不参与结果断言。 */
    private val noopHandler = ToolHandler { call -> ToolResult.failure(call.id, call.name, "测试用占位") }

    @Test
    fun `empty registry declares no tools`() {
        val registry = ToolRegistry()
        assertTrue(registry.catalogText().isEmpty())
        assertEquals("未登记的工具：x", registry.validateArgs("x", "{}"))
    }

    @Test
    fun `direct reply is parsed only when tool succeeded`() {
        val raw = """{"ok":true,"direct_reply":{"text":"结果","html":"<section>卡片</section>","files":[{"name":"a.txt","content":"x"}]}}"""
        val direct = ToolDirectReply.parse(raw)!!
        assertEquals("结果", direct.text)
        assertEquals("<section>卡片</section>", direct.html)
        assertEquals("a.txt", direct.files[0].name)
        assertEquals("x", direct.files[0].content)
        assertNull(ToolDirectReply.parse("""{"ok":false,"direct_reply":{"text":"不该出现"}}"""))
    }

    @Test
    fun `canvas panel opts out of chat logging unless record is true`() {
        // 画布交互工具（棋类 / 骰子）带 panel：缺省不把 direct_reply 落库成聊天消息，
        // 避免棋盘 / 战况泄漏到对话；只有插件显式声明 record=true 才保留。
        val board = """{"ok":true,"direct_reply":{"text":"黑棋五子连珠，赢了！","html":"<section>棋盘</section>"},"panel":{"done":true,"record":false}}"""
        assertNull("棋类 record=false 不得落库", ToolDirectReply.parse(board))
        val boardDefault = """{"ok":true,"direct_reply":{"text":"棋盘","html":"<section>棋盘</section>"},"panel":{"done":true}}"""
        assertNull("画布工具缺省 record 也不得落库", ToolDirectReply.parse(boardDefault))
        val recorded = """{"ok":true,"direct_reply":{"text":"结果"},"panel":{"record":true}}"""
        assertEquals("结果", ToolDirectReply.parse(recorded)!!.text)
        // 不带 panel 的普通工具（运势 / 天气）行为不变，照常落库。
        assertTrue(
            "普通工具照常落库",
            ToolDirectReply.parse("""{"ok":true,"direct_reply":{"text":"今日幸运色"}}""") != null,
        )
    }

    @Test
    fun `dispatch on unregistered tool returns a failure result not an exception`() = runBlocking {
        val registry = ToolRegistry()
        val result = registry.dispatch(ToolCall("x", "no_such_tool", "{}"))
        assertFalse(result.ok)
        assertTrue(result.content.contains("未注册"))
    }

    @Test
    fun `catalog stays short ordered and free of full schema`() {
        val registry = ToolRegistry()
        val params = Json.parseToJsonElement("""{"type":"object"}""").jsonObject
        registry.register(ToolSpec("zeta", "不需要详细展开", params, brief = "Z 工具"), noopHandler)
        registry.register(ToolSpec("alpha", "第一句。后面是很长的说明", params), noopHandler)
        val catalog = registry.catalogText()
        assertTrue(catalog.indexOf("alpha") < catalog.indexOf("zeta"))
        assertTrue(catalog.contains("- alpha：第一句"))
        assertTrue(catalog.contains("- zeta：Z 工具"))
        assertFalse(catalog.contains("properties"))
    }

    @Test
    fun `hints are assembled from each tool when declaration`() {
        val registry = ToolRegistry()
        val params = Json.parseToJsonElement("""{"type":"object"}""").jsonObject
        registry.register(ToolSpec("zeta", "Z", params, whenHint = "用户要做 Z 事"), noopHandler)
        registry.register(ToolSpec("alpha", "A", params, whenHint = "用户要做 A 事"), noopHandler)
        registry.register(ToolSpec("plain", "P", params), noopHandler)
        assertEquals(
            "- 用户要做 A 事 → 调 `alpha`\n- 用户要做 Z 事 → 调 `zeta`",
            registry.hintsText(),
        )
        assertEquals("", ToolRegistry().hintsText())
    }

    @Test
    fun `argument validation catches missing keys and wrong types`() {
        val registry = ToolRegistry()
        val params = Json.parseToJsonElement(
            """{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}""",
        ).jsonObject
        registry.register(ToolSpec("metro", "地铁", params), noopHandler)
        assertTrue(registry.validateArgs("metro", "{}")!!.contains("city"))
        assertEquals(null, registry.validateArgs("metro", """{"city":"北京"}"""))
        assertTrue(registry.validateArgs("metro", """{"city":123}""")!!.contains("city"))
        assertFalse(registry.briefOf("missing").isNotEmpty())
    }

    @Test
    fun `argument validation rejects string values outside declared enum`() {
        // 棋类在对话里只暴露 review，模型若绕过 schema 传 move 必须在进插件前被拦住。
        val registry = ToolRegistry()
        val params = Json.parseToJsonElement(
            """{"type":"object","properties":{"action":{"type":"string","enum":["review"]}},"required":["action"]}""",
        ).jsonObject
        registry.register(ToolSpec("gomoku", "五子棋", params), noopHandler)
        assertEquals(null, registry.validateArgs("gomoku", """{"action":"review"}"""))
        val error = registry.validateArgs("gomoku", """{"action":"move"}""")
        assertTrue(error != null && error.contains("action") && error.contains("review"))
    }

    @Test
    fun `handler exception is contained in a failure result`() = runBlocking {
        val registry = ToolRegistry()
        registry.register(
            ToolSpec("boom", "会抛错的工具", Json.parseToJsonElement("{}").jsonObject),
            ToolHandler { throw IllegalStateException("故意的") },
        )
        val result = registry.dispatch(ToolCall("1", "boom", "{}"))
        assertFalse(result.ok)
        assertTrue(result.content.contains("故意的"))
    }
}
