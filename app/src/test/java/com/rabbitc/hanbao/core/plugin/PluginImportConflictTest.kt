package com.rabbitc.hanbao.core.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * 插件 id 冲突口径：系统内置插件不可导入、不可覆盖；用户插件同 id 需确认覆盖；
 * APK 升级把插件收进系统内置时，启动自动清理同 id 的旧用户导入副本。
 */
class PluginImportConflictTest {

    @Test
    fun `import conflict forbids builtin and asks before overwriting user plugin`() {
        val builtin = setOf("xiangqi", "go")
        val installed = setOf("my_custom", "xiangqi")

        assertNull(PluginInstaller.importConflict("new_plugin", builtin, installed))
        assertEquals(
            "系统已内置该插件（xiangqi），禁止导入",
            PluginInstaller.importConflict("xiangqi", builtin, installed),
        )
        assertEquals(
            "系统已内置该插件（xiangqi），禁止导入",
            PluginInstaller.importConflict("xiangqi", builtin, installed, overwrite = true),
        )
        assertEquals(
            "已存在同名插件（my_custom），请确认是否覆盖",
            PluginInstaller.importConflict("my_custom", builtin, installed),
        )
        assertNull(PluginInstaller.importConflict("my_custom", builtin, installed, overwrite = true))
    }

    @Test
    fun `startup cleanup finds user copies whose dir name or manifest id hits builtin`() {
        val builtin = setOf("xiangqi", "go", "gomoku")
        val userEntries = listOf(
            "xiangqi" to "xiangqi",            // 旧用户导入象棋包
            "rabbitc.go" to "go",              // 目录名带命名空间、manifest.id 命中内置
            "gomoku_custom" to "gomoku",       // 自定义目录名但 id 命中内置
            "my_custom" to "my_custom",        // 纯用户插件，保留
            "broken_dir" to null,              // manifest 损坏，保留
        )
        assertEquals(
            listOf("xiangqi", "rabbitc.go", "gomoku_custom"),
            PluginManager.conflictingUserIds(builtin, userEntries),
        )
    }
}
