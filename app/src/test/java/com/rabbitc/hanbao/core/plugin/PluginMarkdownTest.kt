package com.rabbitc.hanbao.core.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * 插件 README 轻量 Markdown 渲染测试。
 *
 * 重点守住标题与正文之间不多出空行，同时正文段落之间仍保留正常空行。
 */
class PluginMarkdownTest {
    @Test
    fun `blank line after heading does not add extra break`() {
        val html = PluginMarkdown.toHtml("# 围棋对弈插件\n\n19 路围棋人机对弈。\n")
        assertEquals("<p><b><big>围棋对弈插件</big></b></p>19 路围棋人机对弈。<br>", html)
        assertFalse(html.contains("</p><br>"))
    }

    @Test
    fun `blank line between body paragraphs keeps one break`() {
        val html = PluginMarkdown.toHtml("第一段\n\n第二段\n")
        assertEquals("第一段<br><br>第二段<br>", html)
    }

    @Test
    fun `consecutive blank lines collapse to one break`() {
        val html = PluginMarkdown.toHtml("第一段\n\n\n\n第二段\n")
        assertEquals("第一段<br><br>第二段<br>", html)
    }

    @Test
    fun `heading and inline formatting stay intact`() {
        val html = PluginMarkdown.toHtml("## 玩法\n\n- **提子** 与 `pass`\n")
        assertEquals("<p><b><big>玩法</big></b></p>• <b>提子</b> 与 <tt>pass</tt><br>", html)
    }
}
