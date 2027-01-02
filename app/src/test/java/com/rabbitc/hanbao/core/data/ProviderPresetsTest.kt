package com.rabbitc.hanbao.core.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 内置服务商预设口径：全部是可用的 OpenAI 兼容端点、不带密钥且名称不重复，未知地址归入其它。 */
class ProviderPresetsTest {

    @Test
    fun `all presets are usable openai compatible endpoints`() {
        assertTrue(ProviderPresets.all.size >= 10)
        assertEquals("DeepSeek", ProviderPresets.all.first().name)

        val names = ProviderPresets.all.map { it.name }
        assertEquals(names.size, names.toSet().size)

        ProviderPresets.all.forEach { preset ->
            assertTrue("${preset.name}: baseUrl", preset.baseUrl.startsWith("https://"))
            assertTrue("${preset.name}: model", preset.defaultModel.isNotBlank())
            assertTrue(
                "${preset.name}: baseUrl 不应带完整端点",
                !preset.baseUrl.endsWith("/chat/completions"),
            )
        }
    }

    @Test
    fun `presets carry no secrets`() {
        ProviderPresets.all.forEach { preset ->
            assertTrue(
                "${preset.name}: 预设里不能带 Key",
                !preset.baseUrl.contains("sk-", ignoreCase = true),
            )
        }
    }

    @Test
    fun `other choice matches any non preset base url`() {
        assertEquals(ProviderPresets.all.size + 2, ProviderPresets.choices.size)
        assertEquals(ProviderPresets.OTHER_NAME, ProviderPresets.choices.last().name)

        assertEquals("DeepSeek", ProviderPresets.matchByBaseUrl("https://api.deepseek.com/").name)
        assertEquals("OpenAI", ProviderPresets.matchByBaseUrl(" https://api.openai.com/v1 ").name)
        assertEquals(ProviderPresets.OTHER_NAME, ProviderPresets.matchByBaseUrl("").name)
        assertEquals(
            ProviderPresets.OTHER_NAME,
            ProviderPresets.matchByBaseUrl("https://proxy.example.com/v1").name,
        )
        // 中转站地址不按 URL 猜模式，未选模式时仍归其他
        assertEquals(
            ProviderPresets.OTHER_NAME,
            ProviderPresets.matchByBaseUrl("http://192.168.1.5:8895").name,
        )
    }

    @Test
    fun `relay mode is a separate preset choice with its own protocol tag`() {
        assertEquals(ProviderPresets.all.size, ProviderPresets.choices.size - 2)
        assertEquals(ProviderPresets.RELAY_NAME, ProviderPresets.choices[ProviderPresets.all.size].name)
        assertEquals(ProviderPresets.RELAY_NAME, ProviderPresets.relay.name)
        assertTrue(ProviderPresets.relay.baseUrl.isEmpty())
        assertTrue(ProviderPresets.relay.defaultModel.isEmpty())
        assertEquals("RELAY", ProviderPresets.RELAY_PROTOCOL)
        assertEquals("憨包中转站", ProviderPresets.RELAY_NAME)

        assertTrue(ProviderPresets.isBuiltInChoiceName(""))
        assertTrue(ProviderPresets.isBuiltInChoiceName("DeepSeek"))
        assertTrue(ProviderPresets.isBuiltInChoiceName(ProviderPresets.OTHER_NAME))
        assertTrue(ProviderPresets.isBuiltInChoiceName(ProviderPresets.RELAY_NAME))
        assertFalse(ProviderPresets.isBuiltInChoiceName("我的中转站"))
    }
}
