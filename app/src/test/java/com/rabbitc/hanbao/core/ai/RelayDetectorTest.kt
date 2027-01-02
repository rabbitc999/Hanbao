package com.rabbitc.hanbao.core.ai

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** 中转站地址归一化与自动探测的单测。 */
class RelayDetectorTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        RelayDetector.reset()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        RelayDetector.reset()
    }

    /** 构造带密钥的端点，供探测测试复用。 */
    private fun endpoint(baseUrl: String, key: String = "relay-token") = AiEndpointConfig(
        baseUrl = baseUrl,
        model = "test-model",
        temperature = 0.7,
        maxOutputTokens = 0,
        apiKey = key,
    )

    // ---- 根地址归一化 ----

    @Test
    fun `relay root accepts any http or https host`() {
        assertEquals("http://192.168.1.5:8895", ProviderCapabilityBridge.relayRoot("http://192.168.1.5:8895/v1"))
        assertEquals("http://127.0.0.1:8895", ProviderCapabilityBridge.relayRoot("http://127.0.0.1:8895/"))
        assertEquals(
            "https://relay.example.com",
            ProviderCapabilityBridge.relayRoot("https://relay.example.com/v1/chat/completions"),
        )
        assertEquals("https://relay.example.com:8443", ProviderCapabilityBridge.relayRoot("https://relay.example.com:8443"))
        assertEquals("http://8.8.8.8:8895", ProviderCapabilityBridge.relayRoot("http://8.8.8.8:8895"))
    }

    @Test
    fun `relay root rejects credentialed placeholder or non http addresses`() {
        assertNull(ProviderCapabilityBridge.relayRoot("http://user:pass@10.0.0.1:8895"))
        assertNull(ProviderCapabilityBridge.relayRoot("https://{WorkspaceId}.cn-beijing.maas.aliyuncs.com"))
        assertNull(ProviderCapabilityBridge.relayRoot("ftp://10.0.0.1:21"))
        assertNull(ProviderCapabilityBridge.relayRoot(""))
        assertNull(ProviderCapabilityBridge.relayRoot("/data/models/qwen.gguf"))
    }

    // ---- 自动检测 ----

    @Test
    fun `detect probes relay status with bearer token and caches hit`() = runBlocking {
        val status = """{"data":{"ok":true,"llm":{"enabled":true},"asr":{"enabled":false},"tts":{"enabled":false}}}"""
        server.enqueue(MockResponse().setBody(status))
        val base = server.url("/v1").toString()
        assertFalse(RelayDetector.isRelay(base))

        assertTrue(RelayDetector.detect(endpoint(base)))
        assertTrue(RelayDetector.isRelay(base))
        val request = server.takeRequest()
        assertEquals("/relay/status", request.path)
        assertEquals("Bearer relay-token", request.getHeader("Authorization"))

        // 已命中的中转站常驻缓存，重复检测不再发请求
        assertTrue(RelayDetector.detect(endpoint(base)))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `detect rejects ordinary server and caches miss per token`() = runBlocking {
        server.enqueue(MockResponse().setBody("<html>not a relay</html>"))
        val base = server.url("/").toString()
        assertFalse(RelayDetector.detect(endpoint(base)))
        assertFalse(RelayDetector.isRelay(base))
        // 同一 token 的负结果在 TTL 内复用，不再打请求
        assertFalse(RelayDetector.detect(endpoint(base)))
        assertEquals(1, server.requestCount)
        // 换 token 重新探测
        server.enqueue(MockResponse().setBody("<html>not a relay</html>"))
        assertFalse(RelayDetector.detect(endpoint(base, key = "other-token")))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `detect is fail closed for blank token errors and catalog providers`() = runBlocking {
        val base = server.url("/").toString()
        assertFalse(RelayDetector.detect(endpoint(base, key = "")))
        assertEquals(0, server.requestCount)
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"code":"UNAUTHORIZED"}}"""))
        assertFalse(RelayDetector.detect(endpoint(base)))
        assertFalse(RelayDetector.isRelay(base))
        // 官方服务商不探测
        assertFalse(RelayDetector.detect(endpoint("https://api.deepseek.com/v1", key = "sk-test")))
        assertFalse(RelayDetector.isRelay("https://api.deepseek.com/v1"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `relay status shape requires ok flag and capability sections`() {
        assertTrue(RelayDetector.isRelayStatus("""{"data":{"ok":true,"llm":{},"asr":{},"tts":{}}}"""))
        assertFalse(RelayDetector.isRelayStatus("""{"data":{"ok":false,"llm":{},"asr":{},"tts":{}}}"""))
        assertFalse(RelayDetector.isRelayStatus("""{"data":{"ok":true,"llm":{}}}"""))
        assertFalse(RelayDetector.isRelayStatus("not json"))
        assertFalse(RelayDetector.isRelayStatus("""{"error":{"code":"UNAUTHORIZED"}}"""))
    }
}
