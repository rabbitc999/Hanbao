package com.rabbitc.hanbao.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.method.LinkMovementMethod
import android.view.View
import android.widget.TextView
import android.widget.Toast
import com.rabbitc.hanbao.core.files.LatexInlineNormalizer
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.LinkResolver
import io.noties.markwon.Markwon
import io.noties.markwon.MarkwonConfiguration
import io.noties.markwon.ext.latex.JLatexMathPlugin
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.inlineparser.MarkwonInlineParserPlugin

/**
 * 应用内统一的 Markdown 渲染入口。
 *
 * 插件详情页 README、聊天附件预览的 md 与关于页的故事共用同一套 Markwon 配置：标题、
 * 列表、表格、行内代码、代码块、链接与 LaTeX 公式都交给 Markwon，不再各写一个只认部分
 * 语法的手写解析。行内公式先经 [LatexInlineNormalizer] 把 `$...$` 归一化成 Markwon
 * 认识的 `$$...$$`；公式字号在创建渲染器时固定为目标 TextView 的 textSize，所以按字号
 * 缓存实例，同一字号只 build 一次。
 *
 * 链接只放行 http / https：其它协议（javascript、file、content 等）点了不做任何事，
 * 防止插件 README 借助点击跳到本地或私有协议。正文不是可选择文本时由本入口设上
 * LinkMovementMethod，链接才点得动；开了 textIsSelectable 的正文（附件预览）保留
 * 文本选择，不覆盖 movementMethod。链接颜色由布局里的 textColorLink 决定。
 */
object MarkdownRenderer {

    // ---- 渲染器缓存 ----
    /** 按公式字号（px）缓存 Markwon 实例；用 Application Context 构建，避免持有 Activity。 */
    private val renderers = HashMap<Float, Markwon>()

    // ---- 渲染入口 ----
    /**
     * 把 Markdown 渲染到目标 TextView；渲染异常时退回原文，至少不白屏。
     *
     * @param view 目标正文视图，调用方负责字号、行距与宽度
     * @param raw 原始 Markdown 文本
     */
    fun render(view: TextView, raw: String) {
        // 可选择正文不覆盖 movementMethod，否则长按选字会失效
        if (!view.isTextSelectable) {
            view.movementMethod = LinkMovementMethod.getInstance()
        }
        val markwon = markwonFor(view.context, view.textSize)
        runCatching { markwon.setMarkdown(view, LatexInlineNormalizer.normalize(raw)) }
            .onFailure { view.text = raw }
    }

    // ---- 渲染器构建 ----
    /**
     * 取指定公式字号的 Markwon 实例，没有就现建并缓存。
     *
     * @param context 任意 Context，内部转 Application Context
     * @param textSizePx 公式文字大小（px）
     */
    @Synchronized
    private fun markwonFor(context: Context, textSizePx: Float): Markwon =
        renderers.getOrPut(textSizePx) { build(context.applicationContext, textSizePx) }

    /**
     * 构建统一配置的 Markwon：表格、行内解析（`$...$` 公式需要）、LaTeX 公式与受限链接解析。
     *
     * @param context Application Context
     * @param textSizePx 公式文字大小（px）
     */
    private fun build(context: Context, textSizePx: Float): Markwon =
        Markwon.builder(context)
            .usePlugin(TablePlugin.create(context))
            .usePlugin(MarkwonInlineParserPlugin.create())
            .usePlugin(
                JLatexMathPlugin.create(textSizePx) { builder ->
                    builder.inlinesEnabled(true)
                },
            )
            .usePlugin(object : AbstractMarkwonPlugin() {
                override fun configureConfiguration(builder: MarkwonConfiguration.Builder) {
                    builder.linkResolver(LinkResolver { view, link -> openLink(view, link) })
                }
            })
            .build()

    // ---- 链接解析 ----
    /**
     * 只放行 http / https 链接并交给系统浏览器；其它协议静默忽略。
     *
     * @param view 触发点击的 TextView
     * @param link Markdown 里的原始链接
     */
    private fun openLink(view: View, link: String) {
        val uri = Uri.parse(link)
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return
        val intent = Intent(Intent.ACTION_VIEW, uri)
        runCatching { view.context.startActivity(intent) }
            .onFailure { Toast.makeText(view.context, "无法打开链接", Toast.LENGTH_SHORT).show() }
    }
}
