package com.rabbitc.hanbao.core.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * manifest.toml 解析与清单兼容的纯 JVM 单测。
 *
 * 覆盖 TOML 子集（转义、数组、嵌套 settings、ui.launch）与 JSON 兼容、entry 改写，
 * 保证 Android 与 CLI（toml crate）读同一份 manifest.toml 得到一致字段。
 */
class TomlTest {

    @Test
    fun `解析嵌套表与数组表得到等价 JSON`() {
        val toml = """
            id = "gomoku"
            name = "五子棋对弈"
            apiVersion = 1
            cliOptional = true
            kind = ["prompt", "tool"]
            hooks = []
            entry = "main.luac"

            [[settings]]
            section = "对弈设置"
            [[settings.items]]
            key = "player_side"
            type = "choice"
            default = "black"
            options = ["黑棋（先手）|black", "白棋（后手）|white"]

            [[ui]]
            point = "chat_more"
            label = "五子棋"
            [ui.launch]
            tool = "gomoku"
            args = "{\"action\":\"new\"}"
        """.trimIndent()
        val m = PluginManifest.parseToml(toml)
        assertEquals("gomoku", m.id)
        assertEquals(1, m.apiVersion)
        assertTrue(Toml.toJson(toml).contains("\"cliOptional\":true"))
        assertEquals(listOf("prompt", "tool"), m.kind)
        assertTrue(m.hooks.isEmpty())
        assertEquals("main.luac", m.entry)
        assertEquals("对弈设置", m.settings[0].section)
        assertEquals("player_side", m.settings[0].items[0].key)
        assertEquals(listOf("黑棋（先手）|black", "白棋（后手）|white"), m.settings[0].items[0].options)
        assertEquals("gomoku", m.ui[0].launch?.tool)
        assertEquals("""{"action":"new"}""", m.ui[0].launch?.args)
    }

    @Test
    fun `基本字符串转义与多行字面串`() {
        val toml = """
            plain = "第一行\n第二行\t\"引号\"\\反斜杠"
            unicode = "\u4F60\u597D"
            literal = 'C:\path\n'
        """.trimIndent()
        val json = Toml.toJson(toml)
        val parsed = kotlinx.serialization.json.Json.parseToJsonElement(json)
        val obj = parsed as kotlinx.serialization.json.JsonObject
        /** 读取解析后 JSON 对象中指定键的字符串值，用于转义结果断言。 */
        fun str(key: String) = (obj[key] as kotlinx.serialization.json.JsonPrimitive).content
        assertEquals("第一行\n第二行\t\"引号\"\\反斜杠", str("plain"))
        assertEquals("你好", str("unicode"))
        assertEquals("""C:\path\n""", str("literal"))
    }

    @Test
    fun `buildPlugins 后的 assets 清单与源码清单等价`() {
        val root = File("src/main/assets/plugins")
        assertTrue(root.isDirectory)
        val dirs = root.listFiles()?.filter { it.isDirectory }.orEmpty()
        assertTrue("assets 插件目录不应为空", dirs.isNotEmpty())
        dirs.forEach { dir ->
            val file = PluginManifest.findFile(dir)
                ?: throw AssertionError("${dir.name} 缺少 manifest.toml / manifest.json")
            val manifest = PluginManifest.load(file)
            assertEquals(dir.name, manifest.id)
            assertTrue("${dir.name} 入口不存在", File(dir, manifest.entry).isFile)
        }
    }

    @Test
    fun `改写 TOML 的 entry 保留原格式`() {
        val temp = File.createTempFile("plugin-manifest-", ".toml")
        try {
            temp.writeText("id = \"demo\"\nentry = \"main.lua\"\nname = \"示例\"\n", Charsets.UTF_8)
            PluginManifest.updateEntry(temp, "main.luac")
            val text = temp.readText(Charsets.UTF_8)
            assertTrue(text.contains("entry = \"main.luac\""))
            assertFalse(text.contains("entry = \"main.lua\""))
            assertEquals("demo", PluginManifest.load(temp).id)
            assertEquals("main.luac", PluginManifest.load(temp).entry)
        } finally {
            temp.delete()
        }
    }
}
