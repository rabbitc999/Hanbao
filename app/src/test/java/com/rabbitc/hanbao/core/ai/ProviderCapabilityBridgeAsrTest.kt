package com.rabbitc.hanbao.core.ai

import com.rabbitc.hanbao.core.data.AsrProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 语音识别能力推导：只走服务商能力桥接面，未知中转一律 fail-closed。 */
class ProviderCapabilityBridgeAsrTest {

    /** 构造带指定开关的端点，供 ASR 能力推导测试复用。 */
    private fun endpoint(
        baseUrl: String,
        speechRecognition: Boolean = true,
    ) = AiEndpointConfig(
        baseUrl = baseUrl,
        model = "test-model",
        temperature = 0.7,
        maxOutputTokens = 0,
        apiKey = "sk-test-secret-value",
        supportsSpeechRecognition = speechRecognition,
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
    fun `resolve asr supports trusted lan relay only`() {
        val relay = ProviderCapabilityBridge.resolveAsr(endpoint("http://192.168.1.5:8895/v1"))
        assertEquals(AsrProtocol.OPENAI_TRANSCRIPTIONS, relay?.protocol)
        assertEquals("http://192.168.1.5:8895/v1/audio/transcriptions", relay?.url)
        assertNull(ProviderCapabilityBridge.resolveAsr(endpoint("http://192.168.1.5:8895/v1", false)))
        // 公网 http 与带凭证地址仍 fail-closed
        assertNull(ProviderCapabilityBridge.resolveAsr(endpoint("http://8.8.8.8:8895/v1")))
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
