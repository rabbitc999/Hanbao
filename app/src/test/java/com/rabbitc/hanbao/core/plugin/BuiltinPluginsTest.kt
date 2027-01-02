package com.rabbitc.hanbao.core.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 内置插件包完整性：manifest 能解析、声明的文件存在、设置类型合法。
 *
 * 这些校验放在 JVM 单测里，避免打包时才发现某个插件缺文件而静默加载失败。
 */
class BuiltinPluginsTest {
    // 插件源码真相源在项目根 plugins/；assets/plugins 是构建产物（release 下入口是字节码），
    // 单测校验的是入库源码的完整性，所以读真相源而不是 assets。工作目录为 app/ 模块。
    private val root = File("../plugins")
    private val expectedIds = setOf("web-search")
    // 主仓内置插件只保留联网搜索；理科人设与工具箱、出行服务、纪念日与待办、五子棋、
    // 语言增强包、象棋、围棋、石头剪刀布都已拆成独立仓库，通过 build-config.toml 的
    // 附加插件仓库按需注入。
    // 其余可选插件必须标记 optional，随 --all-plugin 才打包。
    private val optionalIds = emptySet<String>()

    // ---- 插件清单与入口完整性 ----

    @Test
    fun `plugin cap is raised to 512`() {
        assertEquals(512, PluginManager.MAX_PLUGINS)
        assertTrue("builtin plugins must all fit under the cap", expectedIds.size < PluginManager.MAX_PLUGINS)
    }

    @Test
    fun `system plugins cannot be uninstalled`() {
        // 守卫是纯函数：内置 id 一律拒绝，用户插件放行，空集合不误伤。
        assertFalse("builtin id must be rejected",
            PluginManager.uninstallAllowed(expectedIds.first(), expectedIds))
        assertTrue("user plugin must be allowed",
            PluginManager.uninstallAllowed("my_custom_plugin", expectedIds))
        assertTrue("nothing is builtin when the set is empty",
            PluginManager.uninstallAllowed("my_custom_plugin", emptySet()))
        // 全部系统插件一个都不能漏。
        expectedIds.forEach { id ->
            assertFalse("$id is a system plugin and must not be uninstallable",
                PluginManager.uninstallAllowed(id, expectedIds))
        }
    }

    @Test
    fun `only builtin plugins in expected set remain`() {
        val ids = root.listFiles { it.isDirectory }?.map { it.name }?.toSet().orEmpty()
        assertEquals(expectedIds, ids)
        assertFalse(File(root, "hello").exists())
        assertFalse(File(root, "tsundere").exists())
    }

    @Test
    fun `every manifest parses and declares existing files`() {
        expectedIds.forEach { id ->
            val dir = File(root, id)
            val manifest = PluginManifest.loadDir(dir)
            assertEquals(id, manifest.id)
            assertEquals("$id 的 optional 标记不符合默认包口径", id in optionalIds, manifest.optional)
            assertTrue("$id needs author", manifest.author.isNotBlank())
            assertTrue("$id needs authorId", manifest.authorId.isNotBlank())
            assertEquals("$id license", "LGPL-3.0-only", manifest.license)
            assertTrue(File(dir, manifest.entry).isFile)
            // 技能文档组：每一项都必须是包内真实存在的文件，避免 load_skill 时静默缺失。
            manifest.skill.forEach { name -> assertTrue("$id missing skill file $name", File(dir, name).isFile) }
            if (manifest.readme.isNotBlank()) assertTrue(File(dir, manifest.readme).isFile)
            manifest.moduleDependencies.forEach { dep ->
                dep.modules.forEach { rel ->
                    assertTrue("$id depends on missing module ${dep.plugin}/$rel", File(File(root, dep.plugin), rel).isFile)
                }
            }
            manifest.flattenSettings().forEach { def ->
                assertTrue("unknown setting type ${def.type} in $id", def.type in KNOWN_TYPES)
                if (def.type == "choice") {
                    assertTrue("choice needs options in $id", def.options.isNotEmpty())
                    // "显示|值" 映射不允许出现空的显示文本或空值。
                    def.options.forEach { option ->
                        val parts = option.split('|', limit = 2)
                        assertTrue("bad choice option '$option' in $id",
                            parts.all { it.isNotBlank() } && parts.size <= 2)
                    }
                }
            }
        }
    }

    @Test
    fun `only enhancement plugins declare roleScoped settings`() {
        val enhancementIds = emptySet<String>()
        expectedIds.forEach { id ->
            val manifest = PluginManifest.loadDir(File(root, id))
            assertEquals("$id 的 promptEnhancement 声明不符合口径", id in enhancementIds, manifest.promptEnhancement)
            val roleSettings = manifest.roleSettings()
            if (id in enhancementIds) {
                assertTrue("$id 必须有角色级设置", roleSettings.isNotEmpty())
            } else {
                assertTrue("$id 不应声明角色级设置", roleSettings.isEmpty())
            }
        }
    }

    // ---- 联网搜索 ----

    @Test
    fun `web search plugin is a thin bridge behind a system-only host capability`() {
        val dir = File(root, "web-search")
        val manifest = PluginManifest.loadDir(dir)
        assertEquals("web-search", manifest.id)
        assertTrue("web-search registers web_search", "web_search" in manifest.tools)
        assertTrue("must declare the system-only capability", "system:web_search" in manifest.permissions)
        assertTrue("must not bypass host with raw network permission",
            manifest.permissions.none { it.startsWith("network:") })
        assertTrue(skillGroupText(dir, manifest).isNotBlank())
        assertTrue(File(dir, manifest.readme).isFile)

        val lua = File(dir, "main.lua").readText(Charsets.UTF_8)
        assertTrue("must call host_web_search", lua.contains("host_web_search"))
        assertTrue("must not do HTTP itself", !lua.contains("host_http"))
        assertTrue("must not claim direct reply", !lua.contains("direct_reply"))
    }

    /** 把 manifest.skill 声明的文档按顺序拼成整组文本，供只校验内容的断言使用。 */
    private fun skillGroupText(dir: File, manifest: PluginManifest): String =
        manifest.skill.joinToString("\n\n") { File(dir, it).readText(Charsets.UTF_8) }

    companion object {
        val KNOWN_TYPES = setOf(
            "string", "text", "int", "number", "bool", "secret",
            "image", "date", "dateTime", "time", "choice", "enum",
        )
    }
}
