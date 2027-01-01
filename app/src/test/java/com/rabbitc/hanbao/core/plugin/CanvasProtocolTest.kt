package com.rabbitc.hanbao.core.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** HTML 画布协议纯 JVM 回归：动作伪导航、白名单、CSP、状态清洗与资产约束。 */
class CanvasProtocolTest {

    @Test
    fun `canvas action roundtrip rejects oversize and malformed`() {
        val url = CanvasProtocol.encodeAction("""{"action":"tap","nx":0.5,"ny":0.25}""")!!
        assertTrue(url.startsWith("canvas://action?d="))
        val parsed = CanvasProtocol.parseCommand(url) as CanvasProtocol.Command.Action
        assertTrue(parsed.argsJson.contains("\"action\":\"tap\""))
        assertEquals(CanvasProtocol.Command.Close, CanvasProtocol.parseCommand("canvas://close"))
        assertNull(CanvasProtocol.parseCommand("https://example.com/x"))
        assertNull(CanvasProtocol.parseCommand("canvas://evil?d=e30"))
        assertNull(CanvasProtocol.encodeAction("{\"action\":\"${"x".repeat(3000)}\"}"))
    }

    @Test
    fun `canvas action roundtrip keeps urlsafe payloads with dash and underscore`() {
        // 中文参数编码成 base64url 后常带 - 或 _，曾经被错误地换成 + / 再交给 URL 解码器而整条丢掉。
        val payloads = listOf(
            """{"action":"run","tool":"metro_info","params":{"kind":"station","city":"深圳","query":"罗湖"}}""",
            """{"action":"run","tool":"metro_route","params":{"from":"体育西路","to":"增城广场","prefer":"时间最短","detail":true,"city":"广州"}}""",
            """{"action":"run","tool":"city_weather","params":{"city":"广州","days":3}}""",
        )
        for (payload in payloads) {
            val url = CanvasProtocol.encodeAction(payload)!!
            val encoded = url.substringAfter("d=")
            assertTrue(encoded.contains('-') || encoded.contains('_'))
            val parsed = CanvasProtocol.parseCommand(url) as CanvasProtocol.Command.Action
            assertEquals(payload, parsed.argsJson)
        }
    }

    @Test
    fun `webview host whitelist matches exact and wildcard only`() {
        val perms = listOf("ui:webview", "webview:api.open-meteo.com", "webview:*.example.com", "network:evil.com")
        assertTrue(CanvasProtocol.hostAllowed(perms, "api.open-meteo.com"))
        assertTrue(CanvasProtocol.hostAllowed(perms, "cdn.example.com"))
        assertTrue(CanvasProtocol.hostAllowed(perms, "example.com"))
        assertFalse(CanvasProtocol.hostAllowed(perms, "api.open-meteo.com.evil.com"))
        assertFalse(CanvasProtocol.hostAllowed(perms, "a.b.example.com"))
        assertFalse(CanvasProtocol.hostAllowed(perms, "evil.com"))
        assertEquals(listOf("api.open-meteo.com", "*.example.com"), CanvasProtocol.allowedDomains(perms))
    }

    @Test
    fun `csp restricts connect and img to declared domains`() {
        val csp = CanvasProtocol.cspFor(listOf("api.open-meteo.com", "*.example.com"))
        assertTrue(csp.contains("default-src 'none'"))
        assertTrue(csp.contains("https://api.open-meteo.com"))
        assertTrue(csp.contains("https://*.example.com"))
        assertTrue(CanvasProtocol.cspFor(emptyList()).contains("connect-src 'none'"))
    }

    @Test
    fun `html asset rejects external script frame and oversize`() {
        assertTrue(CanvasProtocol.htmlAllowed("<!doctype html><html><body><script>window.onState=function(){}</script></body></html>"))
        assertFalse(CanvasProtocol.htmlAllowed("""<script src="https://cdn.example.com/a.js"></script>"""))
        assertFalse(CanvasProtocol.htmlAllowed("""<iframe src="https://example.com"></iframe>"""))
        assertFalse(CanvasProtocol.htmlAllowed("x".repeat(CanvasProtocol.MAX_HTML_BYTES + 1)))
    }

    @Test
    fun `state script and sanitizer strip secrets`() {
        assertEquals(
            "window.onState && window.onState({\"ok\":true})",
            CanvasProtocol.stateScript("""{"ok":true}"""),
        )
        val safe = CanvasProtocol.sanitizeState("""{"note":"sk-abcdef123456 data:image/png;base64,AAAA"}""")!!
        assertFalse(safe.contains("sk-abcdef123456"))
        assertFalse(safe.contains("data:image/png"))
        assertNull(CanvasProtocol.sanitizeState("[1,2,3]"))
    }

    @Test
    fun `canvas action rate limiter allows 600 per minute and refills sliding window`() {
        assertEquals(600, CanvasProtocol.MAX_ACTIONS_PER_MINUTE)
        val limiter = CanvasProtocol.ActionRateLimiter(maxActions = 600)
        val start = 1_800_000_000_000L
        repeat(600) { assertTrue(limiter.allow(start + it)) }
        assertFalse(limiter.allow(start + 600))
        // 超过 60 秒后最旧记录滑出窗口，可继续放行动作
        assertTrue(limiter.allow(start + 60_001L))
    }
}
