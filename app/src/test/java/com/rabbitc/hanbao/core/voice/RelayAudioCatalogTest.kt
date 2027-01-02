package com.rabbitc.hanbao.core.voice

import com.rabbitc.hanbao.core.ai.AiEndpointConfig
import com.rabbitc.hanbao.core.ai.RelayDetector
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 中转站语音清单解析、拉取与自动检测边界单测。 */
class RelayAudioCatalogTest {

    @Test
    fun parse_local_kokoro_voices_with_sids() {
        val raw = """
            {
              "data": {
                "ok": true,
                "asr": {"enabled": true, "mode": "upstream", "protocol": "deepseek_tools",
                        "model": "DeepSeek ASR", "languages": [], "ready": true},
                "tts": {"enabled": true, "mode": "local", "protocol": "openai_speech",
                        "model": "Kokoro", "format": "wav", "ready": true,
                        "voices": [
                          {"id": "zf_xiaoxiao", "label": "晓晓（女）", "sid": 47},
                          {"id": "zm_yunyang", "label": "云扬（男）", "sid": 52}
                        ]}
              }
            }
        """.trimIndent()
        val models = RelayAudioCatalog.parse(raw)
        assertEquals("Kokoro", models?.ttsModel)
        assertEquals("wav", models?.ttsFormat)
        assertTrue(models?.ttsReady == true)
        assertEquals("DeepSeek ASR", models?.asrModel)
        assertEquals(2, models?.ttsVoices?.size)
        assertEquals(RelayVoiceOption("zf_xiaoxiao", "晓晓（女）", 47), models?.ttsVoices?.first())
    }

    @Test
    fun parse_online_voices_and_degrade_safely() {
        val online = """{"data":{"tts":{"model":"","format":"wav","ready":true,
            "voices":[{"id":"stella","label":"海星（女声）"},{"id":"tide"}]}}}"""
        val models = RelayAudioCatalog.parse(online)
        assertEquals(2, models?.ttsVoices?.size)
        assertEquals("海星（女声）", models?.ttsVoices?.first()?.label)
        assertEquals("tide", models?.ttsVoices?.last()?.label)
        assertNull(models?.ttsVoices?.last()?.sid)

        assertNull(RelayAudioCatalog.parse("not json"))
        assertNull(RelayAudioCatalog.parse("{}"))
        assertEquals(
            0,
            RelayAudioCatalog.parse("""{"data":{"tts":{"voices":[{"label":"无 id"}]}}}""")?.ttsVoices?.size,
        )
    }

    @Test
    fun fetch_requires_relay_mode_or_detection_and_reuses_token() = runBlocking {
        val server = MockWebServer().apply { start() }
        try {
            val base = server.url("/").toString()
            val endpoint = AiEndpointConfig(
                baseUrl = base,
                model = "test-model",
                temperature = 0.7,
                maxOutputTokens = 0,
                apiKey = "relay-token",
            )
            // 既不是中转站模式、也没检测到，直接不发请求
            assertNull(RelayAudioCatalog.fetch(endpoint))
            assertEquals(0, server.requestCount)

            // 自动检测命中后按清单接口拉音色
            RelayDetector.markDetected(base)
            server.enqueue(
                MockResponse().setBody(
                    """{"data":{"tts":{"voices":[{"id":"stella","label":"海星"}]}}}""",
                ),
            )
            val models = RelayAudioCatalog.fetch(endpoint)
            assertEquals("stella", models?.ttsVoices?.first()?.id)
            val request = server.takeRequest()
            assertEquals("/relay/audio/models", request.path)
            assertEquals("Bearer relay-token", request.getHeader("Authorization"))

            // 缺 token 不发请求
            assertNull(RelayAudioCatalog.fetch(endpoint.copy(apiKey = "")))
            assertEquals(1, server.requestCount)

            // 显式中转站模式不依赖检测缓存，直接请求
            server.enqueue(
                MockResponse().setBody(
                    """{"data":{"tts":{"voices":[{"id":"alloy","label":"Alloy"}]}}}""",
                ),
            )
            val relayMode = endpoint.copy(baseUrl = server.url("/relay-mode").toString(), relay = true)
            val direct = RelayAudioCatalog.fetch(relayMode)
            assertEquals("alloy", direct?.ttsVoices?.first()?.id)
            assertEquals(2, server.requestCount)
        } finally {
            server.shutdown()
            RelayDetector.reset()
        }
    }

    @Test
    fun relay_detection_cache_controls_relay_flag() {
        assertFalse(RelayDetector.isRelay("http://10.105.226.49:8895"))
        // 任意地址都能登记为已检测中的中转站，不再限定私有网段
        RelayDetector.markDetected("http://10.105.226.49:8895")
        assertTrue(RelayDetector.isRelay("http://10.105.226.49:8895"))
        RelayDetector.markDetected("http://example.com:8895")
        assertTrue(RelayDetector.isRelay("http://example.com:8895"))
        RelayDetector.markDetected("https://relay.example.com/v1")
        assertTrue(RelayDetector.isRelay("https://relay.example.com/v1/chat/completions"))
        // 带凭证、占位符或非 http(s) 的地址永远不认
        assertFalse(RelayDetector.isRelay("http://user:pass@10.0.0.1:8895"))
        assertFalse(RelayDetector.isRelay("https://{WorkspaceId}.example.com"))
        assertFalse(RelayDetector.isRelay("/data/models/qwen.gguf"))
        RelayDetector.reset()
        assertFalse(RelayDetector.isRelay("http://10.105.226.49:8895"))
    }
}
