package com.rabbitc.hanbao.core.plugin

import android.content.Context
import com.rabbitc.hanbao.core.ai.AiEndpointConfig
import com.rabbitc.hanbao.core.ai.AiPropertyOverride
import com.rabbitc.hanbao.core.ai.ProviderCapabilityBridge
import com.rabbitc.hanbao.core.ai.ProviderCapabilitySnapshot
import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.core.security.ApiKeyVault
import com.rabbitc.hanbao.core.security.AndroidApiKeyVault
import com.rabbitc.hanbao.core.tool.ToolCall
import com.rabbitc.hanbao.core.tool.ToolDirectReply
import com.rabbitc.hanbao.core.tool.ToolHandler
import com.rabbitc.hanbao.core.tool.ToolRegistry
import com.rabbitc.hanbao.core.tool.ToolResult
import com.rabbitc.hanbao.core.tool.ToolSpec
import com.rabbitc.hanbao.core.tool.ToolTraceEntry
import com.rabbitc.hanbao.core.tool.ToolTraceStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 插件生命周期总控：扫描 / 加载 / 卸载 / 开关 / 设置 / 事件分发 / 工具注册。
 *
 * 一插件一 [PluginRuntime]；默认启用 [DEFAULT_ENABLED_PLUGINS] 中的全部内置插件，
 * 用户主动关掉的除外；白名单与用户显式打开的插件才会建 state。
 * 设置值以内存缓存为准（每轮 prompt 都要读），写库失败会回滚缓存；
 * 单个插件异常只禁用它自己，连续失败超阈值自动停用，不影响其他插件与主流程。
 */
class PluginManager(
    private val context: Context,
    private val db: AppDatabase,
    private val vault: ApiKeyVault = AndroidApiKeyVault(),
    private val toolRegistry: ToolRegistry = ToolRegistry(),
) {
    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val runtimes = mutableMapOf<String, PluginRuntime>()
    private val manifests = mutableMapOf<String, PluginManifest>()
    private val sourceDirs = mutableMapOf<String, File>()
    /** 来自内置目录的插件 id；系统能力（web_search）只对这些插件开放。 */
    private val builtinIds = mutableSetOf<String>()
    /** authorId.pluginId → 内部规范 id；用于同名包的命名空间访问。 */
    private val aliases = mutableMapOf<String, String>()

    /** authorId.pluginId 与裸 pluginId 都解析到内部规范 id。 */
    private fun canonical(id: String): String = synchronized(lock) { aliases[id] ?: id }
    /** 与 HostApi 共享：pluginId → (key → value)，secret 存 ks: 引用。 */
    private val settingsCache = mutableMapOf<String, MutableMap<String, String>>()
    private val bridges = mutableMapOf<String, AndroidHostBridge>()
    /** 插件技能文档组缓存：pluginId → 按 manifest.skill 顺序读出的 (文件名, 正文)，每份已截断。 */
    private val skillGroups = mutableMapOf<String, List<Pair<String, String>>>()
    /** 工具名 → 所属插件；延迟加载 SKILL 时按这个反查。 */
    private val toolOwners = mutableMapOf<String, String>()
    private val readmes = mutableMapOf<String, String>()
    private val lock = Any()

    /** 跨插件事件队列：emit 只入队，drain 在安全点分发。容量与单轮投递数都有上限，防事件风暴 / 循环。 */
    private val eventQueue = ConcurrentLinkedQueue<PluginEvent>()
    private val eventQueueSize = AtomicInteger(0)
    /** 主动触发器的最近触发时间：key 为 `pluginId:triggerId`，避免冷却期内重复提醒。 */
    private val triggerLastFired = ConcurrentHashMap<String, Long>()
    private val audit = PluginAudit(db.pluginLogDao())
    /** 每个插件最近工具调用的完整 Markdown 记录；单独存文件，不随 plugin_logs 裁剪与脱敏。 */
    private val traceStore = ToolTraceStore(File(context.filesDir, "plugin-traces"))
    /** 记录写入走单线程后台执行：工具分发可能在主线程，文件读写不能阻塞 UI，同时保证追加顺序。 */
    private val traceExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "plugin-trace").apply { isDaemon = true }
    }
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    init {
        // 工具分发的结构化审计统一落到 plugin_logs，供插件设置页按类别筛选排查。
        toolRegistry.onAudit = { record -> audit.logTool(record) }
        // 完整调用（参数 + 结果）按插件写 Markdown 记录，设置页可打开查看。
        toolRegistry.onInvoke = { call, result, pluginId ->
            if (pluginId.isNotBlank()) {
                val name = synchronized(lock) { manifests[pluginId]?.name }.orEmpty().ifBlank { pluginId }
                val entry = ToolTraceEntry(
                    tool = call.name,
                    arguments = call.arguments,
                    content = result.content,
                    ok = result.ok,
                    pluginId = pluginId,
                    conversationId = call.conversationId,
                    durationMs = result.durationMs,
                    systemError = result.systemError,
                    timedOut = result.timedOut,
                )
                traceExecutor.execute {
                    runCatching { traceStore.append(pluginId, "$name · 工具调用记录", entry, TRACE_INTRO) }
                }
            }
        }
    }

    val registry: ToolRegistry get() = toolRegistry

    // ---- 内置判定与状态常量 ----
    /**
     * 是否内置（系统）插件：来自 assets 展开的 builtin_plugins 目录。
     * 系统插件承载 web_search 等系统能力，且下次启动一定会重新展开，禁止卸载。
     * authorId.pluginId 别名先经 canonical 归一化，照样能识别。
     */
    fun isBuiltin(requestedId: String): Boolean {
        val id = canonical(requestedId)
        return synchronized(lock) { id in builtinIds }
    }

    companion object {
        const val MAX_PLUGINS = 512
        const val MAX_FAILURES = 5
        const val MAX_SKILL_CHARS = 2_000
        /** 工具调用记录 md 文档抬头下的说明口径。 */
        private const val TRACE_INTRO = "宿主自动记录每次工具调用的完整参数与结果，最新记录在最前。"
        const val MAX_README_CHARS = 12_000
        /** 单个面板 SVG 图标上限：图标是简单矢量，超过 16KB 一律视为异常。 */
        const val MAX_ICON_BYTES = 16_384

        /**
         * 面板图标路径校验，纯函数便于单测：相对路径、无 ..、仅 svg、长度受限。
         * 防止恶意 manifest 借图标路径读到插件包外的文件。
         */
        fun iconPathAllowed(relativePath: String): Boolean {
            if (relativePath.isBlank() || relativePath.length > 120) return false
            if (relativePath.startsWith("/") || relativePath.contains("\\")) return false
            if (relativePath.split("/").any { it == ".." || it == "." || it.isEmpty() }) return false
            return relativePath.endsWith(".svg", ignoreCase = true)
        }

        /**
         * 卸载守卫，纯函数便于 JVM 单测。内置 id 一律拒绝，用户插件放行。
         * 必须由 [uninstall] 在执行层调用，不能只靠 UI 藏按钮。
         */
        fun uninstallAllowed(id: String, builtinIds: Set<String>): Boolean = id !in builtinIds

        /**
         * 找出与系统内置插件 id 冲突的用户导入包（纯函数，便于单测）。
         * [userEntries] 为 (目录名, manifest.id 或 null)：目录名或 manifest.id 任一命中内置 id 即冲突，
         * 系统包优先，旧的用户副本会被启动清理自动删除。
         */
        internal fun conflictingUserIds(
            builtinIds: Set<String>,
            userEntries: Collection<Pair<String, String?>>,
        ): List<String> = userEntries
            .filter { (dirName, manifestId) -> dirName in builtinIds || manifestId in builtinIds }
            .map { it.first }

        private const val USER_PLUGIN_DIR = "plugins"
        private const val BUILTIN_PLUGIN_DIR = "builtin_plugins"
        val HOOK_NAMES = listOf(
            "on_load", "on_before_send", "on_prompt",
            "on_command", "on_timer", "on_settings_changed",
            // 出站改写：只改发给 AI 的文本，不动落库 / 用户气泡。用于隐藏用户出拳这类
            // 用户自己看得见、AI 不能先知道的场景。按 id 排序，取第一个非空改写。
            "on_outbound",
            // 跨插件事件：由 host_emit 入队，Manager 在安全点投递给订阅者。
            "on_event",
            // 主动触发：由 manifest.triggers 评估命中后，Manager 在安全点投递。
            "on_trigger",
        )
        val ALLOWED_ACTIONS = setOf(
            "send_message", "inject_prompt", "open_url", "launch_app", "notify", "none", "cancel",
        )
        const val MAX_RESULT_CHARS = 64_000
        /** 事件队列容量与每轮最多投递条数：超限丢弃新事件，避免插件互相 emit 打爆循环。 */
        const val MAX_EVENT_QUEUE = 128
        const val MAX_EVENTS_PER_DRAIN = 32
        /**
         * 首次启动 / 尚无开关记录时默认启用的插件白名单：Android 内置插件全部默认开启。
         * CLI 保持精简口径，不再与本白名单保持一致（CLI 侧见 `cli/src/config.rs`）。
         */
        val DEFAULT_ENABLED_PLUGINS: Set<String> = setOf(
            "anniversary", "calculator", "go", "gomoku", "language-boost",
            "rps", "travel-buddy", "web-search", "xiangqi",
        )

        /**
         * 默认开关收口版本：旧版本会把当时的默认开关显式落库，
         * 只改白名单常量对老安装不生效，升级后第一次启动按版本号收口一次。
         */
        private const val DEFAULTS_REV = 3
        private const val PREFS = "plugin_defaults"
        private const val KEY_DEFAULTS_REV = "defaults_rev"

        /**
         * 升级收口（纯函数，便于单测）：[rev] 小于 [DEFAULTS_REV] 时，把默认白名单内的插件一次性打开；
         * 已经收口过（rev 达标）就不再动，用户之后手动关闭不会被反复打开。
         */
        internal fun reconcileLegacyDefaults(
            rev: Int,
            existing: List<PluginStateEntity>,
        ): List<PluginStateEntity> {
            if (rev >= DEFAULTS_REV) return existing
            return existing.map { row ->
                if (row.pluginId in DEFAULT_ENABLED_PLUGINS && !row.enabled) row.copy(enabled = true) else row
            }
        }

        /**
         * 为没有开关记录的插件补默认状态（纯函数，便于单测）。
         *
         * 已有记录代表用户显式选择，一律保留；默认状态显式落库后，`disable()` 才记得住
         * 用户主动关掉白名单插件，不会在下次启动时被重新打开。
         */
        internal fun missingDefaultStates(
            existing: Collection<PluginStateEntity>,
            discovered: Collection<String>,
            versionOf: (String) -> String = { "" },
            now: Long = System.currentTimeMillis(),
        ): List<PluginStateEntity> {
            val known = existing.map { it.pluginId }.toSet()
            // 只对完全没有开关记录的插件补行；白名单内/外都写显式的 enabled 值，
            // 这样禁用白名单插件能持久化，新装插件也不会被误当成用户已开启。
            return discovered.filter { it !in known }.map { id ->
                PluginStateEntity(
                    pluginId = id,
                    enabled = id in DEFAULT_ENABLED_PLUGINS,
                    version = versionOf(id),
                    failedCount = 0,
                    installedAt = now,
                )
            }
        }
    }

    private val userRoot: File get() = File(context.filesDir, USER_PLUGIN_DIR)
    private val builtinRoot: File get() = File(context.filesDir, BUILTIN_PLUGIN_DIR)

    // ---- 启动扫描与依赖校验 ----
    /** App 启动时调用：展开 assets 内置插件、扫描目录、补齐默认开关、恢复上次开启的插件、注册工具。 */
    suspend fun start(): List<PluginManifest> {
        audit.pruneExpired()
        copyBuiltinPlugins()
        purgeBuiltinConflictingUserPlugins()
        val found = scan()
        // ---- 默认开关补齐 ----
        // 必须把白名单/非白名单的初始状态显式写进 plugin_state，而不是只在内存里算默认值：
        // 否则用户主动关掉白名单插件后，下次启动仍会被当成无记录重新打开。
        val dao = db.pluginStateDao()
        val stored = dao.all()
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val rev = prefs.getInt(KEY_DEFAULTS_REV, 0)
        val existing = reconcileLegacyDefaults(rev, stored)
        if (rev < DEFAULTS_REV) {
            // 收口改动落库后再记版本号：中途被杀最多重跑一次，结果一致。
            stored.indices.filter { stored[it] != existing[it] }.forEach { dao.put(existing[it]) }
            prefs.edit().putInt(KEY_DEFAULTS_REV, DEFAULTS_REV).apply()
        }
        val discovered = synchronized(lock) { manifests.keys.toList() }
        val defaults = missingDefaultStates(
            existing = existing,
            discovered = discovered,
            versionOf = { id -> synchronized(lock) { manifests[id]?.version }.orEmpty() },
        )
        defaults.forEach { dao.put(it) }
        // 已有记录优先、补齐记录兜底：两者合并后统一启用，绝不覆盖用户已有选择。
        val enabled = (existing + defaults).filter { it.enabled }.map { it.pluginId }
        enabled.forEach { enable(it) }
        refreshTools()
        return found
    }

    /**
     * 启动清理：系统内置包优先，自动删除用户目录里与内置 id 冲突的旧导入包。
     *
     * 典型场景：用户先导入了象棋 zip，随后 APK 升级把象棋收进默认插件；
     * 若不清理，旧的用户副本会以 authorId.pluginId 并存，导致仍显示旧象棋。
     * 连带清理设置与开关记录（含 Keystore 引用），避免残留状态影响重建。
     */
    private suspend fun purgeBuiltinConflictingUserPlugins() {
        val builtinIds = listDirs(builtinRoot).map { it.name }.toSet()
        if (builtinIds.isEmpty()) return
        val entries = listDirs(userRoot).map { dir ->
            val manifestFile = PluginManifest.findFile(dir)
            val manifestId = manifestFile?.let {
                runCatching { PluginManifest.load(it).id }.getOrNull()
            }
            dir.name to manifestId
        }
        conflictingUserIds(builtinIds, entries).forEach { dirName ->
            val manifestId = entries.firstOrNull { it.first == dirName }?.second
            listOfNotNull(dirName, manifestId).distinct().forEach { id ->
                runCatching {
                    db.pluginSettingDao().allFor(id).forEach { entry ->
                        if (entry.value.startsWith("ks:")) vault.remove(entry.value)
                    }
                    db.pluginSettingDao().deleteAllFor(id)
                    db.pluginStateDao().delete(id)
                }
            }
            runCatching { File(userRoot, dirName).deleteRecursively() }
            audit.log("removed user plugin $dirName conflicting with builtin plugin")
        }
    }

    /** 扫描用户目录 + assets 内置插件，读取 manifest。只登记清单，不建 state。 */
    suspend fun scan(): List<PluginManifest> = mutex.withLock {
        val found = mutableMapOf<String, PluginManifest>()
        val resolvedDirs = mutableMapOf<String, File>()
        val foundReadmes = mutableMapOf<String, String>()
        val builtinIdsScanned = mutableSetOf<String>()
        val newAliases = mutableMapOf<String, String>()
        // 内置先登记，用户导入同 id 时用 authorId 命名空间并存。
        val builtinDirs = listDirs(builtinRoot)
        val dirs = (builtinDirs + listDirs(userRoot)).associateBy { it.name }
        dirs.forEach { (_, dir) ->
            val file = PluginManifest.findFile(dir) ?: return@forEach
            runCatching {
                val manifest = PluginManifest.load(file)
                validate(manifest)
                val base = manifest.id
                val namespaced = "${manifest.authorId}.$base"
                val canonical = if (found.containsKey(base)) namespaced else base
                if (found.size >= MAX_PLUGINS && canonical !in found) {
                    audit.log("plugin limit reached, skip $canonical")
                    return@runCatching
                }
                found[canonical] = manifest
                resolvedDirs[canonical] = dir
                // README 扫描时就随清单一起读进缓存：详情页对关闭中的插件也要能看说明，
                // 不能等 enable() 才加载（关闭插件时也不清掉）。
                manifest.readme.takeIf { it.isNotBlank() }?.let { name ->
                    runCatching {
                        File(dir, name).takeIf { it.isFile }?.readText(Charsets.UTF_8)
                    }.getOrNull()?.take(MAX_README_CHARS)?.let { foundReadmes[canonical] = it }
                }
                if (builtinDirs.any { it.name == dir.name }) builtinIdsScanned += canonical
                newAliases[namespaced] = canonical
                newAliases.putIfAbsent(base, canonical)
            }.onFailure { audit.log("manifest invalid in ${dir.name}: ${it.message}") }
        }
        // 依赖与 API 兼容校验必须在全部 manifest 扫完后做：依赖可能排在后面。
        // 不满足的依赖方自己被剔除（连同它的目录/别名），被依赖方不受影响。
        val available = found.mapValues { it.value.version }
        val rejected = found.filter { (canonicalId, manifest) ->
            val reason = dependencyFailure(manifest, available, newAliases)
            if (reason != null) audit.log("[$canonicalId] load rejected: $reason")
            reason != null
        }.keys
        rejected.forEach { canonicalId ->
            found.remove(canonicalId)
            resolvedDirs.remove(canonicalId)
            foundReadmes.remove(canonicalId)
            builtinIdsScanned.remove(canonicalId)
            newAliases.entries.removeIf { it.value == canonicalId }
        }
        synchronized(lock) {
            manifests.clear()
            manifests.putAll(found)
            sourceDirs.clear()
            sourceDirs.putAll(resolvedDirs)
            readmes.clear()
            readmes.putAll(foundReadmes)
            builtinIds.clear()
            builtinIds.addAll(builtinIdsScanned)
            aliases.clear()
            aliases.putAll(newAliases)
        }
        found.values.sortedBy { it.id }
    }

    /**
     * 依赖校验纯函数：返回拒绝原因，null 表示通过。
     * 依次检查 API 兼容区间、依赖插件是否存在、版本是否达标。
     * [aliases] 用于把依赖里写的裸 id / authorId.pluginId 归一到内部 id。
     */
    internal fun dependencyFailure(
        manifest: PluginManifest,
        available: Map<String, String>,
        aliases: Map<String, String>,
    ): String? {
        if (!manifest.apiCompatible()) {
            return "api version ${PluginManifest.HOST_API_VERSION} outside [${manifest.apiVersionMin},${manifest.apiVersionMax}]"
        }
        manifest.dependsOn.forEach { dep ->
            val depId = aliases[dep.id] ?: dep.id
            val depVersion = available[depId]
                ?: available[dep.id]
                ?: return "missing dependency ${dep.id}"
            if (!versionAtLeast(depVersion, dep.minVersion))
                return "dependency ${dep.id} needs >= ${dep.minVersion}, found $depVersion"
        }
        return null
    }

    /**
     * 校验输入。
     * @param manifest 输入参数 manifest
     */
    private fun validate(manifest: PluginManifest) {
        require(manifest.id.matches(Regex("[a-zA-Z0-9._-]+"))) { "invalid plugin id" }
        require(manifest.authorId.matches(Regex("[a-zA-Z0-9_-]+"))) { "invalid author id" }
        require(manifest.entry.endsWith(".lua") || manifest.entry.endsWith(".luac")) {
            "entry must be a lua/luac file"
        }
        require(manifest.timers.all { it.intervalMinutes >= 15 }) {
            "timer interval must be >= 15 minutes"
        }
        require(manifest.triggers.all { it.isValid }) {
            "invalid trigger declaration"
        }
        manifest.webview?.let { spec ->
            require(spec.isValid) { "invalid webview entry" }
            require("ui:webview" in manifest.permissions) {
                "ui:webview permission required for webview canvas"
            }
        }
        require(manifest.moduleDependencies.all { dep ->
            dep.plugin.matches(Regex("[a-zA-Z0-9._-]+")) && dep.modules.all { rel ->
                rel.endsWith(".lua") && !rel.startsWith("/") && !rel.contains("\\") &&
                    !rel.split("/").contains("..")
            }
        }) { "invalid module dependency" }
    }

    // ---- 只读数据源与能力快照 ----
    /**
     * 构造插件只读数据源：严格绑定当前 runtime 的会话 id，所有查询都走 DAO 的会话过滤。
     *
     * HostBridge 的方法在 plugin-lua 单线程同步调用，DB 是 suspend DAO，
     * 这里用 runBlocking(Dispatchers.IO) 等这一次读完成（与 resolveDeepSeekKey 同口径），
     * 不会阻塞 UI，也不会把结果写回任何会话或模型上下文。
     */
    private fun readOnlySourceFor(runtime: PluginRuntime) = object : PluginReadOnlySource {
        /** 返回当前 runtime 绑定的会话 id，无会话上下文时为 -1。 */
        override fun currentConversationId(): Long = runtime.conversationId()

        /** 在当前 IO 协程里按会话过滤读取最近消息，再交给 [PluginHostData.historyRead] 做有界裁剪；无会话上下文直接拒绝。 */
        override fun historyRead(reqJson: String): String = runBlocking(Dispatchers.IO) {
            val convId = runtime.conversationId()
            if (convId < 0) return@runBlocking "{\"ok\":false,\"error\":\"无会话上下文\"}"
            val messages = db.messageDao().getLatest(convId, PluginHostData.MAX_HISTORY_LIMIT * 4)
            PluginHostData.historyRead(reqJson, messages, convId)
        }

        /** 按附件 id 查附件行，并在当前会话最近消息里确认归属后交给 [PluginHostData.attachmentRead]；查不到归属一律拒绝，防止跨会话读切片。 */
        override fun attachmentRead(reqJson: String): String = runBlocking(Dispatchers.IO) {
            val convId = runtime.conversationId()
            if (convId < 0) return@runBlocking "{\"ok\":false,\"error\":\"无会话上下文\"}"
            val attachmentId = runCatching {
                Json.parseToJsonElement(reqJson).jsonObject["attachment_id"]
                    ?.jsonPrimitive?.contentOrNull?.toLongOrNull()
            }.getOrNull() ?: return@runBlocking "{\"ok\":false,\"error\":\"请求格式非法\"}"
            val attachment = db.attachmentDao().getById(attachmentId)
            // 只在同一会话最近的消息里确认归属：查不到就当无权，绝不允许跨会话读切片。
            val messages = db.messageDao().getLatest(convId, 160)
            val ownerConv = messages.firstOrNull { msg ->
                msg.attachmentIds.split(',').any { it.trim() == attachmentId.toString() }
            }?.conversationId
            PluginHostData.attachmentRead(reqJson, attachment, ownerConv, convId)
        }
    }

    /**
     * 构造当前会话对应的服务商能力快照源（只读、不接触任何 API Key）。
     *
     * 角色绑定服务优先，其次默认服务；文件解析跟随服务商配置，
     * 角色手掌能力由聊天发送侧单独门控。任何查询失败都回落全关快照（fail-closed）。
     */
    private fun capabilitySourceFor(runtime: PluginRuntime): () -> ProviderCapabilitySnapshot = {
        runCatching {
            runBlocking(Dispatchers.IO) {
                val convId = runtime.conversationId()
                val companion = convId.takeIf { it > 0 }
                    ?.let { db.conversationDao().getById(it) }
                    ?.let { db.companionDao().getById(it.companionId) }
                val provider = companion?.boundProviderId?.takeIf { it > 0 }
                    ?.let { db.aiProviderDao().getById(it) }
                    ?: db.aiProviderDao().getDefault()
                    ?: return@runBlocking ProviderCapabilitySnapshot.EMPTY
                val props = AiPropertyOverride.resolve(
                    temperature = companion?.aiTemperature ?: AiPropertyOverride.DEFAULT_TEMPERATURE,
                    thinkingMode = companion?.aiThinkingMode ?: 0,
                )
                ProviderCapabilityBridge.snapshot(
                    AiEndpointConfig(
                        baseUrl = provider.baseUrl,
                        model = provider.model,
                        temperature = props.temperature,
                        maxOutputTokens = provider.maxOutputTokens,
                        // 能力快照只关心开关与公开文档地址，绝不解密 / 传递密钥。
                        apiKey = "",
                        supportsVision = provider.supportsVision,
                        supportsWebSearch = provider.supportsWebSearch,
                        supportsFileParsing = provider.supportsFileParsing,
                    ),
                )
            }
        }.getOrDefault(ProviderCapabilitySnapshot.EMPTY)
    }

    // ---- 插件启停与设置管理 ----
    /** 启用插件：建 state → 开安全库 → 注册宿主 API → 载入入口 → 探测钩子。 */
    suspend fun enable(requestedId: String): Result<Unit> {
        val pluginId = canonical(requestedId)
        val manifest = synchronized(lock) { manifests[pluginId] }
            ?: return Result.failure(IllegalArgumentException("unknown plugin $pluginId"))
        if (synchronized(lock) { runtimes.size } >= MAX_PLUGINS)
            return Result.failure(IllegalStateException("too many plugins enabled"))

        val runtime = PluginRuntime(pluginId, context.assets)
        return runtime.initialize().mapCatching {
            val dir = synchronized(lock) { sourceDirs[pluginId] }
                ?: error("plugin dir missing: $pluginId")
            val loaded = loadSettings(pluginId, manifest)
            settingsCache[pluginId] = loaded
            // bridge 持有的 settings 引用必须与 HostApi 是同一个 map
            val shared = settingsCache.getValue(pluginId)
            val hostBridge = AndroidHostBridge(
                context, db, audit, shared, manifest.permissions.toSet(), scope,
                dir.parentFile ?: context.filesDir,
                dependencyReader = { providerId, rel -> readEntry(providerId, rel) },
                isBuiltin = synchronized(lock) { pluginId in builtinIds },
                eventSink = { event -> enqueueEvent(event) },
                readOnlySource = readOnlySourceFor(runtime),
                capabilitySource = capabilitySourceFor(runtime),
            )
            runtime.registerHost { lua ->
                HostApi(
                    lua = lua, pluginId = pluginId,
                    permissions = manifest.permissions.toSet(),
                    settings = shared, vault = vault, bridge = hostBridge,
                    moduleDependencies = manifest.moduleDependencies,
                    conversationIdProvider = runtime::conversationId,
                ).register()
            }.getOrThrow()
            if (manifest.entry.endsWith(".luac")) {
                // 构建期/导入期已编译的字节码：直接装载，不重复编译。
                runtime.loadBytes(File(dir, manifest.entry).readBytes(), "=$pluginId").getOrThrow()
            } else {
                // 源码入口（debug 构建 / 用户导入的源码插件）：即时编译成字节码并缓存，
                // 同一插件反复开关时直接复用，省掉每次的解析/编译。
                val source = readEntry(pluginId, manifest.entry)
                    ?: error("plugin entry not found: ${manifest.entry}")
                runtime.loadCached(source, "=$pluginId").getOrThrow()
            }
            runtime.detectHooks(HOOK_NAMES)
            val skillGroup = manifest.skill.mapNotNull { name ->
                readEntry(pluginId, name)?.take(MAX_SKILL_CHARS)?.let { name to it }
            }
            if (skillGroup.isNotEmpty()) skillGroups[pluginId] = skillGroup
            manifest.readme.takeIf { it.isNotBlank() }?.let { name ->
                readmes[pluginId] = readEntry(pluginId, name)?.take(MAX_README_CHARS).orEmpty()
            }
            synchronized(lock) {
                runtimes[pluginId] = runtime
                bridges[pluginId] = hostBridge
            }
            callHookInternal(pluginId, runtime, "on_load", buildContext(pluginId).toString())
            db.pluginStateDao().put(
                PluginStateEntity(pluginId, true, manifest.version, 0)
            )
            audit.log("[$pluginId] enabled v${manifest.version}")
            refreshTools()
        }.onFailure {
            runtime.close()
            audit.log("[$pluginId] enable failed: ${it.message}")
        }
    }

    /** 禁用插件：关 state、清内存缓存，设置数据保留（用户再启用时配置还在）。 */
    suspend fun disable(requestedId: String) {
        val pluginId = canonical(requestedId)
        val runtime = synchronized(lock) {
            bridges.remove(pluginId)
            runtimes.remove(pluginId)
        }
        runtime?.close()
        skillGroups.remove(pluginId)
        // 关闭只停运行时，README 留在缓存里：插件详情页对关闭中的插件仍可查看说明
        db.pluginStateDao().get(pluginId)?.copy(enabled = false)?.let {
            db.pluginStateDao().put(it)
        }
        refreshTools()
        audit.log("[$pluginId] disabled")
    }

    /**
     * 卸载：先清 Keystore 引用，再删设置与状态，最后关 state。
     * **系统插件（内置）不可卸载**——执行层守卫，绕过 UI 直接调用也拦得住。
     * 返回 true 表示真的卸载了，false 表示被守卫拒绝。
     */
    suspend fun uninstall(requestedId: String): Boolean {
        val pluginId = canonical(requestedId)
        val builtinSnapshot = synchronized(lock) { builtinIds.toSet() }
        if (!uninstallAllowed(pluginId, builtinSnapshot)) {
            audit.log("[$pluginId] uninstall denied: builtin plugin")
            return false
        }
        disable(pluginId)
        db.pluginSettingDao().allFor(pluginId).forEach { entry ->
            if (entry.value.startsWith("ks:")) vault.remove(entry.value)
        }
        db.pluginSettingDao().deleteAllFor(pluginId)
        db.pluginStateDao().delete(pluginId)
        synchronized(lock) {
            sourceDirs[pluginId]?.deleteRecursively()
            sourceDirs.remove(pluginId)
            manifests.remove(pluginId)
            readmes.remove(pluginId)
            settingsCache.remove(pluginId)
        }
        audit.log("[$pluginId] uninstalled")
        return true
    }

    /** 读取设置：DB 值优先，manifest default 兜底（不落库，升级加项不用 migration）。 */
    suspend fun settingsOf(requestedId: String): Map<String, String> {
        val pluginId = canonical(requestedId)
        val manifest = synchronized(lock) { manifests[pluginId] }
            ?: return emptyMap()
        val stored = db.pluginSettingDao().allFor(pluginId).associate { it.key to it.value }
        val result = mutableMapOf<String, String>()
        manifest.flattenSettings().forEach { def ->
            result[def.key] = stored[def.key] ?: def.default
        }
        stored.forEach { (k, v) -> if (k.startsWith(AndroidHostBridge.KV_PREFIX)) result[k] = v }
        return result
    }

    /** 用户改设置：校验类型 → 写缓存与 DB → 通知插件。 */
    suspend fun setSetting(requestedId: String, key: String, value: String): Result<Unit> {
        val pluginId = canonical(requestedId)
        val manifest = synchronized(lock) { manifests[pluginId] }
            ?: return Result.failure(IllegalArgumentException("unknown plugin $pluginId"))
        val def = manifest.flattenSettings().firstOrNull { it.key == key }
        if (def == null && !key.startsWith(AndroidHostBridge.KV_PREFIX))
            return Result.failure(IllegalArgumentException("undeclared setting $key"))
        if (def != null && !pluginSettingValueValid(def, value))
            return Result.failure(IllegalArgumentException("invalid value for $key"))

        val shared = settingsCache.getOrPut(pluginId) { mutableMapOf() }
        val old = shared[key]
        val effective = if (def?.isSecret == true && !value.startsWith("ks:")) {
            if (value.isBlank()) "" else old?.takeIf { it.startsWith("ks:") } ?: vault.encrypt(value)
        } else value
        if (old?.startsWith("ks:") == true && old != effective) vault.remove(old)
        shared[key] = effective
        val saved = runCatching {
            db.pluginSettingDao().put(
                PluginSettingEntity(pluginId, key, effective, def?.type ?: AndroidHostBridge.TYPE_KV)
            )
        }
        if (saved.isFailure) {
            if (old == null) shared.remove(key) else shared[key] = old
            return Result.failure(saved.exceptionOrNull() ?: IllegalStateException("db failed"))
        }
        callHook(pluginId, "on_settings_changed", key, effective)
        // 工具规格可能随设置变化（例如理科人设与工具箱按开关注册四个工具），保存后重建注册表。
        if (manifest.isTool) refreshTools()
        audit.log("[$pluginId] setting $key updated")
        return Result.success(Unit)
    }

    /**
     * 加载插件设置。
     * @param pluginId 输入参数 pluginId
     * @param manifest 输入参数 manifest
     */
    private suspend fun loadSettings(pluginId: String, manifest: PluginManifest): MutableMap<String, String> {
        val stored = db.pluginSettingDao().allFor(pluginId).associate { it.key to it.value }
        val out = mutableMapOf<String, String>()
        manifest.flattenSettings().forEach { def -> out[def.key] = stored[def.key] ?: def.default }
        stored.forEach { (k, v) -> if (k.startsWith(AndroidHostBridge.KV_PREFIX)) out[k] = v }
        return out
    }

    // ---- 提示词、出站改写与主动触发 ----
    /**
     * 向所有启用了提示词增强的插件分发事件，返回按 id 排序的片段。
     *
     * 纳入范围的不只有 `kind=prompt`：manifest 里写了 [PluginManifest.promptText] 的插件
     * 也算——这样用户插件只改发行 json 就能声明能力提示，不必为一段静态文本写 Lua。
     * 没导出 `on_prompt` 时走 [PluginRuntime.callHook] 直接跳过，不记失败。
     */
    suspend fun onPrompt(ctxJson: String): List<PluginPromptFragment> {
        drainEvents()
        val enabled = synchronized(lock) {
            runtimes.filter { (id, _) ->
                val manifest = manifests[id]
                manifest?.isPrompt == true || manifest?.promptText?.isNotBlank() == true
            }.toSortedMap()
        }
        // 会话 id 从 ctx 里取出来注入 runtime，让 on_prompt 里的 host_chat_* 按会话隔离。
        // 取不到（如 debug 探针传的 ctx）就保持 -1，不误读别的会话。
        val convId = runCatching {
            Json.parseToJsonElement(ctxJson).jsonObject["conversation_id"]?.jsonPrimitive?.contentOrNull
                ?.toLongOrNull() ?: -1L
        }.getOrDefault(-1L)
        return enabled.mapNotNull { (id, runtime) ->
            val declared = synchronized(lock) { manifests[id]?.promptText.orEmpty() }
            val skill = synchronized(lock) { PluginSkills.shared(skillGroups[id].orEmpty()) }
            runtime.setConversationId(convId)
            runCatching {
                val result = runtime.callHook("on_prompt", ctxJson)
                result.exceptionOrNull()?.let { noteFailure(id, it) }
                mergePromptFragment(id, declared, result.getOrNull() as? String, skill)
                    ?.copy(enhancement = synchronized(lock) { manifests[id]?.promptEnhancement == true })
            }.onFailure { noteFailure(id, it) }.getOrNull()
        }
    }

    /**
     * 出站文本改写：只改发给 AI 的文本，不碰落库内容 / 用户气泡。
     *
     * 典型用途：石头剪刀布里用户出的拳对自己可见、但要瞒着 AI。插件在 [on_outbound]
     * 里识别拳名存入会话隔离存储（host_chat_* 依赖下面的会话 id），再返回脱敏文本。
     * 按插件 id 排序取第一个非空改写；没有插件接管就返回原文。
     */
    suspend fun onOutbound(text: String, conversationId: Long): String {
        drainEvents()
        val enabled = synchronized(lock) { runtimes.toSortedMap() }
        enabled.forEach { (id, runtime) ->
            if (!runtime.hasHook("on_outbound")) return@forEach
            val ctxJson = buildJsonObject {
                put("text", text)
                put("conversation_id", conversationId)
            }.toString()
            runtime.setConversationId(conversationId)
            val rewritten = runCatching {
                runtime.call("on_outbound", ctxJson).getOrNull()?.firstOrNull() as? String
            }.onFailure { noteFailure(id, it) }.getOrNull()
            if (!rewritten.isNullOrEmpty()) return rewritten
        }
        return text
    }

    /** 用户点发送前：返回第一个要求改写/取消的结果。 */
    suspend fun onBeforeSend(ctxJson: String): PluginAction? =
        firstAction("on_before_send", ctxJson)

    /** Slash 命令：返回第一个插件给出的动作。 */
    suspend fun onCommand(command: String, argsJson: String): PluginAction? =
        firstAction("on_command", command, argsJson)

    /** 定时器事件。 */
    suspend fun onTimer(id: String): PluginAction? = firstAction("on_timer", id)

    /**
     * 主动触发安全点：评估所有已启用且声明了 `on_trigger` 的插件触发器，
     * 命中后逐个调钩子、校验动作白名单，并把 `notify` 交给受控通知通道。
     *
     * 关键词触发由聊天发送前调用；daily / idle 由后台周期 Worker 调用。
     * [conversationId] 注入 runtime 供 `on_trigger` 读同会话状态，-1 表示无会话上下文。
     */
    suspend fun evaluateTriggers(
        req: PluginTriggerEvaluator.Request,
        conversationId: Long = -1L,
    ): List<PluginAction> {
        val enabled = synchronized(lock) { runtimes.toSortedMap() }
        val candidates = enabled.mapNotNull { (id, runtime) ->
            if (!runtime.hasHook("on_trigger")) return@mapNotNull null
            synchronized(lock) { manifests[id]?.triggers.orEmpty() }
                .map { PluginTriggerEvaluator.Candidate(id, it) }
        }.flatten()
        val hits = PluginTriggerEvaluator.evaluate(candidates, req, triggerLastFired)
        val out = ArrayList<PluginAction>(hits.size)
        hits.forEach { hit ->
            val runtime = enabled[hit.pluginId] ?: return@forEach
            runtime.setConversationId(conversationId)
            val ctx = buildJsonObject {
                put("trigger_id", hit.triggerId)
                put("type", hit.type)
                put("reason", hit.reason)
                put("conversation_id", conversationId)
            }.toString()
            val action = runCatching {
                val raw = runtime.call("on_trigger", ctx).getOrNull()?.firstOrNull() as? String
                    ?: return@forEach
                PluginAction.parse(hit.pluginId, raw)
            }.onFailure { noteFailure(hit.pluginId, it) }.getOrNull()
                ?: return@forEach
            if (action.name !in ALLOWED_ACTIONS) {
                audit.log("[${hit.pluginId}] unknown action ${action.name}")
                return@forEach
            }
            deliverAction(hit.pluginId, action)
            out += action
        }
        return out
    }

    /**
     * 后台回调动作的统一受控出口：只处理 notify，且必须显式声明 `system:notify`。
     * 其他动作（如 open_url / launch_app）不能在后台无用户确认时自动执行。
     */
    suspend fun deliverAction(pluginId: String, action: PluginAction): Boolean {
        if (action.name != "notify") return false
        val perms = synchronized(lock) { manifests[pluginId]?.permissions?.toSet().orEmpty() }
        if ("system:notify" !in perms) {
            audit.log("[$pluginId] notify denied: missing system:notify")
            return false
        }
        val ok = PluginNotifier.notify(
            context.applicationContext, pluginId,
            action.stringField("title"),
            action.stringField("message").ifBlank { action.stringField("text") },
        )
        audit.log("[$pluginId] notify ${if (ok) "sent" else "skipped"}")
        return ok
    }

    /**
     * 首个动作。
     * @param hook 输入参数 hook
     * @param args 输入参数 args
     */
    private suspend fun firstAction(hook: String, vararg args: Any?): PluginAction? {
        val enabled = synchronized(lock) { runtimes.toSortedMap() }
        enabled.forEach { (id, runtime) ->
            if (!runtime.hasHook(hook)) return@forEach
            val action = runCatching {
                val raw = runtime.call(hook, *args).getOrNull()?.firstOrNull() as? String
                    ?: return@forEach
                PluginAction.parse(id, raw)
            }.onFailure { noteFailure(id, it) }.getOrNull()
            if (action != null && action.name in ALLOWED_ACTIONS) return action
            if (action != null) audit.log("[$id] unknown action ${action.name}")
        }
        return null
    }

    /**
     * 事件入队：容量上限内返回 true。调用方是插件 Lua 线程，入队是非阻塞的。
     * 队列计数用 CAS 维护，避免并发 emit 越过上限。
     */
    private fun enqueueEvent(event: PluginEvent): Boolean {
        while (true) {
            val size = eventQueueSize.get()
            if (size >= MAX_EVENT_QUEUE) {
                audit.log("[${event.source}] event queue full, dropped: ${event.topic.take(60)}")
                return false
            }
            if (eventQueueSize.compareAndSet(size, size + 1)) break
        }
        eventQueue.add(event)
        return true
    }

    // ---- 事件队列与钩子调用 ----
    /**
     * 在安全点分发事件：从队列取出最多 [MAX_EVENTS_PER_DRAIN] 条，逐个投递给订阅 `on_event` 的插件。
     * - 会话隔离：只投给 conversationId 相同（或事件来自 -1 的非会话上下文）的插件；
     * - 防自环：跳过事件源插件自己；
     * - 不重入：这里在 Manager 协程里调用各插件 runtime，彼此是独立 LuaState，且 plugin-lua 单线程串行，
     *   投递期间订阅者若再次 emit 只会入队，留到下一轮 drain，不会递归。
     */
    suspend fun drainEvents() {
        repeat(MAX_EVENTS_PER_DRAIN) {
            val event = eventQueue.poll() ?: return
            eventQueueSize.decrementAndGet()
            val subscribers = synchronized(lock) {
                runtimes.filter { (id, runtime) ->
                    id != event.source && runtime.hasHook("on_event")
                }.toSortedMap()
            }
            val ctx = buildJsonObject {
                put("source", event.source)
                put("topic", event.topic)
                put("payload", event.payload)
                put("conversation_id", event.conversationId)
            }.toString()
            subscribers.forEach { (id, runtime) ->
                runCatching {
                    runtime.setConversationId(event.conversationId)
                    runtime.call("on_event", event.topic, ctx)
                }.onFailure { noteFailure(id, it) }
            }
        }
    }

    /**
     * 调用插件钩子。
     * @param pluginId 输入参数 pluginId
     * @param hook 输入参数 hook
     * @param args 输入参数 args
     */
    private suspend fun callHook(pluginId: String, hook: String, vararg args: Any?) {
        val runtime = synchronized(lock) { runtimes[pluginId] }
        if (runtime != null && runtime.hasHook(hook)) {
            runCatching { runtime.call(hook, *args) }
                .onFailure { noteFailure(pluginId, it) }
        }
    }

    /** 调用插件钩子（内部）。 */
    private suspend fun callHookInternal(
        pluginId: String, runtime: PluginRuntime, hook: String, vararg args: Any?
    ) {
        if (runtime.hasHook(hook)) {
            runCatching { runtime.call(hook, *args) }
                .onFailure { noteFailure(pluginId, it) }
        }
    }

    /**
     * 记录失败。
     * @param pluginId 输入参数 pluginId
     * @param error 输入参数 error
     */
    private suspend fun noteFailure(pluginId: String, error: Throwable) {
        audit.log("[$pluginId] hook failed: ${error.message}")
        val count = synchronized(lock) { runtimes[pluginId]?.consecutiveFailures ?: 0 }
        if (count >= MAX_FAILURES) {
            disable(pluginId)
            audit.log("[$pluginId] auto-disabled after $count failures")
        }
    }

    /**
     * 构建上下文。
     * @param pluginId 输入参数 pluginId
     */
    private fun buildContext(pluginId: String): JsonObject = buildJsonObject {
        put("plugin_id", pluginId)
        put("enabled", true)
    }

    // ---- 工具注册与查询接口 ----
    /** 把插件导出的 `spec()` 转成 ToolSpec 并注册到工具注册表。 */
    suspend fun refreshTools() {
        toolRegistry.clear()
        synchronized(lock) { toolOwners.clear() }
        val enabled = synchronized(lock) {
            runtimes.filter { manifests[it.key]?.isTool == true }.toSortedMap()
        }
        enabled.forEach { (id, runtime) ->
            runCatching {
                // 一个插件可以导出多个工具：优先读 specs()（JSON 数组），没有就兼容老的 spec()。
                val multi = runtime.call("specs").getOrNull()?.firstOrNull() as? String
                val elements = if (!multi.isNullOrBlank()) {
                    json.parseToJsonElement(multi) as? JsonArray ?: JsonArray(emptyList())
                } else {
                    val raw = runtime.call("spec").getOrNull()?.firstOrNull() as? String
                        ?: return@runCatching
                    JsonArray(listOf(json.parseToJsonElement(raw)))
                }
                elements.forEach { element ->
                    val spec = element as? JsonObject ?: return@forEach
                    val name = spec["name"]?.jsonPrimitive?.contentOrNull ?: return@forEach
                    val description = spec["description"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val brief = spec["brief"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val whenHint = spec["when"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val params = spec["parameters"] as? JsonObject ?: buildJsonObject {
                        put("type", "object")
                    }
                    val toolSpec = ToolSpec(
                        name = name,
                        description = description,
                        parameters = params,
                        brief = brief,
                        whenHint = whenHint,
                        skill = synchronized(lock) {
                            PluginSkills.forTool(name, skillGroups[id].orEmpty())
                        },
                    )
                    toolRegistry.register(toolSpec, PluginToolHandler(id, runtime, name))
                    synchronized(lock) { toolOwners[name] = id }
                }
            }.onFailure { audit.log("[$id] spec failed: ${it.message}") }
        }
    }

    /** 模型请求看这个工具怎么用时取 SKILL.md；没有就返回空串。 */
    fun skillFor(toolName: String): String = toolRegistry.skillOf(toolName)

    /** 气泡上显示的插件简短名称：优先 manifest.name，其次工具短说明。 */
    fun displayNameForTool(toolName: String): String {
        val name = synchronized(lock) { toolOwners[toolName]?.let { manifests[it]?.name } }.orEmpty()
        return name.ifBlank { toolRegistry.briefOf(toolName) }.ifBlank { toolName }
    }

    /** 稳定区用的短目录；插件开关不变时逐字节稳定。 */
    fun toolCatalog(): String = toolRegistry.catalogText()

    /** 稳定区用的能力清单条目，由各工具的 when 声明自动拼成；插件开关不变时逐字节稳定。 */
    fun toolHints(): String = toolRegistry.hintsText()

    /** 工具名 → 所属插件 id，供调用方把工具调用关联到结构化日志。 */
    fun pluginIdForTool(toolName: String): String = synchronized(lock) {
        toolOwners[toolName].orEmpty()
    }

    /** 读取最近插件 / 工具结构化日志（新→旧），供设置页日志面板筛选展示。 */
    suspend fun recentLogs(limit: Int = 80, category: String? = null, pluginId: String? = null) =
        audit.recent(limit = limit, category = category, pluginId = pluginId)

    /** 清空全部插件日志；界面入口必须二次确认。 */
    suspend fun clearLogs() = audit.clear()

    /**
     * 准备并返回插件的工具调用记录 Markdown 文件（没有记录时写入抬头与暂无记录）。
     * 供插件设置页直接打开预览；先等排队中的记录落盘，避免刚调用完只看到旧内容。
     *
     * @param requestedId 插件 id（支持 authorId.pluginId 别名）
     */
    fun toolTraceFile(requestedId: String): File {
        val id = canonical(requestedId)
        flushTrace()
        val name = synchronized(lock) { manifests[id]?.name }.orEmpty().ifBlank { id }
        return traceStore.ensure(id, "$name · 工具调用记录", TRACE_INTRO)
    }

    /** 等待排队中的工具调用记录全部落盘，超时直接放行不阻塞界面。 */
    private fun flushTrace() {
        runCatching { traceExecutor.submit {}.get(2, TimeUnit.SECONDS) }
    }

    /**
     * 工具所属插件声明的权限；用于调用前判断要不要弹 Android 系统权限框。
     * 出行服务的权限是并集：高德路线与指定城市天气不需要定位，别连带弹定位框；
     * 地铁规划与地铁信息的 GPS 识别才需要定位。
     */
    fun permissionsForTool(toolName: String): Set<String> = synchronized(lock) {
        val all = toolOwners[toolName]?.let { manifests[it]?.permissions?.toSet() }.orEmpty()
        if (toolName == "amap_route" || toolName == "city_weather") all - "location" else all
    }

    private inner class PluginToolHandler(
        private val pluginId: String,
        private val runtime: PluginRuntime,
        private val toolName: String,
    ) : ToolHandler {
        /**
         * 处理。
         * @param call 输入参数 call
         */
        override suspend fun handle(call: ToolCall): ToolResult {
            // 工具调用前投递上一轮攒下的事件（安全点）；再处理本工具。
            drainEvents()
            // 先把会话 id 注入 runtime，让 host_chat_get/set 在本次调用里读到正确分区；
            // 所有访问都在 plugin-lua 单线程上串行，不会和别的会话交错。
            runtime.setConversationId(call.conversationId)
            val result = runCatching {
                // 多工具插件用 handle_tool(name,args)；老插件仍只有 handle(args)，自动回退。
                val multi = runCatching {
                    runtime.call("handle_tool", toolName, call.arguments)
                        .getOrNull()?.firstOrNull() as? String
                }.getOrNull()
                multi ?: (runtime.call("handle", call.arguments).getOrNull()?.firstOrNull() as? String
                    ?: error("empty tool result"))
            }.onFailure { noteFailure(pluginId, it) }
            return result.fold(
                onSuccess = { raw ->
                    // Lua 用 {"ok":false,...} 表达业务失败；以前这里只看有没有异常，
                    // 导致失败工具也显示成功气泡，模型还可能把错误对象当正常结果读。
                    val declaredOk = runCatching {
                        Json.parseToJsonElement(raw).jsonObject["ok"]?.jsonPrimitive?.booleanOrNull
                    }.getOrNull() ?: true
                    ToolResult(
                        callId = call.id,
                        name = call.name,
                        content = raw.take(MAX_RESULT_CHARS),
                        ok = declaredOk,
                        directReply = ToolDirectReply.parse(raw),
                    )
                },
                onFailure = { ToolResult.failure(call.id, call.name, it.message ?: "插件工具错误") },
            )
        }
    }

    /**
     * 读取插件清单。
     * @param pluginId 输入参数 pluginId
     */
    fun manifestOf(pluginId: String): PluginManifest? =
        synchronized(lock) { manifests[canonical(pluginId)] }
    /**
     * 读取插件说明。
     * @param pluginId 输入参数 pluginId
     */
    fun readmeOf(pluginId: String): String =
        synchronized(lock) { readmes[canonical(pluginId)].orEmpty() }
    /**
     * 是否启用。
     * @param pluginId 输入参数 pluginId
     */
    fun isEnabled(pluginId: String): Boolean =
        synchronized(lock) { canonical(pluginId) in runtimes }
    /**
     * 列出全部插件清单。
     * @return PluginManifest列表
     */
    fun allManifests(): List<PluginManifest> = synchronized(lock) { manifests.values.sortedBy { it.id } }

    /**
     * 读取插件包内自带的 SVG 图标文本（供聊天页+面板渲染）。
     *
     * 图标是插件自己打包的资源（manifest 的 ui.icon 写包内相对路径），不是 App 的系统 drawable：
     * 这样用户插件也能自带图标，卸载/升级时图标跟着包走。路径做白名单校验（相对路径、无 ..、
     * 仅 svg 后缀、大小上限），避免恶意 manifest 借面板读取宿主文件或塞超大图片。
     */
    fun iconSvg(requestedId: String, relativePath: String): String? {
        if (!iconPathAllowed(relativePath)) return null

        val id = canonical(requestedId)
        val dir = synchronized(lock) { sourceDirs[id] } ?: return null
        val file = File(dir, relativePath)
        if (!file.isFile || file.length() > MAX_ICON_BYTES) return null
        return runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    /**
     * 读取清单条目。
     * @param pluginId 输入参数 pluginId
     * @param entry 设置项
     */
    private fun readEntry(pluginId: String, entry: String): String? {
        val dir = synchronized(lock) { sourceDirs[pluginId] } ?: return null
        return File(dir, entry).takeIf { it.isFile }?.readText(Charsets.UTF_8)
    }

    /**
     * 读取插件声明的 HTML 画布页面；未声明、路径越界或资产不合规一律返回 null。
     *
     * 只给画布 WebView 加载，不经 LuaState，不走 host_read_asset；
     * 页面本身单文件内联、无外链资源，由 [CanvasProtocol.htmlAllowed] 兜底校验。
     */
    fun webviewHtml(requestedId: String): String? {
        val id = canonical(requestedId)
        val entry = synchronized(lock) { manifests[id]?.webview?.entry } ?: return null
        val spec = PluginWebViewSpec(entry)
        if (!spec.isValid) return null
        val html = readEntry(id, entry) ?: return null
        return html.takeIf { CanvasProtocol.htmlAllowed(it) }
    }

    /** 画布页面的网络白名单权限（仅 `webview:` 前缀）。 */
    fun webviewPermissions(requestedId: String): Set<String> = synchronized(lock) {
        manifests[canonical(requestedId)]?.permissions?.toSet().orEmpty()
    }

    // ---- 画布直连分发 ----
    /**
     * 画布动作直连：按插件 id 直接调插件自己的 `handle_tool`，不查模型工具注册表。
     *
     * 为什么不走 [ToolBridge.dispatch]：模型侧功能开关（如 calculator 的 enable_calc）会把
     * 对应工具从 `specs()` 里拿掉，注册表里就没有这个名字；但画布的开局工具是固定的
     * 动作通道（launch.tool），若走注册表会报未注册导致画布打不开。这里只要插件已启用
     * 就直接对话，各功能开关由插件在状态里回报（如 toolbox_state.enabled），界面自行禁用。
     *
     * @param requestedId 插件 id（支持 authorId.pluginId 别名）
     * @param tool 工具名，即画布 manifest 的 launch.tool
     * @param argsJson 画布动作参数 JSON
     * @param conversationId 会话 id，供 host_chat_* 按会话隔离读写
     * @return 插件返回的原始 JSON 文本；插件未启用或调用失败返回空串
     */
    suspend fun callCanvasTool(
        requestedId: String,
        tool: String,
        argsJson: String,
        conversationId: Long,
    ): String {
        val id = canonical(requestedId)
        if (id.isBlank() || tool.isBlank()) return ""
        val runtime = synchronized(lock) { runtimes[id] } ?: return ""
        drainEvents()
        runtime.setConversationId(conversationId)
        return runCatching {
            // 多工具插件用 handle_tool(name,args)；老插件只有 handle(args)，自动回退。
            val multi = runCatching {
                runtime.call("handle_tool", tool, argsJson).getOrNull()?.firstOrNull() as? String
            }.getOrNull()
            multi ?: runtime.call("handle", argsJson).getOrNull()?.firstOrNull() as? String ?: ""
        }.onFailure { noteFailure(id, it) }.getOrDefault("")
    }

    /**
     * 列出插件目录。
     * @param root 输入参数 root
     */
    private fun listDirs(root: File): List<File> =
        root.takeIf { it.isDirectory }?.listFiles()?.filter { it.isDirectory }.orEmpty()

    /** assets/plugins/ 是只读资源，启动时展开到 filesDir，便于统一按 File 读取。 */
    private fun copyBuiltinPlugins() {
        val assets = context.assets
        val ids = runCatching { assets.list("plugins") }.getOrNull() ?: return
        // 旧内置插件从 assets 移除后，filesDir 里的展开副本也要清掉，否则会被当成still-installed 插件扫出来。
        listDirs(builtinRoot).filter { it.name !in ids }.forEach { it.deleteRecursively() }
        ids.forEach { id ->
            val dest = File(builtinRoot, id)
            dest.mkdirs()
            /**
             * 遍历。
             * @param prefix 输入参数 prefix
             */
            fun walk(prefix: String) {
                val children = assets.list(prefix) ?: return
                children.forEach { name ->
                    val path = "$prefix/$name"
                    if (!assets.list(path).isNullOrEmpty()) {
                        walk(path)
                    } else {
                        val relative = path.removePrefix("plugins/$id/")
                        val out = File(dest, relative)
                        out.parentFile?.mkdirs()
                        runCatching { assets.open(path).use { it.copyTo(out.outputStream()) } }
                    }
                }
            }
            walk("plugins/$id")
        }
    }
}

// ---- 提示词片段与插件动作 ----
/** `on_prompt` 的返回片段：是否注入 SKILL + 可选追加文本。 */
data class PluginPromptFragment(
    val pluginId: String,
    val injectSkill: Boolean,
    val fragment: String,
    /** 加载时缓存的 SKILL.md 全文，由 Manager 填；单测可缺省。 */
    val skill: String = "",
    /** 是否为角色级提示词增强片段；只有增强类片段受角色开关门控。 */
    val enhancement: Boolean = false,
) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }

        /**
         * 解析。
         * @param pluginId 输入参数 pluginId
         * @param raw 原始输入
         * @param skill 输入参数 skill
         */
        fun parse(pluginId: String, raw: String, skill: String = ""): PluginPromptFragment? {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
            return runCatching {
                val obj = json.parseToJsonElement(trimmed).jsonObject
                PluginPromptFragment(
                    pluginId = pluginId,
                    injectSkill = obj["inject_skill"]?.jsonPrimitive?.booleanOrNull == true,
                    fragment = obj["fragment"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    skill = skill,
                )
            }.getOrNull()
        }
    }
}

/**
 * 合并 manifest 声明式提示词与 Lua `on_prompt` 片段，纯函数便于单测。
 *
 * 两者都为空返回 null（本插件不注入）；声明式在前、Lua 在后，换行分隔；
 * `inject_skill` 只由 Lua 片段决定——声明式字段是纯文本，不该顺带注入整篇 SKILL。
 */
internal fun mergePromptFragment(
    pluginId: String,
    declared: String,
    luaRaw: String?,
    skill: String,
): PluginPromptFragment? {
    val lua = luaRaw?.let { PluginPromptFragment.parse(pluginId, it, skill) }
    val declaredText = declared.trim()
    if (declaredText.isEmpty() && lua == null) return null
    val merged = buildString {
        if (declaredText.isNotEmpty()) append(declaredText)
        if (lua != null && lua.fragment.isNotBlank()) {
            if (isNotBlank()) append('\n')
            append(lua.fragment.trim())
        }
    }
    return PluginPromptFragment(
        pluginId = pluginId,
        injectSkill = lua?.injectSkill == true,
        fragment = merged,
        skill = skill,
    )
}

/** 插件返回的动作。未知 action 由 Manager 忽略并记审计。 */
@Serializable
data class PluginAction(
    val name: String,
    val payload: String = "",
) {
    /** 从动作的 JSON 里取字符串字段（如 text / url / package / message）。 */
    fun stringField(key: String): String = runCatching {
        Json.parseToJsonElement(payload).jsonObject[key]?.jsonPrimitive?.contentOrNull.orEmpty()
    }.getOrDefault("")

    companion object {
        /**
         * 解析。
         * @param pluginId 输入参数 pluginId
         * @param raw 原始输入
         */
        fun parse(pluginId: String, raw: String): PluginAction? {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("{")) return null
            return runCatching {
                val obj = Json.parseToJsonElement(trimmed).jsonObject
                PluginAction(
                    name = obj["action"]?.jsonPrimitive?.contentOrNull ?: "none",
                    payload = trimmed,
                )
            }.getOrNull()
        }
    }
}

/**
 * 取出该插件声明为角色级的设置项（摊平分组），供角色提示词增强页自动生成控件。
 *
 * 只取 [PluginSettingDef.roleScoped] 为 true 的项，其余通用设置仍留在插件设置页。
 * 顺序与 manifest 声明一致，保证页面与模板默认值稳定。
 */
fun PluginManifest.roleSettings(): List<PluginSettingDef> =
    flattenSettings().filter { it.roleScoped }

/** 把扁平 / 两级分组的 manifest 设置摊平，便于读取与校验。 */
fun PluginManifest.flattenSettings(): List<PluginSettingDef> {
    val out = mutableListOf<PluginSettingDef>()
    /**
     * 遍历。
     * @param items 条目列表
     */
    fun walk(items: List<PluginSettingDef>) {
        items.forEach { item ->
            if (item.isSection || item.isGroup) walk(item.items)
            else if (item.key.isNotBlank()) out += item
        }
    }
    walk(settings)
    return out
}
