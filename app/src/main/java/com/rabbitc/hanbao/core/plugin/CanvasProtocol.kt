package com.rabbitc.hanbao.core.plugin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.util.Base64

/**
 * HTML 画布协议（替代旧 SVG 画布协议）的纯 JVM 规则面。
 *
 * 硬边界：
 * 1. JS → 宿主只走伪导航 `canvas://action?d=<base64url(json)>` 与 `canvas://close`，
 *    不注入 `JavascriptInterface`，页面拿不到任何宿主对象或 `host_*` 能力；
 * 2. 宿主 → JS 只调 `window.onState(stateJson)`，不含会话 / 角色 / 密钥；
 * 3. 页面联网仅允许 `webview:<域名>` 声明的白名单，CSP 与 WebView 拦截双层生效。
 */
object CanvasProtocol {

    // ---- 协议常量与动作限流 ----
    /** 画布内部伪导航 scheme；不进 open_uri 白名单，也不拉起外部应用。 */
    const val SCHEME = "canvas"
    const val ACTION_HOST = "action"
    const val CLOSE_HOST = "close"

    /** canvas://action?d= 的解码后 JSON 上限（字节）。 */
    const val MAX_ACTION_BYTES = 2_048
    /** 单页动作回传频率上限（次 / 分钟）：棋类一回合需选子 + 落子两次点击，600 次/分钟兼顾流畅交互与防刷。 */
    const val MAX_ACTIONS_PER_MINUTE = 600

    /** 滑动窗口动作限流器（纯 JVM，便于回归测试）；超限只挡恶意连发，不吞正常交互。 */
    class ActionRateLimiter(
        private val windowMs: Long = 60_000L,
        private val maxActions: Int = MAX_ACTIONS_PER_MINUTE,
    ) {
        private val times = ArrayDeque<Long>()

        @Synchronized
        /** 用滑动时间窗判断本次动作是否放行；窗口外的旧时间戳会被清掉，达到上限返回 false。
         * @param now 当前毫秒时间戳，便于单测注入
         * @return 是否仍在频率上限内
         */
        fun allow(now: Long = System.currentTimeMillis()): Boolean {
            while (times.isNotEmpty() && now - times.first() > windowMs) {
                times.removeFirst()
            }
            if (times.size >= maxActions) return false
            times.addLast(now)
            return true
        }
    }
    /** 单页网络请求上限。 */
    const val MAX_REQUESTS_PER_PAGE = 60
    /** 单页累计响应字节上限。 */
    const val MAX_BYTES_PER_PAGE = 2 * 1024 * 1024
    /** 单文件内联 HTML 上限（字节）。 */
    const val MAX_HTML_BYTES = 512 * 1024
    /** 注入页面的状态 JSON 字符上限。 */
    const val MAX_STATE_CHARS = 64_000
    /** 单请求超时（毫秒）。 */
    const val REQUEST_TIMEOUT_MS = 20_000L

    // ---- 伪导航指令编解码 ----
    /** 一条来自页面的动作或关闭指令。 */
    sealed class Command {
        /** 页面发来的动作，参数是解码后的 JSON 字符串。 */
        data class Action(val argsJson: String) : Command()
        /** 关闭画布的指令。 */
        object Close : Command()
    }

    /**
     * 解析 `canvas://` 伪导航；非本协议 / 超长 / 非 JSON 对象一律拒绝。
     *
     * `d` 用无填充 base64url 编码 JSON 对象，避免 URL 里的 `+` `/` `=` 被转义破坏。
     */
    fun parseCommand(url: String): Command? {
        val trimmed = url.trim()
        if (!trimmed.startsWith("$SCHEME://", ignoreCase = true)) return null
        val authority = trimmed.removePrefix("$SCHEME://").substringBefore('?').substringBefore('/')
        if (authority.equals(CLOSE_HOST, ignoreCase = true)) return Command.Close
        if (!authority.equals(ACTION_HOST, ignoreCase = true)) return null
        val query = trimmed.substringAfter('?', "")
        val encoded = query.split('&').firstOrNull { it.startsWith("d=") }?.removePrefix("d=")
            ?: return null
        if (encoded.length > MAX_ACTION_BYTES * 2) return null
        // `d` 是桥接脚本 btoa 后把 + / 换成 - _ 且去掉 = 的 base64url，必须用 URL 解码器原样解；
        // 以前先换成标准字母表再调 getUrlDecoder，遇到 - _ 会直接抛异常被当成非法动作丢掉。
        val decoded = runCatching {
            String(Base64.getUrlDecoder().decode(encoded), Charsets.UTF_8)
        }.getOrNull() ?: return null
        if (decoded.toByteArray(Charsets.UTF_8).size > MAX_ACTION_BYTES) return null
        val obj = runCatching { Json.parseToJsonElement(decoded) }.getOrNull() as? JsonObject
            ?: return null
        return Command.Action(obj.toString())
    }

    /** 编码一条动作 JSON 为 `canvas://action?d=...`，供页面侧参考与单测对齐。 */
    fun encodeAction(argsJson: String): String? {
        if (argsJson.toByteArray(Charsets.UTF_8).size > MAX_ACTION_BYTES) return null
        val obj = runCatching { Json.parseToJsonElement(argsJson) }.getOrNull() as? JsonObject
            ?: return null
        val b64 = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(obj.toString().toByteArray(Charsets.UTF_8))
        return "$SCHEME://$ACTION_HOST?d=$b64"
    }

    /** 生成宿主 → JS 的调用脚本；只调页面导出的 `window.onState`。 */
    fun stateScript(stateJson: String): String =
        "window.onState && window.onState($stateJson)"

    // ---- 域名白名单与 CSP ----
    /**
     * 校验 `webview:<域名>` 权限是否放行目标 host；精确匹配或 `*.example.com` 一级通配。
     * 与 `network:` 共用同一套语义，但权限前缀严格分开。
     */
    fun hostAllowed(permissions: Collection<String>, host: String): Boolean {
        val lower = host.trim().lowercase()
        if (lower.isEmpty()) return false
        return permissions.filter { it.startsWith("webview:") }.any { perm ->
            val pattern = perm.removePrefix("webview:").trim().lowercase()
            when {
                pattern == "*" -> true
                pattern.startsWith("*.") -> {
                    val suffix = pattern.removePrefix("*.")
                    lower == suffix || (lower.endsWith(".$suffix") &&
                        lower.removeSuffix(".$suffix").let { it.isNotEmpty() && !it.contains('.') })
                }
                else -> pattern == lower
            }
        }
    }

    /** 从权限列表里取出画布白名单域名（去重、保序），用于生成 CSP。 */
    fun allowedDomains(permissions: Collection<String>): List<String> =
        permissions.filter { it.startsWith("webview:") }
            .map { it.removePrefix("webview:").trim() }
            .filter { it.isNotEmpty() }

    /**
     * 按白名单生成 CSP 内容：默认全禁，脚本与样式只允许内联，
     * `connect-src` / `img-src` 只放行声明过的 https 域名。
     */
    fun cspFor(domains: List<String>): String {
        val sources = when {
            domains.contains("*") -> "https:"
            else -> domains.map { "https://$it" }.distinct().joinToString(" ").ifEmpty { "'none'" }
        }
        return "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; " +
            "connect-src $sources; img-src $sources; font-src 'none'; frame-src 'none'; " +
            "object-src 'none'; base-uri 'none'; form-action 'none'"
    }

    /** 单文件 HTML 资产合法性：体积受控、无外链脚本 / 框架 / 外链样式。 */
    fun htmlAllowed(html: String): Boolean {
        val bytes = html.toByteArray(Charsets.UTF_8).size
        if (bytes == 0 || bytes > MAX_HTML_BYTES) return false
        val lower = html.lowercase()
        return !EXTERNAL_SCRIPT.containsMatchIn(html) &&
            !EXTERNAL_FRAME.containsMatchIn(html) &&
            !EXTERNAL_LINK.containsMatchIn(html) &&
            !lower.contains("<iframe") && !lower.contains("<object") && !lower.contains("<embed")
    }

    // ---- 状态清洗与资产校验 ----
    /**
     * 注入 `window.onState` 前的状态清洗：只保留合法 JSON 对象，
     * 打码常见密钥与 data-url，防页面借白名单域名把敏感信息带出去。
     */
    fun sanitizeState(raw: String): String? {
        if (raw.length > MAX_STATE_CHARS) return null
        val obj = runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject
            ?: return null
        val cleaned = obj.toString()
            .replace(SECRET, "***")
            .replace(DATA_URL, "***")
        return cleaned.take(MAX_STATE_CHARS)
    }

    private val EXTERNAL_SCRIPT = Regex("""<script[^>]+src\s*=""", RegexOption.IGNORE_CASE)
    private val EXTERNAL_FRAME = Regex("""<(iframe|object|embed)\b""", RegexOption.IGNORE_CASE)
    private val EXTERNAL_LINK = Regex("""<link[^>]+href\s*=\s*["']https?:""", RegexOption.IGNORE_CASE)
    private val SECRET = Regex("""(?i)(sk-[a-z0-9_\-]{6,}|bearer\s+[a-z0-9._\-]{6,}|ks:[a-z0-9._\-]{6,})""")
    private val DATA_URL = Regex("""data:image/[a-z0-9.+-]+;base64,[A-Za-z0-9+/=]+""")
}
