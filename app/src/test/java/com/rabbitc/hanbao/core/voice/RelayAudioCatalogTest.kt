package com.rabbitc.hanbao.core.voice

import com.rabbitc.hanbao.core.ai.ProviderCapabilityBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 中转站语音清单解析与可信地址边界单测。 */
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
        assertEquals(0, RelayAudioCatalog.parse("""{"data":{"tts":{"voices":[{"label":"无 id"}]}}}""")
            ?.ttsVoices?.size)
    }

    @Test
    fun only_trusted_lan_relay_is_allowed() {
        assertTrue(ProviderCapabilityBridge.isTrustedRelay("http://10.105.226.49:8895"))
        assertTrue(ProviderCapabilityBridge.isTrustedRelay("http://127.0.0.1:8895"))
        assertTrue(ProviderCapabilityBridge.isTrustedRelay("http://192.168.1.8:8895"))
        assertFalse(ProviderCapabilityBridge.isTrustedRelay("https://api.deepseek.com/v1"))
        assertFalse(ProviderCapabilityBridge.isTrustedRelay("http://example.com:8895"))
        assertFalse(ProviderCapabilityBridge.isTrustedRelay("http://user:pass@10.0.0.1:8895"))
    }
}
