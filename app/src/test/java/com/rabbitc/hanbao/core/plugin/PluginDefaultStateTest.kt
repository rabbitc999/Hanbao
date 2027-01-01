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
                "anniversary", "calculator", "go", "gomoku", "language-boost",
                "rps", "travel-buddy", "web-search", "xiangqi",
            ),
            PluginManager.DEFAULT_ENABLED_PLUGINS,
        )
        val discovered = listOf("web-search", "travel-buddy", "calculator", "rps", "language-boost")
        val states = PluginManager.missingDefaultStates(emptyList(), discovered, { "1.0.0" }, 42L)
        assertEquals(discovered.toSet(), states.map { it.pluginId }.toSet())
        assertTrue(states.first { it.pluginId == "web-search" }.enabled)
        assertTrue(states.first { it.pluginId == "travel-buddy" }.enabled)
        assertTrue(states.first { it.pluginId == "calculator" }.enabled)
        assertTrue(states.first { it.pluginId == "rps" }.enabled)
        assertTrue(states.first { it.pluginId == "language-boost" }.enabled)
        assertTrue(states.all { it.version == "1.0.0" && it.installedAt == 42L })
    }

    @Test
    fun `升级首次收口按新白名单打开并只执行一次`() {
        val existing = listOf(
            PluginStateEntity("web-search", enabled = true, version = "1.0.0"),
            PluginStateEntity("calculator", enabled = false, version = "1.0.0"),
            PluginStateEntity("go", enabled = false, version = "1.0.0"),
        )
        val migrated = PluginManager.reconcileLegacyDefaults(2, existing)
        assertTrue(migrated.first { it.pluginId == "web-search" }.enabled)
        assertTrue(migrated.first { it.pluginId == "calculator" }.enabled)
        assertTrue(migrated.first { it.pluginId == "go" }.enabled)
        // 已经收口过就不再干预，用户之后手动关掉也保留。
        val closed = listOf(PluginStateEntity("calculator", enabled = false, version = "1.0.0"))
        assertFalse(PluginManager.reconcileLegacyDefaults(3, closed).single().enabled)
    }

    @Test
    fun `已有显式开关不被默认状态覆盖`() {
        val existing = listOf(
            PluginStateEntity("web-search", enabled = false, version = "1.0.0"),
            PluginStateEntity("rps", enabled = true, version = "1.0.0"),
        )
        val discovered = listOf("web-search", "travel-buddy", "rps", "language-boost")
        val defaults = PluginManager.missingDefaultStates(existing, discovered, { "2.0.0" }, 99L)
        assertEquals(setOf("travel-buddy", "language-boost"), defaults.map { it.pluginId }.toSet())
        assertTrue(defaults.first { it.pluginId == "travel-buddy" }.enabled)
        // 白名单已扩到全部内置插件，缺记录的内置插件都按默认打开
        assertTrue(defaults.first { it.pluginId == "language-boost" }.enabled)
        assertTrue((existing + defaults).first { it.pluginId == "web-search" }.enabled.not())
        assertTrue((existing + defaults).first { it.pluginId == "rps" }.enabled)
        // 白名单外的新插件（language-boost 现已进白名单，这里换个未收录的 id）默认关闭。
        val extra = PluginManager.missingDefaultStates(emptyList(), listOf("custom-x"), { "1.0.0" }, 1L)
        assertFalse(extra.single().enabled)
    }
}
