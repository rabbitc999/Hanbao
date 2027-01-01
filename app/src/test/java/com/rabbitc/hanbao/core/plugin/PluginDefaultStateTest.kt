package com.rabbitc.hanbao.core.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 默认插件开关白名单与状态补齐（纯函数）；Android 侧默认启用全部内置插件，CLI 侧另有自己的一份精简白名单。 */
class PluginDefaultStateTest {

    @Test
    fun `默认启用全部内置插件`() {
        assertEquals(
            setOf(
                "anniversary", "gomoku", "language-boost", "web-search",
            ),
            PluginManager.DEFAULT_ENABLED_PLUGINS,
        )
        val discovered = listOf("web-search", "gomoku", "language-boost")
        val states = PluginManager.missingDefaultStates(emptyList(), discovered, { "1.0.0" }, 42L)
        assertEquals(discovered.toSet(), states.map { it.pluginId }.toSet())
        assertTrue(states.first { it.pluginId == "web-search" }.enabled)
        assertTrue(states.first { it.pluginId == "gomoku" }.enabled)
        assertTrue(states.first { it.pluginId == "language-boost" }.enabled)
        assertTrue(states.all { it.version == "1.0.0" && it.installedAt == 42L })
    }

    @Test
    fun `升级首次收口按新白名单打开并只执行一次`() {
        val existing = listOf(
            PluginStateEntity("web-search", enabled = true, version = "1.0.0"),
            PluginStateEntity("gomoku", enabled = false, version = "1.0.0"),
            PluginStateEntity("anniversary", enabled = false, version = "1.0.0"),
        )
        val migrated = PluginManager.reconcileLegacyDefaults(2, existing)
        assertTrue(migrated.first { it.pluginId == "web-search" }.enabled)
        assertTrue(migrated.first { it.pluginId == "gomoku" }.enabled)
        assertTrue(migrated.first { it.pluginId == "anniversary" }.enabled)
        // 已经收口过就不再干预，用户之后手动关掉也保留。
        val closed = listOf(PluginStateEntity("gomoku", enabled = false, version = "1.0.0"))
        assertFalse(PluginManager.reconcileLegacyDefaults(4, closed).single().enabled)
    }

    @Test
    fun `已有显式开关不被默认状态覆盖`() {
        val existing = listOf(
            PluginStateEntity("web-search", enabled = false, version = "1.0.0"),
            PluginStateEntity("gomoku", enabled = true, version = "1.0.0"),
        )
        val discovered = listOf("web-search", "gomoku", "anniversary", "language-boost")
        val defaults = PluginManager.missingDefaultStates(existing, discovered, { "2.0.0" }, 99L)
        assertEquals(setOf("anniversary", "language-boost"), defaults.map { it.pluginId }.toSet())
        assertTrue(defaults.first { it.pluginId == "anniversary" }.enabled)
        // 白名单已扩到全部内置插件，缺记录的内置插件都按默认打开
        assertTrue(defaults.first { it.pluginId == "language-boost" }.enabled)
        assertTrue((existing + defaults).first { it.pluginId == "web-search" }.enabled.not())
        assertTrue((existing + defaults).first { it.pluginId == "gomoku" }.enabled)
        // 白名单外的新插件（如附加插件仓库注入的插件）默认关闭。
        val extra = PluginManager.missingDefaultStates(emptyList(), listOf("custom-x"), { "1.0.0" }, 1L)
        assertFalse(extra.single().enabled)
    }
}
