package com.rabbitc.hanbao.core.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** 伙伴能力名称互斥口径：重名追加从 2 开始的最小可用数字后缀。 */
class ProviderNamesTest {

    @Test
    fun `unique name stays unchanged when no conflict`() {
        assertEquals("DeepSeek", ProviderNames.unique("DeepSeek", listOf("OpenAI", "Kimi")))
        assertEquals("DeepSeek", ProviderNames.unique(" DeepSeek ", emptyList()))
        assertEquals("", ProviderNames.unique("   ", listOf("DeepSeek")))
    }

    @Test
    fun `duplicate name gets numeric suffix starting from two`() {
        assertEquals("DeepSeek2", ProviderNames.unique("DeepSeek", listOf("DeepSeek")))
        assertEquals("DeepSeek2", ProviderNames.unique("DeepSeek", listOf("deepseek")))
        assertEquals("DeepSeek3", ProviderNames.unique("DeepSeek", listOf("DeepSeek", "DeepSeek2")))
        // 只占用了 2 号以外的后缀时补最小空位，不用一直往后排
        assertEquals("DeepSeek2", ProviderNames.unique("DeepSeek", listOf("DeepSeek", "DeepSeek3")))
    }

    @Test
    fun `conflict check is case insensitive but keeps typed case`() {
        assertEquals("deepseek2", ProviderNames.unique("deepseek", listOf("DeepSeek")))
        assertEquals("DeepSeek2", ProviderNames.unique("DeepSeek", listOf("DEEPSEEK")))
    }
}
