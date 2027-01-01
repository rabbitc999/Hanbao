package com.rabbitc.hanbao.core.plugin

// ---- 技能文档组解析与按工具选择 ----
/**
 * 插件技能文档组（manifest.skill）的命名约定与选择规则。
 *
 * 一个插件可能有多个工具，共享规则放 SKILL.md，工具专属说明放 SKILL.<工具名>.md：
 * - load_skill 或参数不合法时，按工具名取共享文档 + 对应工具文档，避免把整组都塞给模型；
 * - on_prompt 的 inject_skill 只注入共享文档（不匹配 SKILL.<工具名>.md 的条目）。
 * 规则集中在这里做纯函数，Android 宿主与单测共用，不依赖文件系统。
 */
object PluginSkills {

    /** 共享技能文档的默认文件名；没有工具专属文件时所有工具都落到它。 */
    const val SHARED_FILE = "SKILL.md"

    /** 工具专属文件名：SKILL.<工具名>.md，工具名只允许字母数字、下划线与连字符。 */
    private val TOOL_FILE = Regex("^SKILL\\.([A-Za-z0-9_-]+)\\.md$", RegexOption.IGNORE_CASE)

    /**
     * 从文件名解析工具名：SKILL.calc.md 返回 calc，SKILL.md 或其它命名返回 null。
     * @param fileName 插件包内的文件名（不含目录）
     */
    fun toolOf(fileName: String): String? =
        TOOL_FILE.matchEntire(fileName.trim())?.groupValues?.getOrNull(1)

    /**
     * 取某个工具要注入的完整说明：共享文档在前，工具专属文档在后，空文档跳过。
     *
     * @param toolName 工具名
     * @param files 已按 manifest.skill 顺序读出的文件名与正文
     * @return 拼接后的 Markdown；完全没有可用文档时返回空串
     */
    fun forTool(toolName: String, files: List<Pair<String, String>>): String {
        val shared = files.filter { toolOf(it.first) == null }
            .mapNotNull { it.second.trim().takeIf(String::isNotEmpty) }
        val specific = files.firstOrNull { toolOf(it.first) == toolName }
            ?.second?.trim()?.takeIf(String::isNotEmpty)
        val parts = buildList {
            addAll(shared)
            if (specific != null) add(specific)
        }
        return parts.joinToString("\n\n")
    }

    /**
     * 取共享说明：供 on_prompt 的 inject_skill 注入。
     *
     * 只挑非工具专属的条目（通常是 SKILL.md）；整组都写成工具专属文件时退回按顺序拼接整组，
     * 避免 prompt 类插件因命名写法拿不到任何说明。
     *
     * @param files 已按 manifest.skill 顺序读出的文件名与正文
     * @return 拼接后的 Markdown；没有正文时返回空串
     */
    fun shared(files: List<Pair<String, String>>): String {
        val generic = files.filter { toolOf(it.first) == null }
        val picked = if (generic.isNotEmpty()) generic else files
        return picked.mapNotNull { it.second.trim().takeIf(String::isNotEmpty) }
            .joinToString("\n\n")
    }
}
