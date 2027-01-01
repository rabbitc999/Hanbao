package com.rabbitc.hanbao.core.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 技能文档组按工具选择：命名约定与拼接顺序是注入内容稳定的前提，改这里会影响模型看到的说明。 */
class PluginSkillsTest {

    private val files = listOf(
        "SKILL.md" to "共享规则",
        "SKILL.calc.md" to "calc 专属",
        "SKILL.run_lua.md" to "run_lua 专属",
    )

    // ---- 文件名解析 ----

    @Test
    fun `tool name comes only from SKILL tool md pattern`() {
        assertEquals("calc", PluginSkills.toolOf("SKILL.calc.md"))
        assertEquals("run_lua", PluginSkills.toolOf("SKILL.run_lua.md"))
        assertEquals("my-tool", PluginSkills.toolOf("SKILL.my-tool.md"))
        // 工具名匹配忽略大小写，但其它命名不算工具专属文档。
        assertEquals("Calc", PluginSkills.toolOf("SKILL.Calc.md"))
        assertNull(PluginSkills.toolOf("SKILL.md"))
        assertNull(PluginSkills.toolOf("SKILL..md"))
        assertNull(PluginSkills.toolOf("README.md"))
        assertNull(PluginSkills.toolOf("SKILL.calc.txt"))
    }

    // ---- 按工具拼接 ----

    @Test
    fun `for tool puts shared docs before its own doc`() {
        assertEquals("共享规则\n\ncalc 专属", PluginSkills.forTool("calc", files))
        assertEquals("共享规则\n\nrun_lua 专属", PluginSkills.forTool("run_lua", files))
    }

    @Test
    fun `for tool keeps shared docs when tool has no specific doc`() {
        val onlyShared = listOf("SKILL.md" to "共享规则")
        assertEquals("共享规则", PluginSkills.forTool("calc", onlyShared))
        // 工具专属文档缺失时不报错，退回共享规则，不能给模型空说明。
        assertEquals("共享规则", PluginSkills.forTool("unknown_tool", files))
    }

    @Test
    fun `for tool returns empty when no usable doc`() {
        assertEquals("", PluginSkills.forTool("calc", emptyList()))
        assertEquals("", PluginSkills.forTool("calc", listOf("SKILL.calc.md" to "  ")))
    }

    // ---- 共享文档（on_prompt 注入）----

    @Test
    fun `shared picks only non tool specific docs`() {
        assertEquals("共享规则", PluginSkills.shared(files))
    }

    @Test
    fun `shared falls back to whole group when no generic doc`() {
        val onlyTool = listOf(
            "SKILL.calc.md" to "calc 专属",
            "SKILL.run_lua.md" to "run_lua 专属",
        )
        assertEquals("calc 专属\n\nrun_lua 专属", PluginSkills.shared(onlyTool))
        assertEquals("", PluginSkills.shared(emptyList()))
    }
}
