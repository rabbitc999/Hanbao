package com.rabbitc.hanbao.core.ai

import com.rabbitc.hanbao.core.data.TtsProtocol
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 语音合成能力推导：目录协议与中转站推导，未知中转一律 fail-closed。 */
class ProviderCapabilityBridgeTtsTest {

    @After
    fun tearDown() {
        RelayDetector.reset()
    }

    /** 构造带指定开关与音色的端点，供 TTS 能力推导测试复用。 */
    private fun endpoint(
        baseUrl: String,
        speechSynthesis: Boolean = true,
        ttsVoice: String = "",
        relay: Boolean = false,
    ) = AiEndpointConfig(
        baseUrl = baseUrl,
        model = "test-model",
        temperature = 0.7,
        maxOutputTokens = 0,
        apiKey = "sk-test-secret-value",
        supportsSpeechSynthesis = speechSynthesis,
        ttsVoice = ttsVoice,
        relay = relay,
    )

    @Test
    fun `resolve tts derives all catalog protocols`() {
        val deepseek = ProviderCapabilityBridge.resolveTts(endpoint("https://api.deepseek.com/v1"))
        assertEquals(TtsProtocol.DEEPSEEK_TOOLS, deepseek?.protocol)
        assertEquals("https://api.deepseek.com/v1/tools/tts", deepseek?.url)
        assertEquals("stella", deepseek?.defaultVoice)
        assertEquals(10_000, deepseek?.maxChars)

        val openai = ProviderCapabilityBridge.resolveTts(endpoint("https://api.openai.com/v1"))
        assertEquals(TtsProtocol.OPENAI_SPEECH, openai?.protocol)
        assertEquals("https://api.openai.com/v1/audio/speech", openai?.url)
        assertEquals("gpt-4o-mini-tts", openai?.model)

        val zhipu = ProviderCapabilityBridge.resolveTts(endpoint("https://open.bigmodel.cn/api/paas/v4"))
        assertEquals("https://open.bigmodel.cn/api/paas/v4/audio/speech", zhipu?.url)
        assertEquals("glm-tts", zhipu?.model)
        assertEquals(1_024, zhipu?.maxChars)

        val silicon = ProviderCapabilityBridge.resolveTts(endpoint("https://api.siliconflow.cn/v1"))
        assertEquals("https://api.siliconflow.cn/v1/audio/speech", silicon?.url)
        assertEquals("FunAudioLLM/CosyVoice2-0.5B", silicon?.model)

        val minimax = ProviderCapabilityBridge.resolveTts(endpoint("https://api.minimax.cn/v1"))
        assertEquals(TtsProtocol.MINIMAX_T2A, minimax?.protocol)
        assertEquals("https://api.minimax.cn/v1/t2a_v2", minimax?.url)

        val eleven = ProviderCapabilityBridge.resolveTts(
            endpoint("https://api.elevenlabs.io", ttsVoice = "voice_custom_01"),
        )
        assertEquals(TtsProtocol.ELEVENLABS_TTS, eleven?.protocol)
        assertEquals("https://api.elevenlabs.io/v1/text-to-speech/{voice}", eleven?.url)
        assertEquals("voice_custom_01", eleven?.defaultVoice)

        val dashscope = ProviderCapabilityBridge.resolveTts(
            endpoint("https://demo123.cn-beijing.maas.aliyuncs.com/compatible-mode/v1"),
        )
        assertEquals(TtsProtocol.DASHSCOPE_TTS, dashscope?.protocol)
        assertEquals(
            "https://demo123.cn-beijing.maas.aliyuncs.com/api/v1/services/audio/tts/SpeechSynthesizer",
            dashscope?.url,
        )
    }

    @Test
    fun `resolve tts accepts custom cloned voice and falls back on invalid characters`() {
        val custom = ProviderCapabilityBridge.resolveTts(
            endpoint("https://api.deepseek.com/v1", ttsVoice = "my_cloned_voice-01"),
        )
        assertEquals("my_cloned_voice-01", custom?.defaultVoice)

        val fallback = ProviderCapabilityBridge.resolveTts(
            endpoint("https://api.deepseek.com/v1", ttsVoice = "../evil?key="),
        )
        assertEquals("stella", fallback?.defaultVoice)
    }

    @Test
    fun `resolve tts supports detected relay on any host`() {
        RelayDetector.markDetected("http://192.168.1.5:8895")
        val relay = ProviderCapabilityBridge.resolveTts(
            endpoint("http://192.168.1.5:8895", ttsVoice = "alloy"),
        )
        assertEquals(TtsProtocol.OPENAI_SPEECH, relay?.protocol)
        assertEquals("http://192.168.1.5:8895/v1/audio/speech", relay?.url)
        assertEquals("alloy", relay?.defaultVoice)
        assertNull(ProviderCapabilityBridge.resolveTts(endpoint("http://192.168.1.5:8895", false)))

        // 公网 https 中转同样放行
        RelayDetector.markDetected("https://relay.example.com/v1")
        val publicRelay = ProviderCapabilityBridge.resolveTts(endpoint("https://relay.example.com/v1"))
        assertEquals("https://relay.example.com/v1/audio/speech", publicRelay?.url)
    }

    @Test
    fun `resolve tts supports explicit relay mode without checking address`() {
        val relay = ProviderCapabilityBridge.resolveTts(
            endpoint("https://somewhere.example.com/v1", relay = true),
        )
        assertEquals(TtsProtocol.OPENAI_SPEECH, relay?.protocol)
        assertEquals("https://somewhere.example.com/v1/audio/speech", relay?.url)
        assertNull(ProviderCapabilityBridge.resolveTts(endpoint("https://somewhere.example.com/v1", false, relay = true)))
        assertNull(ProviderCapabilityBridge.resolveTts(endpoint("https://user:pwd@relay.example.com/v1", relay = true)))
    }

    @Test
    fun `resolve tts is fail closed for undetected or credentialed relay addresses`() {
        assertNull(ProviderCapabilityBridge.resolveTts(endpoint("http://192.168.1.5:8895")))
        assertNull(ProviderCapabilityBridge.resolveTts(endpoint("http://8.8.8.8:8895")))
        RelayDetector.markDetected("http://192.168.1.5:8895")
        assertNull(ProviderCapabilityBridge.resolveTts(endpoint("http://user:pwd@192.168.1.5:8895")))
    }

    @Test
    fun `resolve tts is fail closed for disabled insecure placeholder or unconfigured endpoints`() {
        assertNull(ProviderCapabilityBridge.resolveTts(endpoint("https://api.deepseek.com/v1", false)))
        assertNull(ProviderCapabilityBridge.resolveTts(endpoint("http://api.deepseek.com/v1")))
        assertNull(ProviderCapabilityBridge.resolveTts(endpoint("https://user:pwd@api.deepseek.com/v1")))
        assertNull(ProviderCapabilityBridge.resolveTts(endpoint("https://proxy.example.com/v1")))
        assertNull(ProviderCapabilityBridge.resolveTts(endpoint("https://{WorkspaceId}.cn-beijing.maas.aliyuncs.com")))
        assertNull(ProviderCapabilityBridge.resolveTts(endpoint("https://dashscope.aliyuncs.com/compatible-mode/v1")))
        assertNull(ProviderCapabilityBridge.resolveTts(endpoint("https://api.elevenlabs.io")))
    }
}
