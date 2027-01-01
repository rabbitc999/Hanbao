package com.rabbitc.hanbao.core.relation

import com.rabbitc.hanbao.core.ai.AiPropertyOverride
import com.rabbitc.hanbao.ui.provider.ProviderEditActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1.6.7 三项功能的口径测试：
 * - 自定义关系（填文字，AI 无权改类型）；
 * - 角色级 AI 属性覆盖；
 * - 最大输出的 k 单位显示。
 */
class CustomRelationTest {

    // ---------- 自定义关系编解码 ----------

    @Test
    fun `custom kind encodes with prefix and decodes text`() {
        val encoded = RelationKind.encode(RelationKind.CUSTOM, "师徒")
        assertEquals("CUSTOM:师徒", encoded)
        assertEquals(RelationKind.CUSTOM, RelationKind.fromKey(encoded))
        assertEquals("师徒", RelationKind.customText(encoded))
    }

    @Test
    fun `custom label is capped at max chars`() {
        val encoded = RelationKind.encode(RelationKind.CUSTOM, "很长很长的自定义关系名称")
        assertEquals(RelationKind.CUSTOM_MAX, RelationKind.customText(encoded).length)
    }

    @Test
    fun `preset kind encodes to plain enum name`() {
        assertEquals("FRIEND", RelationKind.encode(RelationKind.FRIEND, "忽略的文字"))
        assertEquals("", RelationKind.customText("FRIEND"))
    }

    @Test
    fun `codec round trips custom label through personality json`() {
        val profile = RelationProfile(
            kind = RelationKind.CUSTOM,
            customLabel = "笔友",
        )
        val json = RelationCodec.write("{}", profile)
        assertTrue(json.contains("CUSTOM:笔友"))
        val read = RelationCodec.read(json)
        assertEquals(RelationKind.CUSTOM, read.kind)
        assertEquals("笔友", read.customLabel)
        assertEquals("笔友", read.displayKindLabel)
    }

    @Test
    fun `legacy kind values still decode`() {
        assertEquals(RelationKind.LOVER, RelationKind.fromKey("LOVER"))
        assertEquals(RelationKind.STRANGER, RelationKind.fromKey("garbage"))
        assertEquals("陌生人", RelationKind.labelOf(null))
        assertEquals("师徒", RelationKind.labelOf("CUSTOM:师徒"))
    }

    // ---------- 自定义关系：只允许用户设定 ----------

    @Test
    fun `AI cannot change custom kind`() {
        val current = RelationProfile(kind = RelationKind.CUSTOM, customLabel = "师徒")
        val directive = RelationDirective(kind = RelationKind.LOVER, reason = "想在一起")
        val (updated, note) = RelationRules.apply(current, directive, RelationPolicy())

        assertEquals(RelationKind.CUSTOM, updated.kind)
        assertEquals("师徒", updated.customLabel)
        assertTrue(note.contains("自定义关系"))
    }

    @Test
    fun `AI cannot turn another kind into custom`() {
        val current = RelationProfile(kind = RelationKind.FRIEND)
        val directive = RelationDirective(kind = RelationKind.CUSTOM, reason = "换个叫法")
        val (updated, _) = RelationRules.apply(current, directive, RelationPolicy())
        assertEquals(RelationKind.FRIEND, updated.kind)
    }

    @Test
    fun `prompt kinds exclude custom so AI never tries to set it`() {
        val text = RelationCodec.directiveInstruction(
            policy = RelationPolicy(allowKindChange = true),
        )
        assertFalse("AI 的可选关系里不能有 CUSTOM", text.contains("CUSTOM"))
    }

    // ---------- 角色单一 AI 属性 ----------

    @Test
    fun `character properties apply directly without provider values`() {
        val r = AiPropertyOverride.resolve(temperature = 0.4, thinkingMode = 2)
        assertEquals(0.4, r.temperature, 0.0001)
        assertEquals(2, r.thinkingMode)
    }

    @Test
    fun `legacy minus one falls back to character defaults`() {
        val r = AiPropertyOverride.resolve(temperature = -1.0, thinkingMode = -1)
        assertEquals(0.8, r.temperature, 0.0001)
        assertEquals(0, r.thinkingMode)
    }

    @Test
    fun `legacy explicit thinking off normalizes to zero`() {
        val r = AiPropertyOverride.resolve(temperature = 0.7, thinkingMode = 1)
        assertEquals(0.7, r.temperature, 0.0001)
        assertEquals(0, r.thinkingMode)
    }

    @Test
    fun `character temperature is clamped to valid range`() {
        val r = AiPropertyOverride.resolve(temperature = 9.9, thinkingMode = 2)
        assertEquals(2.0, r.temperature, 0.0001)
        assertEquals(2, r.thinkingMode)
    }

    // ---------- 最大输出 k 单位 ----------

    @Test
    fun `tokens under one thousand shown raw`() {
        assertEquals("256", ProviderEditActivity.format(256))
        assertEquals("1000", ProviderEditActivity.format(1000))
    }

    @Test
    fun `tokens over one thousand shown in k`() {
        assertEquals("2k", ProviderEditActivity.format(2048))
        assertEquals("1.5k", ProviderEditActivity.format(1500))
        assertEquals("400k", ProviderEditActivity.format(400000))
    }
}
