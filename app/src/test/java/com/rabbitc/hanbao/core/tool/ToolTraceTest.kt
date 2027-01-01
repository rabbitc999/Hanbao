package com.rabbitc.hanbao.core.tool

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** 工具调用记录：Markdown 渲染、每插件滚动存储与分发回调的完整内容捕获。 */
class ToolTraceTest {

    // ---- 单条与整篇渲染 ----

    @Test
    fun `render includes tool arguments result status and user question`() {
        val entry = ToolTraceEntry(
            tool = "calc",
            arguments = """{"expr":"1+1"}""",
            content = """{"ok":true,"tool":"calc","result":2}""",
            ok = true,
            pluginId = "calculator",
            conversationId = 7L,
            durationMs = 12L,
            timeMillis = 1_700_000_000_000L,
        )
        val md = ToolTrace.render(
            title = "理科人设与工具箱 · 工具调用记录",
            entries = listOf(entry),
            intro = "记录本轮完整调用",
            userInput = "1+1 等于几",
        )
        assertTrue(md.startsWith("# 理科人设与工具箱 · 工具调用记录"))
        assertTrue(md.contains("> 记录本轮完整调用"))
        assertTrue(md.contains("调用次数：1"))
        assertTrue(md.contains("本轮提问"))
        assertTrue(md.contains("1+1 等于几"))
        assertTrue(md.contains("## calc · 成功 ·"))
        assertTrue(md.contains("耗时：12 ms"))
        assertTrue(md.contains("会话：7"))
        // 参数与结果都完整保留在 json 代码块里，不被截断或改写。
        assertTrue(md.contains("{\"expr\":\"1+1\"}"))
        assertTrue(md.contains("{\"ok\":true,\"tool\":\"calc\",\"result\":2}"))
    }

    @Test
    fun `entry status derives from note timeout and system error`() {
        val base = ToolTraceEntry(tool = "t", arguments = "{}", content = "", ok = true)
        assertEquals("成功", base.statusText)
        assertEquals("参数不合法", base.copy(ok = false, statusNote = "参数不合法").statusText)
        assertEquals("超时", base.copy(ok = false, timedOut = true).statusText)
        assertEquals("运行出错", base.copy(ok = false, systemError = true).statusText)
        assertEquals("失败", base.copy(ok = false).statusText)
    }

    @Test
    fun `fenced block grows when content contains backticks`() {
        val content = "脚本源码\n```lua\nresult = 1\n```"
        val block = ToolTrace.fenced(content, "text")
        // 正文里有三个连续反引号时围栏必须用四个，代码块才不会被提前闭合。
        assertTrue(block.startsWith("````text\n"))
        assertTrue(block.endsWith("\n````"))
        assertEquals("（空）", ToolTrace.fenced("", "json"))
    }

    // ---- 每插件滚动存储 ----

    @Test
    fun `store read returns placeholder document before first call`() {
        val dir = tempDir()
        val store = ToolTraceStore(dir)
        val md = store.read("calculator", "理科人设与工具箱 · 工具调用记录", "说明")
        assertTrue(md.contains("# 理科人设与工具箱 · 工具调用记录"))
        assertTrue(md.contains("暂无工具调用记录"))
        // 读取不落文件；ensure 才创建预览用的文件。
        assertFalse(store.fileOf("calculator").exists())
        val file = store.ensure("calculator", "理科人设与工具箱 · 工具调用记录", "说明")
        assertTrue(file.isFile)
        assertTrue(file.readText().contains("暂无工具调用记录"))
    }

    @Test
    fun `store append puts newest first and isolates plugins`() {
        val dir = tempDir()
        val store = ToolTraceStore(dir)
        fun entry(tool: String, arg: String, time: Long) = ToolTraceEntry(
            tool = tool, arguments = arg, content = """{"ok":true}""", ok = true, timeMillis = time,
        )
        store.append("calculator", "理科人设与工具箱 · 工具调用记录", entry("calc", "{\"expr\":\"1\"}", 1L))
        store.append("calculator", "理科人设与工具箱 · 工具调用记录", entry("cas", "{\"op\":\"help\"}", 2L))
        store.append("travel-buddy", "出行服务 · 工具调用记录", entry("amap_route", "{}", 3L))
        val calc = store.read("calculator", "理科人设与工具箱 · 工具调用记录")
        val travel = store.read("travel-buddy", "出行服务 · 工具调用记录")
        // 最新一条排在最前，两条都在同一份文档里。
        assertTrue(calc.indexOf("cas") in 0 until calc.indexOf("calc"))
        assertTrue(calc.contains("{\"op\":\"help\"}"))
        assertTrue(calc.contains("{\"expr\":\"1\"}"))
        assertFalse(calc.contains("amap_route"))
        assertTrue(travel.contains("amap_route"))
        assertFalse(travel.contains("cas"))
        // 记录文件按插件 id 分文件，可被预览页直接打开。
        assertTrue(store.fileOf("calculator").isFile)
        assertTrue(store.fileOf("calculator").name.startsWith("calculator-"))
    }

    @Test
    fun `store trims oldest entries beyond limit`() {
        val dir = tempDir()
        val store = ToolTraceStore(dir, maxEntries = 2, maxChars = 10_000)
        (1..4).forEach { i ->
            store.append(
                "calculator",
                "理科人设与工具箱 · 工具调用记录",
                ToolTraceEntry(tool = "calc", arguments = "{\"n\":$i}", content = "{}", ok = true),
            )
        }
        val md = store.read("calculator", "理科人设与工具箱 · 工具调用记录")
        assertTrue(md.contains("\"n\":4"))
        assertTrue(md.contains("\"n\":3"))
        assertFalse("超出上限的旧记录应整条丢弃", md.contains("\"n\":1") || md.contains("\"n\":2"))
        assertEquals(2, Regex(Regex.escape(ToolTrace.ENTRY_MARKER)).findAll(md).count())
        // 抬头只保留一份，不在每次追加时叠加。
        assertEquals(1, Regex("^# 理科人设与工具箱 · 工具调用记录", RegexOption.MULTILINE).findAll(md).count())
    }

    @Test
    fun `store trims by total chars keeping at least the newest entry`() {
        val dir = tempDir()
        val store = ToolTraceStore(dir, maxEntries = 50, maxChars = 300)
        store.append(
            "calculator",
            "理科人设与工具箱 · 工具调用记录",
            ToolTraceEntry(tool = "calc", arguments = "{\"a\":1}", content = "{\"r\":1}", ok = true),
        )
        store.append(
            "calculator",
            "理科人设与工具箱 · 工具调用记录",
            ToolTraceEntry(
                tool = "cas",
                arguments = "{\"op\":\"simplify\"}",
                content = "{\"result\":\"" + "x".repeat(400) + "\"}",
                ok = true,
            ),
        )
        val md = store.read("calculator", "理科人设与工具箱 · 工具调用记录")
        assertTrue(md.contains("cas"))
        assertTrue("字数超限时旧记录被整条丢弃", !md.contains("{\"a\":1}"))
    }

    // ---- 分发回调 ----

    @Test
    fun `registry notify invoke passes arguments and full result`() = runBlocking {
        val registry = ToolRegistry()
        var captured: Triple<ToolCall, ToolResult, String>? = null
        registry.onInvoke = { call, result, pluginId -> captured = Triple(call, result, pluginId) }
        val big = "x".repeat(8000)
        registry.register(
            ToolSpec(name = "calc", description = "计算", parameters = kotlinx.serialization.json.buildJsonObject { }),
        ) { call -> ToolResult(call.id, call.name, """{"ok":true,"result":"$big"}""") }
        registry.dispatch(ToolCall("c1", "calc", """{"expr":"1+1"}"""), pluginId = "calculator")
        val (call, result, pluginId) = captured!!
        assertEquals("""{"expr":"1+1"}""", call.arguments)
        assertEquals("calculator", pluginId)
        assertEquals("""{"ok":true,"result":"$big"}""", result.content)
        assertTrue(result.ok)
    }

    /** 建一个临时目录，测试结束后由 JVM 临时目录清理。 */
    private fun tempDir(): File = Files.createTempDirectory("tool-trace-test").toFile()
}
