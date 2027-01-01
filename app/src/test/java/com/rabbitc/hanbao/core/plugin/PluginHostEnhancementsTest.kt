package com.rabbitc.hanbao.core.plugin

import com.rabbitc.hanbao.core.data.db.AttachmentEntity
import com.rabbitc.hanbao.core.data.db.MessageEntity
import com.rabbitc.hanbao.core.tool.ToolCall
import com.rabbitc.hanbao.core.tool.ToolHandler
import com.rabbitc.hanbao.core.tool.ToolRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** 插件宿主级增强的纯 JVM 回归：只读历史 / 主动触发 / 系统能力 / 工具协议 / 日志脱敏。 */
class PluginHostEnhancementsTest {

    // ---- 会话历史只读 + 附件按需取回 ----

    @Test
    fun `history read stays in current conversation and strips system reminder`() {
        val messages = listOf(
            MessageEntity(1, 10L, "user", "今天天气如何"),
            MessageEntity(2, 10L, "assistant", "<system-reminder>机密上下文</system-reminder>晴朗"),
            MessageEntity(3, 10L, "tool", "plugin_usage"),
            MessageEntity(4, 11L, "user", "另一个会话的隐私"),
        )
        val ok = Json.parseToJsonElement(
            PluginHostData.historyRead("""{"conversation_id":10,"limit":10}""", messages, 10L),
        ).jsonObject
        assertEquals(true, ok["ok"]?.jsonPrimitive?.boolean)
        assertEquals(2, ok["returned"]?.jsonPrimitive?.int)
        val rows = ok["messages"]!!.jsonArray
        val contents = rows.map { it.jsonObject["content"]?.jsonPrimitive?.content }
        assertTrue(contents.contains("晴朗"))
        assertTrue(contents.contains("今天天气如何"))
        assertFalse(rows.toString().contains("system-reminder"))
        assertFalse(rows.toString().contains("另一个会话"))

        val cross = Json.parseToJsonElement(
            PluginHostData.historyRead("""{"conversation_id":11}""", messages, 10L),
        ).jsonObject
        assertEquals(false, cross["ok"]?.jsonPrimitive?.boolean)
    }

    @Test
    fun `history read supports query and bounded chars`() {
        val messages = (1..12).map { i ->
            MessageEntity(i.toLong(), 10L, "user", "第${i}条 天气记录")
        }
        val res = Json.parseToJsonElement(
            PluginHostData.historyRead("""{"limit":8,"query":"天气","max_chars":200}""", messages, 10L),
        ).jsonObject
        assertEquals(true, res["ok"]?.jsonPrimitive?.boolean)
        assertTrue((res["returned"]?.jsonPrimitive?.int ?: 99) <= 8)
        assertEquals(true, res["truncated"]?.jsonPrimitive?.boolean)
    }

    @Test
    fun `attachment read rejects other conversation and non image`() {
        val file = AttachmentEntity(id = 5, localPath = "/tmp/doc.pdf", mimeType = "application/pdf")
        val denied = Json.parseToJsonElement(
            PluginHostData.attachmentRead("""{"attachment_id":5}""", file, 11L, 10L),
        ).jsonObject
        assertEquals(false, denied["ok"]?.jsonPrimitive?.boolean)
        val noText = Json.parseToJsonElement(
            PluginHostData.attachmentRead("""{"attachment_id":5}""", file, 10L, 10L),
        ).jsonObject
        assertEquals(false, noText["ok"]?.jsonPrimitive?.boolean)
        assertTrue(noText["error"]?.jsonPrimitive?.content.orEmpty().contains("服务商"))
    }

    @Test
    fun `attachment read returns only one image slice per call`() {
        val dir = File(System.getProperty("java.io.tmpdir"), "plugin_slices_test")
        dir.mkdirs()
        val paths = (0 until 3).map { i ->
            val f = File(dir, "slice_$i.jpg")
            f.writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), i.toByte(), 0x01))
            f.absolutePath
        }
        val img = AttachmentEntity(
            id = 7, localPath = paths[0], mimeType = "image/jpeg",
            slicePaths = com.rabbitc.hanbao.core.files.AttachmentMedia.encodeSlicePaths(paths),
        )
        val res = Json.parseToJsonElement(
            PluginHostData.attachmentRead("""{"attachment_id":7,"slice":1}""", img, 10L, 10L),
        ).jsonObject
        assertEquals(true, res["ok"]?.jsonPrimitive?.boolean)
        assertEquals(3, res["total_slices"]?.jsonPrimitive?.int)
        assertEquals(1, res["slice_start"]?.jsonPrimitive?.int)
        assertEquals(1, res["slices"]!!.jsonArray.size)
        assertEquals(true, res["truncated"]?.jsonPrimitive?.boolean)
        dir.deleteRecursively()
    }

    // ---- 主动触发与条件提醒 ----

    @Test
    fun `trigger evaluator matches keyword daily idle and enforces cooldown`() {
        val candidates = listOf(
            PluginTriggerEvaluator.Candidate("a", PluginTrigger("t1", "keyword", "提醒")),
            PluginTriggerEvaluator.Candidate("a", PluginTrigger("t2", "daily", "09:00")),
            PluginTriggerEvaluator.Candidate("b", PluginTrigger("t3", "idle", "30")),
        )
        val fired = ConcurrentHashMap<String, Long>()
        val now = 1_700_000_000_000L
        val kw = PluginTriggerEvaluator.evaluate(
            candidates, PluginTriggerEvaluator.Request("keyword", text = "记得提醒我", nowMillis = now), fired,
        )
        assertEquals(1, kw.size)
        assertEquals("t1", kw[0].triggerId)
        // 冷却期内同触发器不重复命中
        assertTrue(
            PluginTriggerEvaluator.evaluate(
                candidates, PluginTriggerEvaluator.Request("keyword", text = "提醒", nowMillis = now + 60_000), fired,
            ).isEmpty(),
        )
        // 冷却过后再次命中
        assertEquals(
            1,
            PluginTriggerEvaluator.evaluate(
                candidates, PluginTriggerEvaluator.Request("keyword", text = "提醒", nowMillis = now + 31 * 60_000), fired,
            ).size,
        )
        val daily = PluginTriggerEvaluator.evaluate(
            candidates, PluginTriggerEvaluator.Request("daily", hour = 9, minute = 5, nowMillis = now), fired,
        )
        assertEquals(1, daily.size)
        assertEquals("t2", daily[0].triggerId)
        val idle = PluginTriggerEvaluator.evaluate(
            candidates, PluginTriggerEvaluator.Request("idle", idleMinutes = 45, nowMillis = now), fired,
        )
        assertEquals(1, idle.size)
        assertEquals("t3", idle[0].triggerId)
    }

    @Test
    fun `trigger declaration validates bounds`() {
        assertTrue(PluginTrigger("t", "keyword", "提醒").isValid)
        assertTrue(PluginTrigger("t", "daily", "23:59").isValid)
        assertTrue(PluginTrigger("t", "idle", "15").isValid)
        assertFalse(PluginTrigger("t", "idle", "5").isValid)
        assertFalse(PluginTrigger("t", "daily", "25:00").isValid)
        assertFalse(PluginTrigger("t", "unknown", "x").isValid)
    }

    // ---- 系统能力受控开放 ----

    @Test
    fun `system caps parse and rate limit`() {
        val now = 1_700_000_000_000L
        val store = ConcurrentHashMap<String, MutableList<Long>>()
        repeat(PluginSystemCaps.MAX_CALLS_PER_MINUTE) {
            assertTrue(PluginSystemCaps.allow("notify", "demo", now, store))
        }
        assertFalse(PluginSystemCaps.allow("notify", "demo", now + 1000, store))
        assertTrue(PluginSystemCaps.allow("share", "demo", now + 1000, store))
        assertTrue(PluginSystemCaps.allow("notify", "other", now + 1000, store))

        val notify = PluginSystemCaps.parseNotify("""{"title":"日程","message":"该出发了"}""")
        assertEquals("日程" to "该出发了", notify)
        assertEquals(null, PluginSystemCaps.parseNotify("""{"title":"空"}"""))
        val cal = PluginSystemCaps.parseCalendar(
            """{"title":"开会","begin_time":1700000000000,"end_time":1700003600000}""",
        )
        assertEquals("开会", cal?.title)
        assertEquals(null, PluginSystemCaps.parseCalendar("""{"title":"无时间"}"""))
        assertEquals(
            null,
            PluginSystemCaps.parseCalendar(
                """{"title":"跨度过长","begin_time":1000,"end_time":${1000L + 8 * 24 * 3600 * 1000L}}""",
            ),
        )
    }

    @Test
    fun `plugin notifier rate limits per plugin`() {
        val now = 1_700_000_000_000L
        val store = ConcurrentHashMap<String, MutableList<Long>>()
        repeat(PluginNotifier.MAX_PER_MINUTE) { assertTrue(PluginNotifier.allow("a", now, store)) }
        assertFalse(PluginNotifier.allow("a", now + 1000, store))
        assertTrue(PluginNotifier.allow("b", now + 1000, store))
    }

    // ---- 工具协议增强与日志脱敏 ----

    @Test
    fun `tool registry records duration and enforces timeout`() = runBlocking {
        val registry = ToolRegistry()
        val audits = mutableListOf<com.rabbitc.hanbao.core.tool.ToolAuditRecord>()
        registry.onAudit = { audits += it }
        registry.register(
            com.rabbitc.hanbao.core.tool.ToolSpec(
                name = "slow", description = "慢工具", parameters = Json.parseToJsonElement("{}").jsonObject,
            ),
            ToolHandler { delay(5_000); com.rabbitc.hanbao.core.tool.ToolResult("x", "slow", "ok") },
        )
        val result = registry.dispatch(ToolCall("c1", "slow", "{}", timeoutMs = 50L), "plugin_a")
        assertFalse(result.ok)
        assertTrue(result.timedOut)
        assertTrue(result.durationMs >= 40L)
        assertEquals(1, audits.size)
        assertEquals("plugin_a", audits[0].pluginId)
        assertTrue(audits[0].timedOut)
    }

    @Test
    fun `tool batch caps calls and audits every entry`() = runBlocking {
        val registry = ToolRegistry()
        val audits = mutableListOf<com.rabbitc.hanbao.core.tool.ToolAuditRecord>()
        registry.onAudit = { audits += it }
        val spec = com.rabbitc.hanbao.core.tool.ToolSpec(
            name = "echo", description = "回声", parameters = Json.parseToJsonElement("{}").jsonObject,
        )
        registry.register(spec, ToolHandler { call ->
            com.rabbitc.hanbao.core.tool.ToolResult(call.id, call.name, "ok")
        })
        val calls = (0 until ToolRegistry.MAX_BATCH_CALLS + 2).map {
            ToolCall("id$it", "echo", "{}")
        }
        val results = registry.dispatchBatch(calls) { "demo" }
        assertEquals(calls.size, results.size)
        assertTrue(results.take(ToolRegistry.MAX_BATCH_CALLS).all { it.ok })
        assertTrue(results.drop(ToolRegistry.MAX_BATCH_CALLS).all { !it.ok })
        assertEquals(calls.size, audits.size)
        assertTrue(audits.all { it.pluginId == "demo" })
    }

    @Test
    fun `log sanitizer masks secrets and data urls`() {
        val safe = PluginLogSanitizer.redact("key=sk-abcdefghijklmnop token=Bearer abcdef123456 img=data:image/png;base64,AAAA")
        assertFalse(safe.contains("abcdefghijklmnop"))
        assertFalse(safe.contains("abcdef123456"))
        assertFalse(safe.contains("AAAA"))
        assertTrue(safe.contains("***"))
    }
}
