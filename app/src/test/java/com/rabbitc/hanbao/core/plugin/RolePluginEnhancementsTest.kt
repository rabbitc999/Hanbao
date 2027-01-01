package com.rabbitc.hanbao.core.plugin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 角色级提示词增强设置的读写与 manifest 声明口径。
 *
 * 这些是纯函数，JVM 上直接校验：增强插件如何声明、模板默认值如何快照、
 * 单项写入会不会冲掉人格 JSON 的其它字段、角色总开关键缺省行为。
 */
class RolePluginEnhancementsTest {

    // ---- 清单声明 ----
    @Test
    fun `roleSettings flattens only roleScoped items in declaration order`() {
        val manifest = PluginManifest.parse(
            """{"id":"demo","name":"Demo","settings":[
                {"section":"通用","items":[
                    {"key":"global_a","type":"bool","default":"true"},
                    {"key":"role_a","type":"bool","default":"false","roleScoped":true}
                ]},
                {"section":"角色","items":[
                    {"key":"role_b","type":"choice","default":"温柔","options":["温柔","毒舌"],"roleScoped":true}
                ]}
            ]}""",
        )
        assertEquals(listOf("role_a", "role_b"), manifest.roleSettings().map { it.key })
        assertEquals(listOf("false", "温柔"), manifest.roleSettings().map { it.default })
        assertTrue(manifest.isRoleEnhancement.not())
        assertTrue(manifest.copy(promptEnhancement = true).isRoleEnhancement)
    }

    @Test
    fun `defaultsOf snapshots only declared enhancement plugins`() {
        val common = PluginManifest.parse("""{"id":"common","name":"Common","settings":[]}""")
        val enhanced = PluginManifest.parse(
            """{"id":"enh","name":"Enh","promptEnhancement":true,"settings":[
                {"key":"style","type":"choice","default":"温柔","options":["温柔"],"roleScoped":true},
                {"key":"intensity","type":"number","default":"3","roleScoped":true}
            ]}""",
        )
        val defaults = RolePluginEnhancements.defaultsOf(listOf(common, enhanced))
        assertEquals(setOf("enh"), defaults.keys)
        // 新角色默认关闭全部提示词增强，参数仍按 manifest 默认值快照。
        assertEquals("false", defaults["enh"]?.get(RolePluginEnhancements.ENABLED_KEY))
        assertEquals("温柔", defaults["enh"]?.get("style"))
        assertEquals("3", defaults["enh"]?.get("intensity"))
        val json = RolePluginEnhancements.writeAll("""{}""", defaults)
        assertFalse(RolePluginEnhancements.enabledOf(json, "enh"))
    }

    // ---- 角色设置读写 ----
    @Test
    fun `write preserves other personalityJson fields and merges settings`() {
        val base = """{"moodEnabled":false,"advisorProfile":"简历","plugin_enhancement":{"enh":{"style":"毒舌"}}}"""
        val first = RolePluginEnhancements.write(base, "enh", "intensity", "4")
        val root = Json.parseToJsonElement(first).jsonObject
        assertEquals("false", root["moodEnabled"]?.jsonPrimitive?.content)
        assertEquals("简历", root["advisorProfile"]?.jsonPrimitive?.content)
        val enh = root["plugin_enhancement"]?.jsonObject?.get("enh")?.jsonObject.orEmpty()
        assertEquals("毒舌", enh["style"]?.jsonPrimitive?.content)
        assertEquals("4", enh["intensity"]?.jsonPrimitive?.content)

        val second = RolePluginEnhancements.write(first, "other", "enabled", "true")
        val other = Json.parseToJsonElement(second).jsonObject
            .get("plugin_enhancement")?.jsonObject?.get("other")?.jsonObject.orEmpty()
        assertEquals("true", other["enabled"]?.jsonPrimitive?.content)
        assertEquals("毒舌", RolePluginEnhancements.valuesOf(second, "enh")["style"])
    }

    @Test
    fun `enabledOf defaults to on and respects explicit off`() {
        assertTrue(RolePluginEnhancements.enabledOf("""{}""", "language-boost"))
        assertTrue(RolePluginEnhancements.enabledOf("""{"plugin_enhancement":{"language-boost":{}}}""", "language-boost"))
        assertFalse(
            RolePluginEnhancements.enabledOf(
                """{"plugin_enhancement":{"language-boost":{"__enabled":"false"}}}""",
                "language-boost",
            ),
        )
    }

    @Test
    fun `malformed personalityJson degrades to empty without throwing`() {
        assertEquals(emptyMap<String, Map<String, String>>(), RolePluginEnhancements.of("not json"))
        assertEquals(emptyMap<String, String>(), RolePluginEnhancements.valuesOf("", "language-boost"))
        assertTrue(RolePluginEnhancements.enabledOf("not json", "language-boost"))
    }
}
