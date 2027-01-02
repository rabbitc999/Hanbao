package com.rabbitc.hanbao.core.ai

import com.rabbitc.hanbao.core.data.AsrProtocol
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 语音识别能力推导：目录协议与中转站推导，未知中转一律 fail-closed。 */
class ProviderCapabilityBridgeAsrTest {

    @After
    fun tearDown() {
        RelayDetector.reset()
    }

    /** 构造带指定开关的端点，供 ASR 能力推导测试复用。 */
    private fun endpoint(
        baseUrl: String,
        speechRecognition: Boolean = true,
        relay: Boolean = false,
    ) = AiEndpointConfig(
        baseUrl = baseUrl,
        model = "test-model",
        temperature = 0.7,
        maxOutputTokens = 0,
        apiKey = "sk-test-secret-value",
        supportsSpeechRecognition = speechRecognition,
        relay = relay,
    )

    @Test
    fun `resolve asr derives deepseek official tools endpoint`() {
        val asr = ProviderCapabilityBridge.resolveAsr(endpoint("https://api.deepseek.com/v1"))
        assertEquals(AsrProtocol.DEEPSEEK_TOOLS, asr?.protocol)
        assertEquals("https://api.deepseek.com/v1/tools/asr", asr?.url)
        assertEquals(8L * 1024 * 1024, asr?.maxBytes)
    }

    @Test
    fun `resolve asr derives openai compatible transcriptions endpoint`() {
        val asr = ProviderCapabilityBridge.resolveAsr(endpoint("https://api.openai.com/v1"))
        assertEquals(AsrProtocol.OPENAI_TRANSCRIPTIONS, asr?.protocol)
        assertEquals("https://api.openai.com/v1/audio/transcriptions", asr?.url)
    }

    @Test
    fun `resolve asr derives dashscope multimodal generation endpoint`() {
        val asr = ProviderCapabilityBridge.resolveAsr(
            endpoint("https://dashscope.aliyuncs.com/compatible-mode/v1"),
        )
        assertEquals(AsrProtocol.DASHSCOPE_AUDIO, asr?.protocol)
        assertEquals(
            "https://dashscope.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation",
            asr?.url,
        )
    }

    @Test
    fun `resolve asr supports detected relay on any host`() {
        RelayDetector.markDetected("http://192.168.1.5:8895/v1")
        val relay = ProviderCapabilityBridge.resolveAsr(endpoint("http://192.168.1.5:8895/v1"))
        assertEquals(AsrProtocol.OPENAI_TRANSCRIPTIONS, relay?.protocol)
        assertEquals("http://192.168.1.5:8895/v1/audio/transcriptions", relay?.url)
        assertNull(ProviderCapabilityBridge.resolveAsr(endpoint("http://192.168.1.5:8895/v1", false)))

        // 公网 https 中转同样放行
        RelayDetector.markDetected("https://relay.example.com")
        val public = ProviderCapabilityBridge.resolveAsr(endpoint("https://relay.example.com/v1"))
        assertEquals("https://relay.example.com/v1/audio/transcriptions", public?.url)
    }

    @Test
    fun `resolve asr supports explicit relay mode without checking address`() {
        val relay = ProviderCapabilityBridge.resolveAsr(
            endpoint("https://somewhere.example.com/v1", relay = true),
        )
        assertEquals(AsrProtocol.OPENAI_TRANSCRIPTIONS, relay?.protocol)
        assertEquals("https://somewhere.example.com/v1/audio/transcriptions", relay?.url)
        assertNull(ProviderCapabilityBridge.resolveAsr(endpoint("https://somewhere.example.com/v1", false, relay = true)))
        // 地址非法时中转站模式也 fail-closed
        assertNull(ProviderCapabilityBridge.resolveAsr(endpoint("https://user:pwd@relay.example.com/v1", relay = true)))
    }

    @Test
    fun `resolve asr is fail closed for undetected insecure credentialed or unknown endpoints`() {
        assertNull(ProviderCapabilityBridge.resolveAsr(endpoint("http://192.168.1.5:8895/v1")))
        assertNull(ProviderCapabilityBridge.resolveAsr(endpoint("http://8.8.8.8:8895/v1")))
        assertNull(ProviderCapabilityBridge.resolveAsr(endpoint("http://user:pwd@192.168.1.5:8895/v1")))
        RelayDetector.markDetected("http://192.168.1.5:8895")
        assertNull(ProviderCapabilityBridge.resolveAsr(endpoint("http://user:pwd@192.168.1.5:8895/v1")))
    }

    @Test
    fun `resolve asr is fail closed for disabled insecure credentialed or unknown endpoints`() {
        assertNull(ProviderCapabilityBridge.resolveAsr(endpoint("https://api.deepseek.com/v1", false)))
        assertNull(ProviderCapabilityBridge.resolveAsr(endpoint("http://api.deepseek.com/v1")))
        assertNull(ProviderCapabilityBridge.resolveAsr(endpoint("https://user:pwd@api.deepseek.com/v1")))
        assertNull(ProviderCapabilityBridge.resolveAsr(endpoint("https://proxy.example.com/v1")))
    }
}
