package com.rabbitc.hanbao.core.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 服务商能力桥接：能力快照、脱敏与 Files API 推导的纯 JVM 回归。 */
class ProviderCapabilityBridgeTest {

    /**
     * 构造带指定能力开关的接口配置，供能力快照与文件解析校验测试复用。
     *
     * @param baseUrl 接口根地址，默认指向深度求索示例地址
     * @param vision 是否声明视觉能力
     * @param webSearch 是否声明联网搜索能力
     * @param fileParsing 是否声明文件解析能力
     * @param key 接口密钥，默认填充含敏感信息的测试值以验证脱敏
     */
    private fun endpoint(
        baseUrl: String = "https://api.deepseek.com/v1",
        vision: Boolean = false,
        webSearch: Boolean = false,
        fileParsing: Boolean = false,
        key: String = "sk-test-secret-value",
    ) = AiEndpointConfig(
        baseUrl = baseUrl,
        model = "deepseek-chat",
        temperature = 0.7,
        maxOutputTokens = 0,
        apiKey = key,
        supportsVision = vision,
        supportsWebSearch = webSearch,
        supportsFileParsing = fileParsing,
    )

    // ---- 能力快照与脱敏 ----

    @Test
    fun `snapshot combines declared flags with public catalog`() {
        val snap = ProviderCapabilityBridge.snapshot(
            endpoint(vision = true, webSearch = true, fileParsing = true),
        )
        assertTrue(snap.vision)
        assertTrue(snap.webSearch)
        assertTrue(snap.fileParsing)
        assertTrue(snap.balanceApi)
        assertEquals("https://api.deepseek.com/files", snap.filesApiUrl)
        assertTrue(snap.rechargeUrl.startsWith("https://"))
        assertTrue(snap.fileExtensions.contains("pdf"))
    }

    @Test
    fun `plugin snapshot never leaks key or endpoint`() {
        val json = ProviderCapabilityBridge.snapshot(
            endpoint(fileParsing = true),
        ).toJson()
        assertFalse(json.contains("sk-test-secret-value"))
        assertFalse(json.contains("api.deepseek.com"))
        assertFalse(json.contains("base_url"))
        assertFalse(json.contains("api_key"))
        assertTrue(json.contains("\"file_parsing\":true"))
        assertTrue(json.contains("\"files_api\":true"))
    }

    @Test
    fun `sanitize strips secrets and urls defensively`() {
        val raw = """{"ok":true,"note":"sk-abcdefghij https://api.example.com/v1 ks:ref123456"}"""
        val safe = ProviderCapabilityBridge.sanitizeSnapshotJson(raw)
        assertFalse(safe.contains("sk-abcdefghij"))
        assertFalse(safe.contains("ks:ref123456"))
        assertFalse(safe.contains("api.example.com"))
        assertTrue(safe.startsWith("""{"ok":true"""))
    }

    // ---- Files API 推导与校验 ----

    @Test
    fun `files url resolves known catalog and custom endpoints`() {
        assertEquals(
            "https://api.deepseek.com/files",
            ProviderCapabilityBridge.filesUrl("https://api.deepseek.com/v1"),
        )
        assertEquals(
            "https://api.openai.com/v1/files",
            ProviderCapabilityBridge.filesUrl("https://api.openai.com"),
        )
        assertEquals(
            "https://proxy.example.com/v1/files",
            ProviderCapabilityBridge.filesUrl("https://proxy.example.com/v1/chat/completions"),
        )
    }

    @Test
    fun `files url rejects insecure or credentialed endpoints`() {
        for (bad in listOf("http://api.example.com/v1", "https://user:pwd@api.example.com/v1")) {
            try {
                ProviderCapabilityBridge.filesUrl(bad)
                fail("应当拒绝非法地址：$bad")
            } catch (e: AiException.BadRequest) {
                assertTrue(e.message!!.isNotBlank())
            }
        }
    }

    @Test
    fun `purpose selects parsing for pdf and word, user_data for text and tables`() {
        assertEquals("text_recognition", ProviderCapabilityBridge.purposeFor("报告.pdf"))
        assertEquals("text_recognition", ProviderCapabilityBridge.purposeFor("合同.docx"))
        assertEquals("user_data", ProviderCapabilityBridge.purposeFor("笔记.txt"))
        assertEquals("user_data", ProviderCapabilityBridge.purposeFor("数据.xlsx"))
    }

    @Test
    fun `assert file parsing is fail closed`() {
        try {
            ProviderCapabilityBridge.assertFileParsing(endpoint(fileParsing = false), "报告.pdf")
            fail("未开启文件解析必须拒绝")
        } catch (e: AiException.BadRequest) {
            assertTrue(e.message!!.contains("服务商"))
        }
        try {
            ProviderCapabilityBridge.assertFileParsing(endpoint(fileParsing = true), "图片.png")
            fail("不支持的后缀必须拒绝")
        } catch (e: AiException.BadRequest) {
            assertTrue(e.message!!.contains("不支持"))
        }
        assertEquals(
            "text_recognition",
            ProviderCapabilityBridge.assertFileParsing(endpoint(fileParsing = true), "报告.pdf"),
        )
    }

    @Test
    fun `snapshot marks relay endpoint as balance capable but keeps file parsing fail closed`() {
        RelayDetector.reset()
        val relay = AiEndpointConfig(
            baseUrl = "http://192.168.1.5:8895",
            model = "local",
            temperature = 0.7,
            maxOutputTokens = 0,
            apiKey = "relay-token",
            supportsFileParsing = true,
        )
        // 未选中转站模式、也还没检测到时，不按中转站放行余额
        assertFalse(ProviderCapabilityBridge.snapshot(relay).balanceApi)
        // 自动检测命中后放行余额，文件识别仍是 fail-closed
        RelayDetector.markDetected(relay.baseUrl)
        val snap = ProviderCapabilityBridge.snapshot(relay)
        assertTrue(snap.balanceApi)
        assertFalse(snap.fileParsing)
        // 显式中转站模式不依赖检测缓存，任意地址直接放行
        RelayDetector.reset()
        val relayMode = relay.copy(baseUrl = "https://relay.example.com/v1", relay = true)
        assertTrue(ProviderCapabilityBridge.snapshot(relayMode).balanceApi)
        assertFalse(ProviderCapabilityBridge.snapshot(relayMode).fileParsing)
    }
}
