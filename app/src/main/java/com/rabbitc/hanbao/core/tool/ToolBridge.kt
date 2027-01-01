package com.rabbitc.hanbao.core.tool

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// ---- 工具描述与调用模型 ----
/**
 * 工具调用（function calling）的桥接层。
 *
 * 模型在 JSON 回复里给出工具调用意图，客户端在 [ToolRegistry] 里按工具名找到处理器执行并回填结果；
 * 实际处理器来自启用的 Lua 插件（见 [com.rabbitc.hanbao.core.plugin.PluginManager]）。
 *
 * 设计原则：
 * - **客户端工具 ≠ 服务端工具**：DeepSeek 的 `deepseek_web_search` 是服务端自己执行的，
 *   这里管的是模型给出调用意图、客户端执行并把结果回填那一套，两者互不干扰。
 * - **失败不打断聊天**：工具执行异常只会返回一条错误结果，绝不让聊天请求崩掉。
 */

/** 一个工具的描述。参数用 JSON Schema，和 OpenAI function calling 对齐。 */
@Serializable
data class ToolSpec(
    val name: String,
    val description: String,
    /** JSON Schema 对象（type/properties/required）。 */
    val parameters: JsonObject,
    /** 工具目录里的一行短说明；空则取 description 首句。必须短且稳定。 */
    val brief: String = "",
    /**
     * 能力清单里的一句话触发声明，例如 用户要查驾车 / 步行 / 骑行 / 公交路线。
     * 宿主按工具名排序拼成规则模板里的条目；空串表示该工具不出现在能力清单。
     */
    @SerialName("when") val whenHint: String = "",
    /** SKILL.md 全文；只有模型明确要求或参数不合法时才追加到历史。 */
    val skill: String = "",
)

/** 模型发起的一次工具调用（从 `tool_calls` 里解析出来）。 */
@Serializable
data class ToolCall(
    val id: String,
    val name: String,
    /** 参数 JSON 字符串（模型给的 arguments）。 */
    val arguments: String,
    /**
     * 发起调用的单聊会话 id；插件用它做会话隔离存储（如棋局进度）。
     * 默认 -1：非会话上下文（解析模型 tool_calls、后台任务）不归属任何会话。
     */
    val conversationId: Long = -1L,
    /**
     * 单次调用超时（毫秒）；<=0 用 [ToolRegistry.DEFAULT_TIMEOUT_MS]，
     * 超过 [ToolRegistry.MAX_TIMEOUT_MS] 时收敛到上限，避免模型给一个超大值卡住聊天。
     */
    val timeoutMs: Long = 0L,
)

// ---- 直接回复与结果解析 ----
/**
 * 插件工具可以直接产出给用户看的回复，不再回传 AI。
 *
 * 插件在 handle 的 JSON 结果里带 `direct_reply` 对象即可：
 * ```json
 * {
 *   "ok": true,
 *   "direct_reply": {
 *     "text": "查到的结果",
 *     "html": "<section>...</section>",
 *     "files": [{"name":"结果.txt","content":"..."}],
 *     "components": [{"type":"progress","label":"进度","value":7,"max":10}]
 *   }
 * }
 * ```
 * text / html / files / components 可以任意组合；`ok=false` 时不生效，仍按失败口径处理。
 * components 是富组件（进度条 / 倒计时 / 表单），解析口径见 [RichComponent]。
 *
 * 画布交互工具（棋类 / 骰子等）会额外带 `panel` 对象，并可声明 `panel.record`（bool）：
 * 缺省 false。为 false 时本 [ToolDirectReply] 直接返回 null——结果改由 [toolResultNote]
 * 回传模型用文字转述，不把棋盘 / 战况当成最终回复落库成聊天消息，避免游戏内容泄漏到
 * 对话。真正需要把结果留在对话里的工具（如运势）不带 panel，或显式 `panel.record=true`。
 */
@Serializable
data class ToolDirectReply(
    val text: String = "",
    val html: String = "",
    val files: List<ToolDirectFile> = emptyList(),
    /** 富组件只在 parse() 里手工取，不参与 kotlinx 序列化（sealed 无 serializer），故标 Transient。 */
    @Transient val components: List<RichComponent> = emptyList(),
) {
    val hasContent: Boolean
        get() = text.isNotBlank() || html.isNotBlank() ||
            files.isNotEmpty() || components.isNotEmpty()

    companion object {
        /**
         * 解析。
         * @param raw 原始输入
         */
        fun parse(raw: String): ToolDirectReply? = runCatching {
            val obj = Json.parseToJsonElement(raw).jsonObject
            if (obj["ok"]?.jsonPrimitive?.content == "false") return null
            // 画布交互工具带 panel 时，只有插件显式声明 record=true 才允许 direct_reply
            // 落库成聊天消息；缺省 / false 一律跳过，避免棋盘 / 战况混入对话。
            val panel = obj["panel"]?.jsonObject
            if (panel != null &&
                panel["record"]?.jsonPrimitive?.content?.toBooleanStrictOrNull() != true
            ) return null
            val el = obj["direct_reply"]?.jsonObject ?: return null
            ToolDirectReply(
                text = el["text"]?.jsonPrimitive?.content.orEmpty(),
                html = el["html"]?.jsonPrimitive?.content.orEmpty(),
                files = (el["files"] as? JsonArray).orEmpty().mapNotNull { file ->
                    val f = file as? JsonObject ?: return@mapNotNull null
                    val name = f["name"]?.jsonPrimitive?.content?.trim().orEmpty()
                    val content = f["content"]?.jsonPrimitive?.content.orEmpty()
                    if (name.isBlank() || content.isBlank()) null else ToolDirectFile(name, content)
                },
                // 组件既可能在 direct_reply.components，也可能和旧协议一样挂在顶层；两种都收。
                components = RichComponent.parseAll(el.toString()).ifEmpty {
                    RichComponent.parseAll(obj.toString())
                },
            ).takeIf { it.hasContent }
        }.getOrNull()
    }
}

/** 工具直接回复给用户的一个文件。 */
@Serializable
data class ToolDirectFile(val name: String, val content: String)

/** 一次工具执行的结果，回填给模型时用 `role=tool, tool_call_id=id`。 */
@Serializable
data class ToolResult(
    val callId: String,
    val name: String,
    val content: String,
    val ok: Boolean = true,
    /**
     * true 表示崩溃 / 超时 / 宿主异常等运行时故障，AI 应说明“工具出错了”。
     * false + [ok]=false 表示工具正常运行后给出的说明性失败（error），AI 应如实转述。
     */
    val systemError: Boolean = false,
    /** 非空表示工具直接回复用户；此时不应再把结果回传 AI。 */
    val directReply: ToolDirectReply? = null,
    /** 本次执行耗时（毫秒），成功 / 失败 / 超时都会记录，进结构化工具日志。 */
    val durationMs: Long = 0L,
    /** true 表示超时被宿主掐断，而非插件自己返回的失败。 */
    val timedOut: Boolean = false,
) {
    companion object {
        /**
         * 失败结果。
         * @param callId 输入参数 callId
         * @param name 名称
         * @param reason 输入参数 reason
         */
        fun failure(callId: String, name: String, reason: String) =
            ToolResult(callId, name, "工具执行失败：$reason", ok = false, systemError = true)
    }
}

// ---- 审计记录与处理器接口 ----
/** 一条结构化工具调用审计记录，由 [ToolRegistry] 在每次分发结束时回调给日志系统。 */
@Serializable
data class ToolAuditRecord(
    val callId: String,
    val name: String,
    val pluginId: String = "",
    val conversationId: Long = -1L,
    val ok: Boolean,
    val systemError: Boolean = false,
    val timedOut: Boolean = false,
    val durationMs: Long = 0L,
    /** 失败原因摘要，调用方负责脱敏与截断，绝不写完整工具入参 / 密钥。 */
    val error: String = "",
)

/** 工具处理器：由插件实现并注册到 [ToolRegistry]，负责真正执行工具调用。 */
fun interface ToolHandler {
    /**
     * 处理。
     * @param call 输入参数 call
     */
    suspend fun handle(call: ToolCall): ToolResult
}

// ---- 注册表与参数校验 ----
/**
 * 工具注册表 + 分发器。
 *
 * 线程安全：注册用同步锁，读取时返回快照。聊天是单协程串行调用，这里主要是防止将来误用。
 */
class ToolRegistry {
    private val lock = Any()
    private val specs = LinkedHashMap<String, ToolSpec>()
    private val handlers = LinkedHashMap<String, ToolHandler>()
    /**
     * 结构化工具审计出口；由宿主注入写进 `plugin_logs`。
     * 记录只含工具名 / 耗时 / 成败 / 脱敏后的错误摘要，不含参数与密钥。
     */
    var onAudit: ((ToolAuditRecord) -> Unit)? = null
    /**
     * 完整调用出口：带上原始参数与完整结果，供宿主写 Markdown 工具调用记录。
     * 与 [onAudit] 分开，日志表保持轻量脱敏，完整内容只进本地 md 文档。
     */
    var onInvoke: ((ToolCall, ToolResult, String) -> Unit)? = null

    /** 注册一个工具与它的处理器；同名的覆盖。 */
    fun register(spec: ToolSpec, handler: ToolHandler) {
        synchronized(lock) {
            specs[spec.name] = spec
            handlers[spec.name] = handler
        }
    }

    /**
     * 常驻稳定区的工具目录：只有工具名 + 一句话用途。
     *
     * 这是延迟加载的关键：完整 schema / SKILL.md 不进 system，只有这张短表进。
     * 顺序按 name 排，插件开关不变时逐字节稳定，DeepSeek 的前缀缓存才能命中。
     */
    fun catalogText(): String = synchronized(lock) {
        val lines = specs.values
            .sortedBy { it.name }
            .take(MAX_CATALOG_TOOLS)
            .joinToString("\n") { spec ->
                val brief = spec.brief.ifBlank { shortBrief(spec.description) }
                "- ${spec.name}：${brief}"
            }
        // 对所有工具（含用户自定义插件）统一声明调用意愿，避免模型只认内置工具或只用文字推脱。
        // 这句话只随插件开关变化，不逐轮变，不破坏前缀缓存。
        if (lines.isEmpty()) lines else lines + "\n以上是你能真正调用的工具；用户提出对应请求时，用 tool_calls 里的 invoke 调用，不要只说你在做或说你没这个能力。"
    }

    /**
     * 能力清单条目：由各工具自己声明的 when 自动拼成 - 触发场景 → 调 `工具名`。
     *
     * 只列声明了 when 的工具，顺序与目录一致（按 name 排），插件开关不变时逐字节稳定；
     * 规则模板直接渲染这段文本，不再硬编码任何插件工具名。
     */
    fun hintsText(): String = synchronized(lock) {
        specs.values
            .filter { it.whenHint.isNotBlank() }
            .sortedBy { it.name }
            .take(MAX_CATALOG_TOOLS)
            .joinToString("\n") { spec ->
                "- ${spec.whenHint.trim()} → 调 `${spec.name}`"
            }
    }

    /** 模型请求看用法时返回 SKILL 全文；没登记时返回空串，不伪造说明。 */
    fun skillOf(name: String): String = synchronized(lock) { specs[name]?.skill.orEmpty() }

    /** 失败口径里的无法获取 XXX用短名，不让模型去猜技术细节。 */
    fun briefOf(name: String): String = synchronized(lock) {
        specs[name]?.let { it.brief.ifBlank { shortBrief(it.description) } }.orEmpty()
    }

    /**
     * 生成规格。
     * @param name 名称
     */
    fun specOf(name: String): ToolSpec? = synchronized(lock) { specs[name] }

    /**
     * 调用前的最小参数校验：只查 required、基本类型与字符串枚举。
     *
     * 枚举必须在这里拦住：有些插件在对话里只开放部分动作（棋类只剩 review），
     * 模型若绕过 schema 硬传 move，不能让它直接下发到插件。画布页走直连分发
     * 不经这里，所以画布仍可调用未暴露给模型的 action。
     *
     * 不合法时不要把错误丢给模型猜——把 SKILL 追加到历史尾部让它重填，
     * 这样不会改动请求开头的缓存前缀。
     */
    fun validateArgs(name: String, rawArgs: String): String? {
        val spec = specOf(name) ?: return "未登记的工具：$name"
        val args = runCatching { Json.parseToJsonElement(rawArgs.ifBlank { "{}" }) }.getOrNull()
            as? JsonObject ?: return "参数必须是 JSON 对象"
        val schema = spec.parameters
        val required = (schema["required"] as? JsonArray).orEmpty()
            .mapNotNull { (it as? JsonPrimitive)?.content }
        val missing = required.filter { !args.containsKey(it) }
        if (missing.isNotEmpty()) return "缺少参数：${missing.joinToString("、")}"
        val properties = (schema["properties"] as? JsonObject).orEmpty()
        for ((key, value) in args) {
            val prop = properties[key] as? JsonObject ?: continue
            val expected = (prop["type"] as? JsonPrimitive)?.content ?: continue
            val actual = when (value) {
                is JsonPrimitive -> if (value.isString) "string" else "number"
                is JsonArray -> "array"
                is JsonObject -> "object"
                else -> continue
            }
            if (expected == "number" && actual == "number") continue
            if (expected == "integer" && actual == "number") continue
            if (expected == "boolean" && actual == "number") continue
            if (expected != actual) return "参数 $key 应为 $expected"
            if (expected == "string") {
                val allowed = (prop["enum"] as? JsonArray).orEmpty()
                    .mapNotNull { (it as? JsonPrimitive)?.content }
                val text = (value as? JsonPrimitive)?.content
                if (allowed.isNotEmpty() && text != null && text !in allowed) {
                    return "参数 $key 只能是 ${allowed.joinToString("、")}"
                }
            }
        }
        return null
    }

    /** 清空并重建注册表（插件启用/禁用时刷新用）。 */
    fun clear() = synchronized(lock) {
        specs.clear()
        handlers.clear()
    }

    companion object {
        // ---- 伴生常量 ----
        /** 目录不能比角色设定还长：短表常驻稳定区，长 SKILL 按需追加。 */
        const val MAX_CATALOG_TOOLS = 12
        const val MAX_BRIEF_CHARS = 48
        /** 默认单次工具超时；插件 HTTP 桥接自身 20 秒超时，这里留一点余量。 */
        const val DEFAULT_TIMEOUT_MS = 25_000L
        /** 单次调用超时上限，防止模型塞一个几小时的值。 */
        const val MAX_TIMEOUT_MS = 60_000L
        /** 一轮最多分发的工具数，防模型一次塞几十个调用卡死主线程。 */
        const val MAX_BATCH_CALLS = 8
    }

    // ---- 分发与超时保护 ----
    /**
     * 分发一次调用；找不到工具 / 超时 / 执行异常都收敛成失败结果，不抛出。
     *
     * @param call 模型给出的调用意图（含 [ToolCall.timeoutMs]）
     * @param pluginId 所属插件 id，仅用于结构化审计
     */
    suspend fun dispatch(call: ToolCall, pluginId: String = ""): ToolResult {
        val started = System.nanoTime()
        val timeoutMs = call.timeoutMs
            .takeIf { it > 0 }?.coerceAtMost(MAX_TIMEOUT_MS) ?: DEFAULT_TIMEOUT_MS
        val handler = synchronized(lock) { handlers[call.name] }
        if (handler == null) {
            val result = ToolResult.failure(call.id, call.name, "未注册的工具")
                .copy(durationMs = elapsedMs(started))
            audit(result, call, pluginId)
            notifyInvoke(result, call, pluginId)
            return result
        }
        val result = try {
            withTimeout(timeoutMs) { handler.handle(call) }
        } catch (e: TimeoutCancellationException) {
            ToolResult.failure(call.id, call.name, "执行超时（${timeoutMs}ms）")
                .copy(timedOut = true)
        } catch (e: Throwable) {
            ToolResult.failure(call.id, call.name, e.message ?: "未知错误")
        }.let { it.copy(durationMs = elapsedMs(started)) }
        audit(result, call, pluginId)
        notifyInvoke(result, call, pluginId)
        return result
    }

    /**
     * 批量串行分发：一轮里模型可能给多个 tool_calls，统一走超时保护与结构化审计。
     * 超过 [MAX_BATCH_CALLS] 的调用直接返回失败结果，不执行、不阻塞后续轮次。
     */
    suspend fun dispatchBatch(
        calls: List<ToolCall>,
        pluginIdOf: (String) -> String = { "" },
    ): List<ToolResult> =
        calls.take(MAX_BATCH_CALLS).map { dispatch(it, pluginIdOf(it.name)) } +
            calls.drop(MAX_BATCH_CALLS).map { call ->
                val result = ToolResult.failure(call.id, call.name, "单轮工具调用过多")
                audit(result, call, pluginIdOf(call.name))
                result
            }

    /** 写一条结构化审计；审计器自身异常绝不影响工具结果。 */
    private fun audit(result: ToolResult, call: ToolCall, pluginId: String) {
        runCatching {
            onAudit?.invoke(
                ToolAuditRecord(
                    callId = result.callId,
                    name = result.name,
                    pluginId = pluginId,
                    conversationId = call.conversationId,
                    ok = result.ok,
                    systemError = result.systemError,
                    timedOut = result.timedOut,
                    durationMs = result.durationMs,
                    error = if (result.ok) "" else result.content.take(160),
                ),
            )
        }
    }

    /** 通知完整调用记录出口；回调自身异常绝不影响工具结果。 */
    private fun notifyInvoke(result: ToolResult, call: ToolCall, pluginId: String) {
        runCatching { onInvoke?.invoke(call, result, pluginId) }
    }

    /** 把纳秒时间差换算为非负毫秒耗时，供工具结果与审计记录使用。 */
    private fun elapsedMs(startedNanos: Long): Long =
        ((System.nanoTime() - startedNanos) / 1_000_000L).coerceAtLeast(0L)
}

// ---- 短说明 ----
/** 取描述的第一句当短说明，避免整段 SKILL 被塞进目录。 */
private fun shortBrief(description: String): String {
    val first = description.trim().substringBefore('\n').substringBefore('。').substringBefore('.')
    return first.take(ToolRegistry.MAX_BRIEF_CHARS).ifBlank { "工具调用" }
}
