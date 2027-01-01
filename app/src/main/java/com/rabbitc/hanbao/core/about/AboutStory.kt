package com.rabbitc.hanbao.core.about

/**
 * `assets/about/story.md` 的最小 Markdown 解析，只服务关于页 → 作者的故事这一篇。
 *
 * 支持的语法就是这一篇用到的那些：
 * - `# 标题` / `## 一`（这篇的小节只有编号，没有标题名）
 * - 段落（一行一段，段内不换行）
 * - `- 列表项`
 * - ` ``` ` 围起来的代码块（保留缩进）
 * - `---` 分隔线
 * - `> 引用`（结尾的署名）
 *
 * 刻意不引第三方 Markdown 库：这篇是固定的、随包发布的资产，语法稳定，
 * 自己解析比为一个文件拉一个依赖划算；同时是纯 Kotlin，JVM 上能直接单测。
 */
object AboutStory {

    // ---- 文档块定义 ----
    /** 解析后的文档块；每个子类对应一种 Markdown 元素。 */
    sealed class Block {
        /** `# 陪你说话的那一个` */
        data class Title(val text: String) : Block()

        /** `## 一` —— 这篇的小节只有编号。 */
        data class Heading(val num: String) : Block()

        /** 普通段落，一行一段。 */
        data class Para(val text: String) : Block()

        /** 无序列表项。 */
        data class Bullet(val text: String) : Block()

        /** 围栏代码块，按行保留原始缩进。 */
        data class Code(val lines: List<String>) : Block()

        /** `---` */
        data object Rule : Block()

        /** `> 署名` */
        data class Sign(val text: String) : Block()
    }

    // ---- Markdown 解析 ----
    private const val FENCE = "```"

    /**
     * 解析。
     * @param md Markdown 文本
     */
    fun parse(md: String): List<Block> {
        val lines = md.lines()
        val out = ArrayList<Block>()
        var i = 0
        while (i < lines.size) {
            val t = lines[i].trim()
            i++
            when {
                t.isEmpty() -> Unit
                t.startsWith(FENCE) -> {
                    val body = ArrayList<String>()
                    // 代码块内部只做行尾裁切，左侧缩进要留住，不然代码就对不齐了
                    while (i < lines.size && !lines[i].trim().startsWith(FENCE)) {
                        body.add(lines[i].trimEnd())
                        i++
                    }
                    if (i < lines.size) i++   // 吃掉收尾的 ```
                    // 收尾 ``` 前那行空行（以及围栏没闭合时文件末尾的空行）不是内容
                    while (body.isNotEmpty() && body.last().isBlank()) body.removeAt(body.lastIndex)
                    out.add(Block.Code(body))
                }
                t == "---" || t == "***" -> out.add(Block.Rule)
                t.startsWith("# ") -> out.add(Block.Title(t.removePrefix("# ").trim()))
                t.startsWith("## ") -> out.add(Block.Heading(t.removePrefix("## ").trim()))
                t.startsWith("- ") -> out.add(Block.Bullet(t.removePrefix("- ").trim()))
                t.startsWith("> ") -> out.add(Block.Sign(t.removePrefix("> ").trim()))
                else -> out.add(Block.Para(t))
            }
        }
        return out
    }

    // ---- 卡片摘要 ----
    /**
     * 关于页卡片上的摘要：取开头几段拼起来，交给布局去截行（`maxLines="5"`）。
     *
     * 取段而不是硬截字符，是为了卡片上读起来还是一句完整的话；
     * 也不在这里补省略号——省略号由 `ellipsize="end"` 在真正溢出时画。
     */
    fun preview(blocks: List<Block>, maxParas: Int = 6): String =
        blocks.filterIsInstance<Block.Para>().take(maxParas).joinToString("") { it.text }
}
