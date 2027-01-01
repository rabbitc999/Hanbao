package com.rabbitc.hanbao.core.export

import com.rabbitc.hanbao.core.companion.CustomConflict
import com.rabbitc.hanbao.core.companion.CustomTrait
import com.rabbitc.hanbao.core.companion.CustomTraitCatalog
import com.rabbitc.hanbao.core.companion.CustomTraitCategory
import com.rabbitc.hanbao.core.companion.SystemTraits
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 角色导入导出：自定义性格比对 / 自动新建（咸鱼2、咸鱼3…）与统一 JSON 往返。 */
class CharacterTransferTest {

    // ---- 测试夹具 ----

    /**
     * 构造导出文件里的性格标签定义，供导入比对测试使用。
     *
     * @param label 标签名
     * @param explanation 标签解释文案
     * @param examples 标签示例台词
     * @param conflicts 冲突标签名与原因的配对列表
     */
    private fun traitDef(
        label: String,
        explanation: String,
        examples: String,
        conflicts: List<Pair<String, String>> = emptyList(),
    ) = CharacterTransfer.ExportedTrait(
        category = "style",
        label = label,
        explanation = explanation,
        examples = examples,
        conflicts = conflicts.map { CharacterTransfer.ExportedConflict(it.first, it.second) },
    )

    /** 把若干自定义标签打包成本地标签目录，模拟用户已有配置。 */
    private fun catalogWith(vararg traits: CustomTrait) = CustomTraitCatalog(traits.toList())

    /**
     * 构造本地已存在的风格标签，用于与导入定义逐项比对。
     *
     * @param label 标签名，同时作为标识
     * @param expl 已有解释文案
     * @param examples 已有示例台词
     */
    private fun existingTrait(label: String, expl: String, examples: String) = CustomTrait(
        id = label,
        category = CustomTraitCategory.STYLE,
        label = label,
        explanation = expl,
        examples = examples,
    )

    /**
     * 构造含风格标签与好感度字段的角色档案 JSON。
     *
     * @param labels 风格标签名列表
     */
    private fun personality(vararg labels: String): JsonObject = buildJsonObject {
        put("styles", kotlinx.serialization.json.JsonArray(labels.map { JsonPrimitive(it) }))
        put("affinity", JsonPrimitive(80))
    }

    // ---- 自定义标签比对与自动改名 ----

    @Test
    fun `unknown custom trait is created as-is`() {
        val r = CharacterTransfer.reconcileTraits(
            personality("佛系"),
            listOf(traitDef("佛系", "不争不抢", "都行吧")),
            CustomTraitCatalog(),
        )
        assertEquals(listOf("佛系"), r.created)
        assertEquals(listOf("佛系"), r.personality["styles"]!!.jsonArray.map { it.jsonPrimitive.content })
        val created = r.catalog.traits.first { it.label == "佛系" }
        assertEquals("不争不抢", created.explanation)
        assertEquals("都行吧", created.examples)
    }

    @Test
    fun `mismatched custom trait creates suffixed trait and rewrites personality`() {
        val catalog = catalogWith(existingTrait("咸鱼", "B 描述", "B 示例"))
        val r = CharacterTransfer.reconcileTraits(
            personality("咸鱼"),
            listOf(traitDef("咸鱼", "A 描述", "A 示例")),
            catalog,
        )
        assertEquals(listOf("咸鱼2"), r.created)
        assertEquals(listOf("咸鱼2"), r.personality["styles"]!!.jsonArray.map { it.jsonPrimitive.content })
        val created = r.catalog.traits.first { it.label == "咸鱼2" }
        assertEquals("A 描述", created.explanation)
        assertEquals("A 示例", created.examples)
        // 原来的咸鱼定义不能被覆盖
        assertEquals("B 描述", r.catalog.traits.first { it.label == "咸鱼" }.explanation)
    }

    @Test
    fun `suffix keeps incrementing when 2 already exists`() {
        val catalog = catalogWith(
            existingTrait("咸鱼", "B 描述", "B 示例"),
            existingTrait("咸鱼2", "别的", "别的示例"),
        )
        val r = CharacterTransfer.reconcileTraits(
            personality("咸鱼"),
            listOf(traitDef("咸鱼", "A 描述", "A 示例")),
            catalog,
        )
        assertEquals(listOf("咸鱼3"), r.created)
        assertEquals(listOf("咸鱼3"), r.personality["styles"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `identical custom definition is reused without creating new trait`() {
        val catalog = catalogWith(existingTrait("咸鱼", "B 描述", "B 示例"))
        val r = CharacterTransfer.reconcileTraits(
            personality("咸鱼"),
            listOf(traitDef("咸鱼", "B 描述", "B 示例")),
            catalog,
        )
        assertTrue(r.created.isEmpty())
        assertEquals(1, r.catalog.traits.size)
        assertEquals(listOf("咸鱼"), r.personality["styles"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `examples and conflicts difference counts as mismatch`() {
        val catalog = catalogWith(existingTrait("咸鱼", "B 描述", "B 示例"))
        val r1 = CharacterTransfer.reconcileTraits(
            personality("咸鱼"),
            listOf(traitDef("咸鱼", "B 描述", "不一样示例")),
            catalog,
        )
        assertEquals(listOf("咸鱼2"), r1.created)

        val r2 = CharacterTransfer.reconcileTraits(
            personality("咸鱼"),
            listOf(traitDef("咸鱼", "B 描述", "B 示例", listOf("高冷" to "相反"))),
            catalog,
        )
        assertEquals(listOf("咸鱼2"), r2.created)

        val sameConflicts = catalogWith(
            CustomTrait(
                id = "x", category = CustomTraitCategory.STYLE, label = "咸鱼",
                explanation = "B 描述", examples = "B 示例",
                conflicts = listOf(CustomConflict("高冷", "相反")),
            ),
        )
        val r3 = CharacterTransfer.reconcileTraits(
            personality("咸鱼"),
            listOf(traitDef("咸鱼", "B 描述", "B 示例", listOf("高冷" to "相反"))),
            sameConflicts,
        )
        assertTrue(r3.created.isEmpty())
    }

    @Test
    fun `builtin definition matching reuses and mismatch creates custom clone`() {
        val b = SystemTraits.builtinConfigOf("黏人")!!
        val equal = CharacterTransfer.ExportedTrait(
            category = b.category.key, label = "黏人", explanation = b.explanation, examples = b.examples,
            conflicts = b.conflicts.map { CharacterTransfer.ExportedConflict(it.other, it.reason) },
        )
        val r1 = CharacterTransfer.reconcileTraits(personality("黏人"), listOf(equal), CustomTraitCatalog())
        assertTrue(r1.created.isEmpty())
        assertEquals(listOf("黏人"), r1.personality["styles"]!!.jsonArray.map { it.jsonPrimitive.content })

        val changed = traitDef("黏人", "寸步不离", "别走")
        val r2 = CharacterTransfer.reconcileTraits(personality("黏人"), listOf(changed), CustomTraitCatalog())
        assertEquals(listOf("黏人2"), r2.created)
        assertEquals(listOf("黏人2"), r2.personality["styles"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `renamed slider key is rewritten too`() {
        val personality = buildJsonObject {
            put("sliders", buildJsonObject {
                put("咸鱼程度", JsonPrimitive(60))
            })
        }
        val custom = CustomTrait(
            id = "s", category = CustomTraitCategory.SLIDER, label = "咸鱼程度",
            explanation = "B", examples = "B",
        )
        val imported = CharacterTransfer.ExportedTrait(
            category = "slider", label = "咸鱼程度", explanation = "A", examples = "A",
        )
        val r = CharacterTransfer.reconcileTraits(personality, listOf(imported), catalogWith(custom))
        assertEquals(listOf("咸鱼程度2"), r.created)
        val sliders = r.personality["sliders"]!!.jsonObject
        assertEquals(60, sliders["咸鱼程度2"]!!.jsonPrimitive.content.toInt())
    }

    // ---- 关系重置与导出文件往返 ----

    @Test
    fun `reset relation sets stranger and migrates legacy customNote`() {
        val p = buildJsonObject {
            put("relationKind", JsonPrimitive("LOVER"))
            put("affinity", JsonPrimitive(100))
            put("relationStability", JsonPrimitive(50))
            put("customNote", JsonPrimitive("老补充设定"))
            put("styles", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("黏人"))))
        }
        val r = CharacterTransfer.resetRelation(p)
        assertEquals("STRANGER", r["relationKind"]!!.jsonPrimitive.content)
        assertFalse(r.containsKey("affinity"))
        assertFalse(r.containsKey("relationStability"))
        assertFalse(r.containsKey("customNote"))
        assertEquals("老补充设定", r["longDoc"]!!.jsonPrimitive.content)
        assertTrue(r.containsKey("styles"))
    }

    @Test
    fun `json roundtrip uses shared camelCase fields and parses back`() {
        val file = CharacterTransfer.CharacterExportFile(
            exportedAt = 123L,
            options = CharacterTransfer.ExportOptions(includeMemory = true, includeRelation = false, includeName = true),
            character = CharacterTransfer.ExportedCharacter(
                name = "糖糖",
                personality = personality("咸鱼"),
                aiOverrideEnabled = true,
                aiTemperature = 0.8,
            ),
            customTraits = listOf(traitDef("咸鱼", "不争不抢", "都行")),
            memory = CharacterTransfer.ExportedMemory(
                summary = "核心信息点：喜欢猫",
                summaryCursor = 3,
                messages = listOf(CharacterTransfer.ExportedMessage("user", "你好", 10L)),
                moodEvents = listOf(CharacterTransfer.ExportedMoodEvent(10L, 0.2, 0.4, 0.0, "开心", "对方", "appraisal", 0, 0)),
            ),
        )
        val text = CharacterTransfer.encode(file)
        assertTrue(text.contains("\"includeMemory\""))
        assertTrue(text.contains("\"customTraits\""))
        assertTrue(text.contains("\"summaryCursor\""))
        assertTrue(text.contains("\"durationMin\""))
        val parsed = CharacterTransfer.parse(text)
        assertEquals("糖糖", parsed.character.name)
        assertEquals(true, parsed.options.includeMemory)
        assertEquals(false, parsed.options.includeRelation)
        assertEquals("咸鱼", parsed.customTraits.single().label)
        assertEquals(1, parsed.memory!!.messages.size)
        assertEquals("核心信息点：喜欢猫", parsed.memory!!.summary)
    }

    @Test
    fun `parse rejects wrong format and future version`() {
        val wrong = runCatching { CharacterTransfer.parse("{\"format\":\"other\",\"version\":1}") }
        assertTrue(wrong.isFailure)
        val future = runCatching { CharacterTransfer.parse("{\"format\":\"aicompanion.character\",\"version\":99}") }
        assertTrue(future.isFailure)
    }
}
