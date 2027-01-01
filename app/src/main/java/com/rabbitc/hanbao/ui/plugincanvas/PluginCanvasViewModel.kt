package com.rabbitc.hanbao.ui.plugincanvas

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.rabbitc.hanbao.CompanionApp
import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.core.data.db.ConversationEntity
import com.rabbitc.hanbao.core.data.db.MessageEntity
import com.rabbitc.hanbao.core.plugin.CanvasProtocol
import com.rabbitc.hanbao.core.plugin.PluginManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * HTML 画布页的通用状态与逻辑（旧 SVG + tap 坐标 + panel.buttons/components 协议已退役）。
 *
 * 宿主只做三件事：
 * 1. 加载插件 manifest `[webview].entry` 声明的单文件内联 HTML；
 * 2. 把 `canvas://action?d=...` 解码出的动作 JSON 原样 dispatch 给本插件工具；
 * 3. 把工具返回的公开状态 JSON 经 `window.onState` 回灌页面。
 *
 * 状态机与界面都在插件侧；JS 不接触 `host_*`，不自行落库，也不能拿会话 / 密钥。
 * 是否落库由插件 `panel.record` 声明（缺省 false），中间交互一律不进对话。
 * 退出时先取 `review` 再 `stop`，和旧口径一致。
 *
 * @param db 数据库
 * @param manager 插件管理器
 * @param companionId 角色 id
 * @param tool 工具名（插件 spec 里的 name）
 * @param startArgs 进页面时执行的开局参数 JSON
 * @param pluginIdOverride 入口声明的插件 id；缺省时按工具名反查所属插件
 */
class PluginCanvasViewModel(
    private val db: AppDatabase,
    private val manager: PluginManager,
    private val companionId: Long,
    private val tool: String,
    private val startArgs: String,
    pluginIdOverride: String = "",
) : ViewModel() {

    // ---- 状态与输入队列 ----
    /** 画布页状态：HTML 入口 + 脱敏状态 JSON + 终局标记。 */
    data class CanvasState(
        val html: String = "",
        val stateJson: String = "",
        val done: Boolean = false,
        /** 插件在 panel.record 声明的终局落库意图；仅当 done && record 才写会话。 */
        val record: Boolean = false,
        val loading: Boolean = true,
    )

    private val _state = MutableStateFlow(CanvasState())
    /** 画布状态：页面据此渲染 WebView、加载遮罩与结束态。 */
    val state: StateFlow<CanvasState> = _state.asStateFlow()

    private val _event = MutableStateFlow<String?>(null)
    /** 一次性提示事件（画布不可用、工具报错等）；页面弹完提示后调 [consumeEvent] 清空。 */
    val event: StateFlow<String?> = _event.asStateFlow()

    /**
     * 对应插件 id；用于查 manifest 与执行层权限。
     *
     * 入口从 manifest.id 传进来的优先：功能开关会把某个工具从注册表拿掉（如 calculator
     * 关掉 enable_calc 后没有 calc），按工具名反查会落空，画布就没法加载自己的页面。
     */
    private val pluginId: String = pluginIdOverride.ifBlank { manager.pluginIdForTool(tool) }

    /** 页面可见的网络白名单域名（来自 manifest 的 `webview:<域名>` 权限）。 */
    val allowedDomains: List<String> = CanvasProtocol.allowedDomains(
        manager.webviewPermissions(pluginId),
    )

    /** 画布 HTML 入口；为空时提示插件未声明画布。 */
    val canvasHtml: String = manager.webviewHtml(pluginId).orEmpty()

    private var conversationId: Long = 0L
    private var recorded = false

    /** 动作队列：开局参数与之后每一条点击严格串行，避免快速连点被 loading 丢弃或乱序回写。 */
    private val actions = Channel<String>(Channel.UNLIMITED)

    init {
        // 先入队开局参数，保证任何页面点击都排在它之后。
        actions.trySend(startArgs)
        viewModelScope.launch {
            conversationId = ensureConversation()
            for (args in actions) {
                dispatchArgs(args)
            }
        }
    }

    // ---- 会话与工具调用 ----
    /** 单聊一个角色一段会话：没有就建，和 ChatViewModel.ensureConversation 同一口径。 */
    private suspend fun ensureConversation(): Long {
        db.conversationDao().getLatest(companionId)?.let { return it.id }
        val companion = db.companionDao().getById(companionId)
        val created = ConversationEntity(
            companionId = companionId,
            title = "与${companion?.name.orEmpty()}的对话",
        )
        return db.conversationDao().upsert(created)
    }

    /** 直接调用插件工具，拿 raw JSON；不经模型、不落库。 */
    private suspend fun callTool(arguments: String): String = withContext(Dispatchers.IO) {
        // 走宿主画布直连：不查模型工具注册表，避免功能开关关掉 launch.tool 后画布失灵。
        manager.callCanvasTool(pluginId, tool, arguments, conversationId)
    }

    // ---- 动作分发 ----
    /** 页面发来一条动作 JSON：入队串行 dispatch，不再因 loading 静默丢弃连点。 */
    fun onAction(argsJson: String) {
        if (_state.value.done) return
        if (CanvasProtocol.encodeAction(argsJson) == null) return
        actions.trySend(argsJson)
    }

    /** 执行一段参数并把结果渲染进 state；仅当插件声明 panel.record 且终局时落一条。 */
    private suspend fun dispatchArgs(arguments: String) {
        _state.value = _state.value.copy(loading = true)
        val raw = runCatching { callTool(arguments) }.getOrNull().orEmpty()
        val parsed = parse(raw)
        if (parsed == null) {
            // 插件运行时异常会被 ToolBridge 包成纯文本失败；留一条原始摘要便于定位，避免只看到笼统提示。
            Log.w("PluginCanvas", "tool $tool returned unparsable result: ${raw.take(300)}")
            _event.value = "画布暂不可用，请检查插件是否已启用"
            _state.value = _state.value.copy(loading = false)
            return
        }
        if (!parsed.ok && parsed.error.isNotBlank()) {
            _event.value = parsed.error
            _state.value = _state.value.copy(loading = false)
            return
        }
        val safeState = CanvasProtocol.sanitizeState(raw).orEmpty()
        _state.value = CanvasState(
            html = canvasHtml,
            stateJson = safeState,
            done = parsed.done,
            record = parsed.record,
            loading = false,
        )
        if (parsed.done && parsed.record && !recorded) recordResult(parsed.text)
    }

    // ---- 退出编排与落库 ----
    /**
     * 退出编排：先取 `review`（棋谱复盘或本会话累计战绩）与可选的 `review_input`
     * （给 AI 的引子短句，空串时走默认复盘问法），再 `stop` 清插件状态，最后回调页面收尾。
     * 退出本身不写会话，避免开局提示混入聊天记录。
     */
    fun exit(onReview: (String, String) -> Unit, onDone: () -> Unit) {
        viewModelScope.launch {
            val rawReview = runCatching { callTool("{\"action\":\"review\"}") }
                .getOrNull().orEmpty()
            val result = runCatching { Json.parseToJsonElement(rawReview).jsonObject }.getOrNull()
            val review = result?.get("review")?.jsonPrimitive?.content.orEmpty()
            val input = result?.get("review_input")?.jsonPrimitive?.content.orEmpty()
            runCatching { callTool("{\"action\":\"stop\"}") }
            if (review.isNotBlank()) onReview(review, input)
            onDone()
        }
    }

    /** 按 `panel.record=true` 把终局状态文案写进会话；画布内容不落库。 */
    private suspend fun recordResult(text: String) {
        if (conversationId <= 0L || text.isBlank()) return
        recorded = true
        withContext(Dispatchers.IO) {
            db.messageDao().upsert(
                MessageEntity(conversationId = conversationId, role = "assistant", content = text.trim()),
            )
            db.conversationDao().touch(conversationId)
        }
    }

    /** 消费一次性提示事件。 */
    fun consumeEvent() {
        _event.value = null
    }

    // ---- 结果解析 ----
    /** 工具结果里的画布生命周期字段；状态正文由 [CanvasProtocol.sanitizeState] 原样透给页面。 */
    private data class Parsed(
        val ok: Boolean,
        val text: String,
        val done: Boolean,
        val record: Boolean,
        val error: String,
    )

    /** 只认 `ok` / `panel` / `direct_reply.text`；不再解析 SVG 或按钮。 */
    private fun parse(raw: String): Parsed? = runCatching {
        val obj = Json.parseToJsonElement(raw).jsonObject
        val panel = obj["panel"]?.jsonObject
        val direct = obj["direct_reply"]?.jsonObject
        Parsed(
            ok = obj["ok"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: true,
            text = panel?.get("text")?.jsonPrimitive?.content
                ?: direct?.get("text")?.jsonPrimitive?.content.orEmpty(),
            done = panel?.get("done")?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false,
            record = panel?.get("record")?.jsonPrimitive?.content?.toBooleanStrictOrNull() ?: false,
            error = obj["error"]?.jsonPrimitive?.content.orEmpty(),
        )
    }.getOrNull()

    // ---- 工厂构造 ----
    companion object {
        /**
         * 构造 ViewModelProvider.Factory。
         * @param context 上下文
         * @param companionId 角色标识
         * @param tool 工具名
         * @param startArgs 开局参数 JSON
         * @param pluginId 入口声明的插件 id，缺省按工具名反查
         */
        fun factory(
            context: Context,
            companionId: Long,
            tool: String,
            startArgs: String,
            pluginId: String = "",
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            /**
             * 按应用上下文与角色参数构造画布 ViewModel。
             *
             * @param modelClass 请求的 ViewModel 类型
             * @return 绑定数据库与插件管理器的 [PluginCanvasViewModel] 实例
             */
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                val app = context.applicationContext as CompanionApp
                return PluginCanvasViewModel(
                    AppDatabase.get(app), app.pluginManager, companionId, tool, startArgs, pluginId,
                ) as T
            }
        }
    }
}
