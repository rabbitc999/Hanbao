package com.rabbitc.hanbao.ui.plugincanvas

import android.annotation.SuppressLint
import android.content.Context
import android.util.AttributeSet
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.rabbitc.hanbao.core.plugin.CanvasProtocol
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.util.concurrent.TimeUnit

/**
 * HTML 画布页的 WebView 运行时（替代旧 SVG + tap 坐标画布）。
 *
 * 安全口径（与 [CanvasProtocol] 一致）：
 * - 不注入 `JavascriptInterface`：JS 拿不到任何宿主对象或 `host_*` 能力；
 * - JS → 宿主只走 `canvas://action?d=<base64url(json)>` / `canvas://close` 伪导航，
 *   由 [WebViewClient.shouldOverrideUrlLoading] 拦截并消费；
 * - 宿主 → JS 只调 `window.onState(stateJson)`，且状态先经 [CanvasProtocol.sanitizeState] 脱敏；
 * - 联网仅放行 manifest 声明的 `webview:<域名>`，只走 https GET，无重定向、无请求头透传，
 *   单页 60 次 / 2MB / 20s 超时；CSP 由宿主按白名单动态注入。
 */
class PluginCanvasWebView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    // ---- 回调接口 ----
    /** 页面动作回调接口，宿主通过它接收解码后的动作 JSON。 */
    fun interface OnActionListener {
        /** 收到 `canvas://action?d=...` 解码后的动作 JSON。 */
        fun onAction(argsJson: String)
    }

    /** 页面请求关闭画布的回调接口，无参数。 */
    fun interface OnCloseListener {
        /** 页面触发 `canvas://close` 时调用，由宿主决定如何收尾。 */
        fun onClose()
    }

    /** 动作被限流时的可见回调，避免静默吞掉点击让用户以为棋盘卡死。 */
    fun interface OnRateLimitedListener {
        /** 动作超过限流阈值时调用，用于给出可见提示。 */
        fun onRateLimited()
    }

    // ---- 安全配置与运行配额 ----
    private val web: WebView
    private var actionListener: OnActionListener? = null
    private var closeListener: OnCloseListener? = null
    private var rateLimitedListener: OnRateLimitedListener? = null
    /** 审计回调；只记 host / 方法 / 次数，不记 query / body。 */
    private var auditSink: (String) -> Unit = {}
    private var allowedDomains: List<String> = emptyList()
    private var requestCount = 0
    private var responseBytes = 0
    private var loadedHtml = ""
    private val rateLimiter = CanvasProtocol.ActionRateLimiter()

    /** 只处理白名单 https GET，不跟随跳转、不透传 Cookie / Authorization。 */
    private val http = OkHttpClient.Builder()
        .connectTimeout(CanvasProtocol.REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(CanvasProtocol.REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .callTimeout(CanvasProtocol.REQUEST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    // ---- WebView 初始化与协议拦截 ----
    init {
        web = WebView(context).apply {
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            isVerticalScrollBarEnabled = true
            isHorizontalScrollBarEnabled = false
            @SuppressLint("SetJavaScriptEnabled")
            settings.apply {
                javaScriptEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                domStorageEnabled = false
                databaseEnabled = false
                savePassword = false
                setSupportMultipleWindows(false)
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                cacheMode = WebSettings.LOAD_NO_CACHE
                mediaPlaybackRequiresUserGesture = true
                // 不跟随系统字体缩放，避免 WebView 二次缩放导致画布与文字发糊
                textZoom = 100
            }
            // 没有 WebChromeClient 时 Android WebView 的日期 / 时间等 HTML5 输入控件不会弹选择器；
            // 基类实现不注入任何 JS 桥，也不放开新窗口，安全边界不变。
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                /**
                 * 拦截并消费全部导航请求，绝不让画布跳去浏览器或拉起外部应用。
                 *
                 * 只解析 `canvas://action` 与 `canvas://close` 两类伪导航：
                 * 动作先过限流再交给动作回调，关闭交给关闭回调，其余导航只记审计日志。
                 *
                 * @param view 发起导航的 WebView
                 * @param request 导航请求，包含目标地址与方法
                 * @return 固定返回 true，表示导航一律由本 WebView 消费
                 */
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): Boolean {
                    val url = request?.url?.toString().orEmpty()
                    when (val cmd = CanvasProtocol.parseCommand(url)) {
                        is CanvasProtocol.Command.Action -> {
                            if (!rateLimiter.allow()) {
                                audit("canvas action rate limited")
                                rateLimitedListener?.onRateLimited()
                            } else {
                                actionListener?.onAction(cmd.argsJson)
                            }
                        }
                        CanvasProtocol.Command.Close -> closeListener?.onClose()
                        else -> audit("canvas navigation denied")
                    }
                    // 一律消费：绝不让画布页面跳去浏览器或拉起外部应用
                    return true
                }

                /**
                 * 按白名单与配额代理画布页面的静态资源请求。
                 *
                 * 只放行 manifest 声明域名的 https GET 子资源，主文档请求、非 GET、未声明域名
                 * 以及超出单页次数或字节配额的请求都返回空响应。响应体超出剩余配额时同样降级为
                 * 空响应，请求失败只记审计日志，不把异常抛给页面。
                 *
                 * @param view 发起请求的 WebView
                 * @param request 资源请求，包含地址、方法与是否为主帧
                 * @return 代理得到的资源响应，被拒或失败时返回空响应
                 */
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    val uri = request?.url ?: return emptyResponse()
                    if (request.isForMainFrame || request.method != "GET" || uri.scheme != "https") {
                        audit("canvas request denied: non-get or main frame")
                        return emptyResponse()
                    }
                    val perms = allowedDomains.map { "webview:$it" }
                    if (!CanvasProtocol.hostAllowed(perms, uri.host.orEmpty())) {
                        audit("canvas request denied: host not declared")
                        return emptyResponse()
                    }
                    if (requestCount >= CanvasProtocol.MAX_REQUESTS_PER_PAGE ||
                        responseBytes >= CanvasProtocol.MAX_BYTES_PER_PAGE
                    ) {
                        audit("canvas request quota exceeded")
                        return emptyResponse()
                    }
                    requestCount += 1
                    return runCatching {
                        val call = http.newCall(
                            Request.Builder().url(uri.toString()).get().build(),
                        )
                        call.execute().use { resp ->
                            val body = resp.body?.bytes() ?: ByteArray(0)
                            val remaining = CanvasProtocol.MAX_BYTES_PER_PAGE - responseBytes
                            if (body.size > remaining) {
                                audit("canvas response byte quota exceeded")
                                return@use emptyResponse()
                            }
                            responseBytes += body.size
                            val mime = resp.header("Content-Type")?.substringBefore(';')?.trim()
                                .takeUnless { it.isNullOrEmpty() }
                                ?: guessMime(uri.path.orEmpty())
                            WebResourceResponse(mime, null, ByteArrayInputStream(body))
                        }
                    }.getOrElse {
                        audit("canvas request failed")
                        emptyResponse()
                    }
                }

                /**
                 * 页面加载完成后补推缓存状态，避免首次渲染时错过状态注入。
                 *
                 * @param view 完成加载的 WebView
                 * @param url 加载完成的页面地址
                 */
                override fun onPageFinished(view: WebView?, url: String?) {
                    stateJson?.let { postState(it) }
                }
            }
        }
        addView(web, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    // ---- 加载与状态推送 ----
    private var stateJson: String? = null

    /**
     * 加载画布 HTML；只有入口变化时才重载，状态更新只调 `window.onState`。
     *
     * @param html 合法的单文件内联 HTML（由 [CanvasProtocol.htmlAllowed] 校验）
     * @param state 工具返回的状态 JSON
     * @param domains manifest 声明的 `webview:` 白名单域名
     */
    fun loadHtml(html: String, state: String, domains: List<String>) {
        allowedDomains = domains.distinct()
        stateJson = CanvasProtocol.sanitizeState(state)
        // 入口没变就只推状态。不能拿 web.url 判断页面是否已加载：loadDataWithBaseURL(null, ...)
        // 之后 web.url 可能为 null，会把每次状态更新都当成新页面整页重载，
        // 页面被冲回第一个 Tab、表单与焦点全丢，结果卡片落在隐藏面板里看起来就是没显示。
        // 首次加载尚未完成时提前推状态也没关系：onPageFinished 会再补推一次最新 stateJson。
        if (html == loadedHtml && loadedHtml.isNotEmpty()) {
            postState(state.orEmpty())
            return
        }
        loadedHtml = html
        requestCount = 0
        responseBytes = 0
        val csp = CanvasProtocol.cspFor(allowedDomains)
        val meta = """<meta http-equiv="Content-Security-Policy" content="$csp">"""
        val doc = when {
            html.contains("<head>", ignoreCase = true) ->
                html.replace(Regex("""<head[^>]*>""", RegexOption.IGNORE_CASE)) { it.value + meta }
            else -> meta + html
        }
        web.loadDataWithBaseURL(null, doc, "text/html", "utf-8", null)
    }

    /** 仅推送脱敏后的状态 JSON，调用页面导出的 `window.onState`。 */
    fun postState(state: String) {
        val safe = CanvasProtocol.sanitizeState(state) ?: return
        web.evaluateJavascript(CanvasProtocol.stateScript(safe), null)
    }

    // ---- 监听器与辅助方法 ----
    /** 设置动作 / 关闭 / 限流提示 / 审计回调。 */
    fun setListeners(
        onAction: OnActionListener,
        onClose: OnCloseListener,
        audit: (String) -> Unit,
        onRateLimited: OnRateLimitedListener? = null,
    ) {
        actionListener = onAction
        closeListener = onClose
        auditSink = audit
        rateLimitedListener = onRateLimited
    }

    /** 裁剪审计文本长度后交给审计回调，避免长消息污染日志。 */
    private fun audit(message: String) = auditSink(message.take(160))

    /** 空响应：阻断请求，不让页面读到任何被拒资源内容。 */
    private fun emptyResponse(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

    /** 仅按后缀推断静态资源 MIME，不执行任何内容识别。 */
    private fun guessMime(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        "js", "mjs" -> "application/javascript"
        "css" -> "text/css"
        "json" -> "application/json"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "svg" -> "image/svg+xml"
        "woff2" -> "font/woff2"
        else -> "application/octet-stream"
    }

    /** 从窗口移除时销毁内部 WebView，释放渲染资源并防止后台残留。 */
    override fun onDetachedFromWindow() {
        runCatching { web.destroy() }
        super.onDetachedFromWindow()
    }
}
