package com.rabbitc.hanbao.core.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 构建期嵌入清单解析与路径安全边界单测。 */
class EmbeddedModelsTest {

    // ---- 清单解析 ----
    @Test
    fun parse_readsModelsProvidersAndDefault() {
        val raw = """
            {
              "version": 1,
              "defaultModel": "qwen35-0.8b",
              "models": [
                {
                  "id": "qwen35-0.8b",
                  "kind": "llm",
                  "title": "Qwen3.5-0.8B",
                  "files": [
                    {
                      "asset": "embedded_models/qwen35-0.8b/model.gguf",
                      "target": "local_llm/qwen35-0.8b/model.gguf",
                      "bytes": 532517120,
                      "sha256": "abc"
                    }
                  ]
                },
                { "id": "sensevoice", "kind": "asr", "files": [] }
              ],
              "providers": [
                {
                  "id": "embedded-deepseek",
                  "name": "DeepSeek",
                  "baseUrl": "https://api.deepseek.com/v1",
                  "model": "deepseek-chat",
                  "apiKey": "sk-test-placeholder-only",
                  "maxOutputTokens": 393216,
                  "isDefault": true,
                  "capabilities": { "speech_synthesis": true }
                }
              ]
            }
        """.trimIndent()
        val manifest = EmbeddedModels.parse(raw)
        assertEquals("qwen35-0.8b", manifest.defaultModel)
        assertEquals(2, manifest.models.size)
        assertEquals(532517120L, manifest.models.first().files.first().bytes)
        assertEquals(1, manifest.providers.size)
        val provider = manifest.providers.first()
        assertEquals(393216, provider.maxOutputTokens)
        assertTrue(provider.isDefault)
        assertTrue(provider.capabilities.speechSynthesis)
        assertFalse(provider.capabilities.vision)
    }

    @Test
    fun parse_malformedReturnsEmptyManifest() {
        val manifest = EmbeddedModels.parse("{not json")
        assertTrue(manifest.models.isEmpty())
        assertTrue(manifest.providers.isEmpty())
        assertNull(manifest.defaultModel.takeIf { it.isNotBlank() })
    }

    @Test
    fun parse_ignoresUnknownFields() {
        val manifest = EmbeddedModels.parse("""{"version": 2, "futureField": 1, "models": []}""")
        assertEquals(2, manifest.version)
        assertTrue(manifest.models.isEmpty())
    }

    // ---- 目标路径安全 ----
    @Test
    fun safeTargetPath_rejectsEscapeAndAbsolute() {
        assertEquals("local_llm/qwen35-0.8b/model.gguf", EmbeddedModels.safeTargetPath("local_llm/qwen35-0.8b/model.gguf"))
        assertNull(EmbeddedModels.safeTargetPath("../outside.gguf"))
        assertNull(EmbeddedModels.safeTargetPath("/abs/model.gguf"))
        assertNull(EmbeddedModels.safeTargetPath("a\\b.gguf"))
        assertNull(EmbeddedModels.safeTargetPath("a//b.gguf"))
        assertNull(EmbeddedModels.safeTargetPath(""))
    }
}
