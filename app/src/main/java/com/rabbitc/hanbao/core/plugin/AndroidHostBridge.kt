package com.rabbitc.hanbao.core.plugin

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.CalendarContract
import com.rabbitc.hanbao.core.ai.ProviderCapabilityBridge
import com.rabbitc.hanbao.core.ai.ProviderCapabilitySnapshot
import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.core.location.LocationRepository
import com.rabbitc.hanbao.core.security.AndroidApiKeyVault
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.net.URI
import java.util.concurrent.TimeUnit

// ---- 构造与默认依赖 ----
/**
 * [HostBridge] 的 Android 实现。
 *
 * 所有方法都从插件专用线程调用：写库投到 IO 协程、HTTP 用同步 OkHttp，
 * 两者都不会阻塞 UI。权限的"声明层"在 HostApi 注册时已门控，这里做的是
 * "执行层"复查——域名白名单、路径逃逸、跳转目标，一样都不能少。
 */
class AndroidHostBridge(
    private val context: Context,
    private val db: AppDatabase,
    private val audit: PluginAudit,
    private val settings: MutableMap<String, String>,
    private val permissions: Set<String>,
    private val scope: CoroutineScope,
    private val pluginRoot: File,
    /** 由 Manager 注入：只允许读取清单声明过的其他插件模块。 */
    private val dependencyReader: (providerPluginId: String, rel: String) -> String? = { _, _ -> null },
    /** 由 Manager 注入：是否来自内置目录。系统能力（如 web_search）只放行内置插件。 */
    private val isBuiltin: Boolean = false,
    /** 由 Manager 注入：跨插件事件的入队口；返回 false 表示队列满 / 拒绝。 */
    private val eventSink: (PluginEvent) -> Boolean = { false },
    /** 由 Manager 注入：同会话历史与图片切片只读数据源；默认全拒，避免误放行。 */
    private val readOnlySource: PluginReadOnlySource = object : PluginReadOnlySource {
        /** 默认实现没有会话上下文，返回 -1。 */
        override fun currentConversationId(): Long = -1L
        /** 默认实现拒绝历史只读查询，返回带错误说明的 JSON 信封。 */
        override fun historyRead(reqJson: String): String = "{\"ok\":false,\"error\":\"无会话上下文\"}"
        /** 默认实现拒绝附件切片读取，返回带错误说明的 JSON 信封。 */
        override fun attachmentRead(reqJson: String): String = "{\"ok\":false,\"error\":\"无会话上下文\"}"
    },
    /** 由 Manager 注入：当前会话对应的服务商能力快照源；默认空能力，绝不误报可用。 */
    private val capabilitySource: () -> ProviderCapabilitySnapshot = { ProviderCapabilitySnapshot.EMPTY },
) : HostBridge {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(HTTP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()
    private val json = Json { ignoreUnknownKeys = true }
    private var httpCalls = 0

    // ---- 插件 KV 与会话存储 ----
    /**
     * 读取插件 KV 存储。
     * @param pluginId 输入参数 pluginId
     * @param key 键名
     */
    override fun kvGet(pluginId: String, key: String): String =
        settings[KV_PREFIX + key].orEmpty()

    /**
     * 写入插件 KV 存储。
     * @param pluginId 输入参数 pluginId
     * @param key 键名
     * @param value 值
     */
    override fun kvSet(pluginId: String, key: String, value: String) {
        val fullKey = KV_PREFIX + key
        persist(pluginId, fullKey, value, TYPE_KV)
    }

    /**
     * 读取会话级 KV。
     * @param pluginId 输入参数 pluginId
     * @param conversationId 会话 id
     * @param key 键名
     */
    override fun chatGet(pluginId: String, conversationId: Long, key: String): String =
        settings[chatStorageKey(conversationId, key)].orEmpty()

    /**
     * 写入会话级 KV。
     * @param pluginId 输入参数 pluginId
     * @param conversationId 会话 id
     * @param key 键名
     * @param value 值
     */
    override fun chatSet(pluginId: String, conversationId: Long, key: String, value: String) {
        persist(pluginId, chatStorageKey(conversationId, key), value, TYPE_CHAT)
    }

    /**
     * 发出事件到事件总线。
     * @param pluginId 输入参数 pluginId
     * @param topic 输入参数 topic
     * @param payload 输入参数 payload
     * @param conversationId 会话 id
     */
    override fun emit(pluginId: String, topic: String, payload: String, conversationId: Long): Boolean =
        eventSink(PluginEvent(pluginId, topic, payload, conversationId))

    /**
     * 设置变更回调。
     * @param pluginId 输入参数 pluginId
     * @param key 键名
     * @param value 值
     */
    override fun settingChanged(pluginId: String, key: String, value: String) {
        val type = if (value.startsWith("ks:")) "secret" else "string"
        persist(pluginId, key, value, type)
    }

    /**
     * 持久化到磁盘。
     * @param pluginId 输入参数 pluginId
     * @param key 键名
     * @param value 值
     * @param type 输入参数 type
     */
    private fun persist(pluginId: String, key: String, value: String, type: String) {
        settings[key] = value
        scope.launch(Dispatchers.IO) {
            runCatching {
                db.pluginSettingDao().put(
                    PluginSettingEntity(pluginId, key, value, type)
                )
            }.onFailure { audit.log("[$pluginId] persist $key failed: ${it.message}") }
        }
    }

    // ---- 包内资产与模块只读 ----
    /** 包内文件只读 + 逃逸检查：realpath 必须仍在本插件目录内。 */
    override fun readAsset(pluginId: String, rel: String): String? {
        if (rel.isBlank() || rel.startsWith("/") || rel.contains("\\") ||
            Regex("^[A-Za-z]:").containsMatchIn(rel) || rel.split("/").contains("..")
        ) return null
        val root = File(pluginRoot, pluginId).canonicalFile
        val target = File(root, rel).canonicalFile
        if (!target.path.startsWith(root.path + File.separator)) return null
        if (!target.isFile || target.length() > MAX_ASSET_BYTES) return null
        return runCatching { target.readText(Charsets.UTF_8) }.getOrNull()
    }

    /**
     * 读取 Lua 模块源码。
     * @param providerPluginId 输入参数 providerPluginId
     * @param rel 输入参数 rel
     */
    override fun readModule(providerPluginId: String, rel: String): String? {
        if (!rel.endsWith(".lua") || rel.startsWith("/") || rel.contains("\\") ||
            rel.split("/").contains("..")
        ) return null
        return dependencyReader(providerPluginId, rel)
    }

    // ---- 插件 HTTP 桥接 ----
    /**
     * 插件 HTTP 请求桥接。
     * @param pluginId 输入参数 pluginId
     * @param reqJson 输入参数 reqJson
     */
    override fun http(pluginId: String, reqJson: String): String {
        if (httpCalls >= MAX_HTTP_CALLS) return errorEnvelope("HTTP 调用次数超限")
        val url = pluginHttpRequestUrl(reqJson)
            ?: return errorEnvelope("请求格式非法")
        val host = runCatching { URI(url).host }.getOrNull()
            ?: return errorEnvelope("URL 非法")
        val allowed = permissions.filter { it.startsWith("network:") }
        if (allowed.none { pluginHostAllowed(it, host) }) {
            audit.log("[$pluginId] http denied: $host")
            return errorEnvelope("域名未授权: $host")
        }
        httpCalls++
        return runCatching {
            val req = Json.parseToJsonElement(reqJson).jsonObject
            val method = req["method"]?.toString()?.trim('"')?.uppercase() ?: "GET"
            val body = req["body"]?.toString()?.trim('"')?.takeIf { it.isNotBlank() }
            val builder = Request.Builder().url(url)
            pluginHttpRequestHeaders(reqJson).forEach { (name, value) -> builder.header(name, value) }
            if (body != null) {
                val mediaType = "application/json; charset=utf-8".toMediaType()
                builder.method(method, body.toRequestBody(mediaType))
            } else {
                builder.method(method, null)
            }
            httpClient.newCall(builder.build()).execute().use { response ->
                val bytes = response.body?.bytes() ?: ByteArray(0)
                if (bytes.size > MAX_RESPONSE_BYTES) return@use errorEnvelope("响应过大")
                val text = String(bytes, Charsets.UTF_8).take(MAX_RESPONSE_CHARS)
                audit.log("[$pluginId] http $host ${response.code} ${bytes.size}B")
                buildJsonObject {
                    put("ok", response.isSuccessful)
                    put("status", response.code)
                    put("body", text)
                }.toString()
            }
        }.getOrElse {
            audit.log("[$pluginId] http error: ${it.message}")
            errorEnvelope(it.message ?: "网络错误")
        }
    }

    // ---- 位置与跳转能力 ----
    /**
     * 生成位置 JSON。
     * @return 字符串
     */
    override fun locationJson(): String = LocationRepository.cachedLocationJson(context)

    /**
     * 打开网址。
     * @param url 请求地址
     */
    override fun openUrl(url: String): Boolean {
        val parsed = runCatching { URI(url) }.getOrNull() ?: return false
        if (parsed.scheme !in setOf("http", "https")) return false
        return runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        }.getOrDefault(false)
    }

    /** 自定义 scheme：先按 manifest 白名单放行，再交给系统；http/https 仍走 openUrl。 */
    override fun openUri(uri: String): Boolean {
        val parsed = runCatching { URI(uri) }.getOrNull() ?: return false
        val scheme = parsed.scheme?.lowercase().orEmpty()
        if (scheme.isEmpty() || scheme in setOf("http", "https")) return false
        if (permissions.none { pluginUriSchemeAllowed(it, scheme) }) {
            audit.log("open_uri denied: $scheme")
            return false
        }
        return runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(uri)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        }.getOrDefault(false)
    }

    /**
     * 启动应用。
     * @param packageName 输入参数 packageName
     */
    override fun launchApp(packageName: String): Boolean {
        if (!packageName.matches(Regex("[a-zA-Z0-9._]+"))) return false
        // Android 11+ 包可见性：manifest 的 <queries> 已声明白名单应用。
        // 这里再用显式 LAUNCHER intent 兜底，即使 getLaunchIntentForPackage 受限制也能拉起。
        val intent = context.packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(Intent.ACTION_MAIN).apply {
                setPackage(packageName)
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
        return runCatching {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
    }

    // ---- 联网搜索与后端回退 ----
    /** 插件联网搜索桥接。 */
    override fun webSearch(
        pluginId: String, query: String, backend: String,
        apiKey: String, deepseekKey: String, limit: Int,
    ): String {
        // 执行层再校验一次：只有内置目录（builtin_plugins）里的插件能调用。
        // 用户导入的插件即使伪造 manifest 声明也拿不到这个能力。
        if (!isBuiltin) {
            audit.log("[$pluginId] web_search denied: not a builtin plugin")
            return webSearchError("仅内置插件可用")
        }
        if (query.isBlank()) return webSearchError("搜索词为空")
        val count = limit.coerceIn(1, 8)
        val chosen = backend.ifBlank { "auto" }
        audit.log("[$pluginId] web_search backend=$chosen query=${query.take(80)}")

        return runCatching {
            when (chosen) {
                "tavily" -> {
                    if (apiKey.isBlank()) webSearchError("未配置 Tavily Key")
                    else WebSearchClient.tavily(httpClient, apiKey, query, count) { audit.log(it) }
                }
                // DeepSeek Search 优先；不支持 / 无 Key / 无结果时自动回退原来的后端。
                "deepseek", "auto" -> deepSearchWithFallback(
                    pluginId, query, count, deepseekKey, apiKey,
                )
                else -> WebSearchClient.bing(httpClient, query, count) { audit.log(it) }
            }
        }.getOrElse {
            audit.log("[$pluginId] web_search error: ${it.message}")
            webSearchError(it.message ?: "搜索失败")
        }
    }

    /** 先试 DeepSeek Search，失败/空结果再走 Bing，最后可选 Tavily。 */
    private fun deepSearchWithFallback(
        pluginId: String, query: String, count: Int, deepseekKey: String, tavilyKey: String,
    ): String {
        val key = resolveDeepSeekKey(deepseekKey)
        val deep = if (key.isBlank()) {
            audit.log("[$pluginId] deepseek skipped: no key")
            webSearchError("未配置 DeepSeek API Key")
        } else {
            runCatching {
                WebSearchClient.deepSearch(httpClient, key, query, count) { audit.log(it) }
            }.getOrElse {
                audit.log("[$pluginId] deepseek failed: ${it.message}")
                webSearchError(it.message ?: "DeepSeek 搜索失败")
            }
        }
        val deepOk = runCatching {
            Json.parseToJsonElement(deep).jsonObject["ok"]?.jsonPrimitive?.booleanOrNull == true
        }.getOrDefault(false)
        if (deepOk && WebSearchClient.hasResults(deep)) return deep

        audit.log("[$pluginId] deepseek unavailable, fallback to bing")
        val bing = runCatching {
            WebSearchClient.bing(httpClient, query, count) { audit.log(it) }
        }.getOrElse {
            audit.log("[$pluginId] bing failed: ${it.message}")
            webSearchError(it.message ?: "必应搜索失败")
        }
        if (WebSearchClient.hasResults(bing) || tavilyKey.isBlank()) return bing

        audit.log("[$pluginId] bing empty, fallback to tavily")
        return runCatching {
            WebSearchClient.tavily(httpClient, tavilyKey, query, count) { audit.log(it) }
        }.getOrElse { bing }
    }

    /**
     * 插件设置里没填 DeepSeek Key 时，复用当前默认 DeepSeek 服务的 Key，
     * 免得用户为了搜索再抄一遍。只在默认服务确实是 api.deepseek.com 时才复用。
     * 本方法在插件单线程调用，不是 UI 线程，runBlocking 安全。
     */
    private fun resolveDeepSeekKey(explicit: String): String {
        if (explicit.isNotBlank()) return explicit
        return runCatching {
            runBlocking {
                val provider = db.aiProviderDao().getDefault()
                if (provider == null || !provider.baseUrl.contains("api.deepseek.com", true)) {
                    ""
                } else {
                    provider.apiKeyRef.takeIf(String::isNotBlank)
                        ?.let { AndroidApiKeyVault().decrypt(it).orEmpty() }
                        .orEmpty()
                }
            }
        }.getOrDefault("")
    }

    /**
     * 格式化搜索错误。
     * @param reason 输入参数 reason
     */
    private fun webSearchError(reason: String): String = buildJsonObject {
        put("ok", false)
        put("error", reason.take(120))
    }.toString()

    // ---- 系统能力执行层复查 ----
    /**
     * 会话历史只读查询的执行层复查：声明层只决定函数存不存在，这里再验权限并查同会话数据。
     * 审计只记请求摘要，绝不把历史正文或附件 data-url 打进日志。
     */
    override fun historyRead(pluginId: String, reqJson: String): String {
        if ("history:read" !in permissions || !PluginSystemCaps.allow("history_read", pluginId)) {
            audit.logHost(pluginId, "history_read", false, "no permission or rate limited")
            return errorEnvelope("缺少 history:read 权限或调用过频")
        }
        val result = readOnlySource.historyRead(reqJson)
        audit.logHost(pluginId, "history_read", result.contains("\"ok\":true"))
        return result
    }

    /**
     * 图片附件按需读取的执行层复查：只放行同会话图片切片，文件识别仍只走服务商。
     */
    override fun attachmentRead(pluginId: String, reqJson: String): String {
        if ("attachment:read" !in permissions || !PluginSystemCaps.allow("attachment_read", pluginId)) {
            audit.logHost(pluginId, "attachment_read", false, "no permission or rate limited")
            return errorEnvelope("缺少 attachment:read 权限或调用过频")
        }
        val result = readOnlySource.attachmentRead(reqJson)
        audit.logHost(pluginId, "attachment_read", result.contains("\"ok\":true"))
        return result
    }

    /**
     * 系统能力：通知。声明层 + 执行层双重权限复查，频率与正文长度都在 [PluginSystemCaps] 收敛。
     */
    override fun notify(pluginId: String, reqJson: String): Boolean {
        if ("system:notify" !in permissions || !PluginSystemCaps.allow("notify", pluginId)) {
            audit.logHost(pluginId, "notify", false, "denied")
            return false
        }
        val parsed = PluginSystemCaps.parseNotify(reqJson) ?: return false
        val ok = PluginNotifier.notify(context, pluginId, parsed.first, parsed.second)
        audit.logHost(pluginId, "notify", ok)
        return ok
    }

    /** 系统能力：写剪贴板（只写不读），切主线程执行避免 ClipboardManager 线程检查失败。 */
    override fun clipboardSet(pluginId: String, text: String): Boolean {
        if ("system:clipboard" !in permissions || !PluginSystemCaps.allow("clipboard", pluginId)) {
            audit.logHost(pluginId, "clipboard", false, "denied")
            return false
        }
        val safe = PluginSystemCaps.sanitizeClipboard(text)
        if (safe.isEmpty()) return false
        audit.logHost(pluginId, "clipboard", true)
        return runCatching {
            val manager = context.getSystemService(ClipboardManager::class.java)
                ?: return false
            Handler(Looper.getMainLooper()).post {
                runCatching { manager.setPrimaryClip(ClipData.newPlainText("plugin", safe)) }
            }
            true
        }.getOrDefault(false)
    }

    /** 系统能力：系统分享面板，不代替用户发送任何内容。 */
    override fun share(pluginId: String, reqJson: String): Boolean {
        if ("system:share" !in permissions || !PluginSystemCaps.allow("share", pluginId)) {
            audit.logHost(pluginId, "share", false, "denied")
            return false
        }
        val (title, body) = PluginSystemCaps.parseShare(reqJson) ?: return false
        audit.logHost(pluginId, "share", true)
        return runCatching {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, body)
                if (title.isNotBlank()) putExtra(Intent.EXTRA_SUBJECT, title)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, title.ifBlank { "分享" })
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        }.getOrDefault(false)
    }

    /** 系统能力：调起系统日历的新建日程界面；不申请 Calendar 权限，由用户在系统应用里确认保存。 */
    override fun calendarAdd(pluginId: String, reqJson: String): Boolean {
        if ("system:calendar" !in permissions || !PluginSystemCaps.allow("calendar", pluginId)) {
            audit.logHost(pluginId, "calendar", false, "denied")
            return false
        }
        val event = PluginSystemCaps.parseCalendar(reqJson) ?: return false
        audit.logHost(pluginId, "calendar", true)
        return runCatching {
            val intent = Intent(Intent.ACTION_INSERT).apply {
                data = CalendarContract.Events.CONTENT_URI
                putExtra(CalendarContract.Events.TITLE, event.title)
                putExtra(CalendarContract.Events.DESCRIPTION, event.description)
                putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, event.beginMs)
                putExtra(CalendarContract.EXTRA_EVENT_END_TIME, event.endMs)
                putExtra(CalendarContract.EXTRA_EVENT_ALL_DAY, false)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }

    /**
     * 服务商能力只读查询的执行层复查：声明层决定函数是否存在，这里再验权限与频率，
     * 并只返回脱敏快照（不含 API Key / 端点地址 / 密文引用）。
     * 文件识别能力只代表可交给服务商解析，插件不得据此做本地文字抽取。
     */
    override fun providerCapabilities(pluginId: String): String {
        if ("provider:capabilities" !in permissions ||
            !PluginSystemCaps.allow("provider_capabilities", pluginId)
        ) {
            audit.logHost(pluginId, "provider_capabilities", false, "no permission or rate limited")
            return errorEnvelope("缺少 provider:capabilities 权限或调用过频")
        }
        val snapshot = runCatching { capabilitySource() }
            .getOrDefault(ProviderCapabilitySnapshot.EMPTY)
        val result = ProviderCapabilityBridge.sanitizeSnapshotJson(snapshot.toJson())
        audit.logHost(pluginId, "provider_capabilities", true)
        return result
    }

    /**
     * 记录插件运行日志到数据库。
     * @param line 输入参数 line
     */
    override fun audit(line: String) = audit.log(line)

    // ---- 错误封装与常量 ----
    /**
     * 生成错误响应封装。
     * @param reason 输入参数 reason
     */
    private fun errorEnvelope(reason: String): String = buildJsonObject {
        put("ok", false)
        put("error", reason.take(120))
    }.toString()

    companion object {
        const val KV_PREFIX = "kv."
        const val TYPE_KV = "kv"
        const val TYPE_CHAT = "chat"
        const val MAX_HTTP_CALLS = 3
        const val MAX_ASSET_BYTES = 256 * 1024
        const val MAX_RESPONSE_BYTES = 256 * 1024
        const val MAX_RESPONSE_CHARS = 32_000
        const val HTTP_TIMEOUT_SECONDS = 20L
    }
}
