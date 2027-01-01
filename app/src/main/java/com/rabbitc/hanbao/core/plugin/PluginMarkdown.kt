package com.rabbitc.hanbao.core.plugin

import android.text.Spanned
import androidx.core.text.HtmlCompat

/**
 * 插件 README 的轻量 Markdown 渲染。
 *
 * 只支持插件介绍常用的标题、列表、粗体、行内代码与代码块；不加载图片、不执行 HTML，
 * 避免把插件包内容变成任意 UI 注入面。
 */
object PluginMarkdown {
    // ---- 渲染入口 ----
    /**
     * 渲染。
     * @param raw 原始输入
     */
    fun render(raw: String): Spanned =
        HtmlCompat.fromHtml(toHtml(raw), HtmlCompat.FROM_HTML_MODE_LEGACY)

    // ---- Markdown 转 HTML ----
    /**
     * 把轻量 Markdown 转成 HTML 字符串；单独抽出纯函数，便于 JVM 单测校验空行口径。
     *
     * 标题用 `<p>` 分段、正文行用 `<br>` 换行；空行只在上一行不是块级断行时补一个 `<br>`，
     * 避免标题与正文之间被 `<p>` 间距加 `<br>` 顶出多余空白。
     *
     * @param raw 原始 Markdown 文本
     * @return HTML 字符串
     */
    internal fun toHtml(raw: String): String = buildString {
        var inCode = false
        var blockBreak = false
        raw.trimEnd('\n', '\r').lineSequence().forEach { line ->
            when {
                line.trim().startsWith("```") -> {
                    inCode = !inCode
                    append("<br>")
                    blockBreak = true
                }
                inCode -> {
                    append("<tt>").append(escape(line)).append("</tt><br>")
                    blockBreak = false
                }
                line.startsWith("### ") -> {
                    append("<p><b>").append(inline(line.removePrefix("### "))).append("</b></p>")
                    blockBreak = true
                }
                line.startsWith("## ") -> {
                    append("<p><b><big>").append(inline(line.removePrefix("## "))).append("</big></b></p>")
                    blockBreak = true
                }
                line.startsWith("# ") -> {
                    append("<p><b><big>").append(inline(line.removePrefix("# "))).append("</big></b></p>")
                    blockBreak = true
                }
                line.startsWith("- ") || line.startsWith("* ") -> {
                    append("• ").append(inline(line.substring(2))).append("<br>")
                    blockBreak = false
                }
                line.isBlank() -> {
                    if (!blockBreak) {
                        append("<br>")
                        blockBreak = true
                    }
                }
                else -> {
                    append(inline(line)).append("<br>")
                    blockBreak = false
                }
            }
        }
    }

    // ---- 行内展开与转义 ----
    /**
     * 内联展开。
     * @param text 文本
     */
    private fun inline(text: String): String {
        var out = escape(text)
        out = out.replace(Regex("\\*\\*(.+?)\\*\\*"), "<b>$1</b>")
        out = out.replace(Regex("`(.+?)`"), "<tt>$1</tt>")
        return out
    }

    /**
     * 转义。
     * @param text 文本
     */
    private fun escape(text: String): String = buildString {
        text.forEach { ch ->
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                else -> append(ch)
            }
        }
    }
}
