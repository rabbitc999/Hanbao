package com.rabbitc.hanbao.core.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.util.Log
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * OpenAI Compatible 协议客户端（统一非流式请求）。
 *
 * 支持文本与图片（vision）消息、超时与取消；错误按 [AiException] 分类，
 * API Key 仅在请求头中使用，不写日志。仅支持非流式输出。
 */
class OpenAiCompatibleClient(
    private val client: OkHttpClient = defaultHttpClient(),
) {
    private val TAG = "AiClient"
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    // ---- 请求体组装 ----
    /** 组装请求体（兼容文本与图片分段 content、可选思考模式控制）。 */
    private fun buildRequestBody(
        config: AiEndpointConfig,
        messages: List<ChatMessage>,
        allowTools: Boolean,
        jsonOutput: Boolean,
        webSearch: Boolean,
    ): JsonObject = buildJsonObject {
        put("model", config.model)
        put("messages", buildJsonArray { messages.forEach { add(it.toJsonObject()) } })
        // 温度上限统一由 MAX_TEMPERATURE 约束（与 CLI 的 0.0..=2.0 对齐）；
        // 超过 2.0 不再往请求里发，避免 Invalid Request 与输出退化。
        put("temperature", config.temperature.coerceIn(0.0, MAX_TEMPERATURE))
        put("max_tokens", config.maxOutputTokens)
        // 轻微惩罚，抑制同一动作/同一句话反复说的复读机现象
        put("frequency_penalty", FREQUENCY_PENALTY)
        put("presence_penalty", PRESENCE_PENALTY)
        put("stream", false)
        // 联网搜索是 DeepSeek 的 server tool：模型自己决定搜不搜，客户端不执行工具。
        // 其他 OpenAI 兼容服务商不认这组工具，所以只在用户显式勾选时发送。
        if (allowTools && config.supportsWebSearch && webSearch) {
            put(
                "tools",
                buildJsonArray {
                    add(buildJsonObject { put("type", "deepseek_web_search") })
                    add(buildJsonObject { put("type", "deepseek_read_url") })
                },
            )
        }
        // JSON Output：主聊天请求统一声明；真正带联网工具时关闭（服务端只支持 text）。
        if (jsonModeEnabled(allowTools, jsonOutput, webSearch)) {
            put("response_format", buildJsonObject { put("type", "json_object") })
        }
        // 思考模式显式控制（DeepSeek V4 等支持；其他服务商未选择时不发送该字段）
        when (config.thinkingMode) {
            1 -> put("thinking", buildJsonObject { put("type", "disabled") })
            2 -> put("thinking", buildJsonObject { put("type", "enabled") })
        }
    }

    // ---- 聊天请求与图片降级 ----
    /** 非流式聊天，主聊天、测试连接等场景统一走这里。 */
    suspend fun completeChat(
        config: AiEndpointConfig,
        messages: List<ChatMessage>,
        /** 只有主聊天请求才带 server tools；后台任务保持纯文本请求。 */
        allowTools: Boolean = false,
        jsonOutput: Boolean = true,
        webSearch: Boolean = false,
    ): String =
        withContext(Dispatchers.IO) { // 阻塞式 OkHttp 调用必须离开主线程
            val first = runCatching { executeChat(config, messages, allowTools, jsonOutput, webSearch) }
            val err = first.exceptionOrNull()
            if (first.isSuccess || err !is AiException.BadRequest || !isImageRejection(err)) {
                return@withContext first.getOrThrow()
            }
            // 服务商拒绝带图请求（如 "Image in assistant message is not supported"）时分级降级：
            // 1) 先只剥掉 assistant 历史里的图，当前轮用户图片照常送达；
            // 2) 仍失败才去掉全部图片，并补一句模型看不到图的说明（与 CLI 口径一致）。
            val noAssistantImages = messages.map { m ->
                if (m.role == "assistant" && m.images.isNotEmpty()) m.copy(images = emptyList()) else m
            }
            if (noAssistantImages != messages) {
                logd("带图请求被拒，先剥掉 assistant 历史图片重试")
                val retry1 = runCatching {
                    executeChat(config, noAssistantImages, allowTools, jsonOutput, webSearch)
                }
                if (retry1.isSuccess) return@withContext retry1.getOrThrow()
            }
            if (messages.any { it.images.isNotEmpty() }) {
                logd("带图请求仍被拒，回退纯文本重试")
                return@withContext executeChat(
                    config,
                    messages.map(::stripImagesFromMessage),
                    allowTools,
                    jsonOutput,
                    webSearch,
                )
            }
            first.getOrThrow()
        }

    /** 单次同步 HTTP 请求（调用方负责切到 IO 线程与降级重试）。 */
    private fun executeChat(
        config: AiEndpointConfig,
        messages: List<ChatMessage>,
        allowTools: Boolean,
        jsonOutput: Boolean,
        webSearch: Boolean,
    ): String {
        val body = buildRequestBody(
            config, messages, allowTools = allowTools,
            jsonOutput = jsonOutput, webSearch = webSearch,
        ).toString()
        val toolsOn = allowTools && config.supportsWebSearch && webSearch
        logd(
            "非流式请求 model=${config.model} url=${normalizeUrl(config.baseUrl)} " +
                "tools=${if (toolsOn) "web_search" else "none"} " +
                "messages=${messages.size} bytes=${body.length}",
        )
        logd("请求体: ${body.take(3000)}")
        val request = Request.Builder()
            .url(normalizeUrl(config.baseUrl))
            .header("Authorization", "Bearer ${config.apiKey}")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        val call = client.newCall(request)
        return try {
            call.execute().use { response ->
                val errBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    loge("非流式 HTTP ${response.code} ${response.message}: ${errBody.take(1200)}")
                    throw classifyHttpError(response.code, errBody)
                }
                val parsed = json.decodeFromString(ChatCompletionResponse.serializer(), errBody)
                val msg = parsed.choices.firstOrNull()?.message
                // 思维链允许留在 JSON 的 reasoning_content 字段里，但无论哪家服务，
                // content 中残留的 <think>...</think> 一律剥离，绝不进入聊天气泡或历史正文。
                val content = stripThinking(msg?.content.orEmpty())
                logd("非流式完成 chars=${content.length} think=${msg?.reasoningContent?.length ?: 0} body=${content.take(1000)}")
                content
            }
        } catch (e: IOException) {
            if (call.isCanceled()) throw AiException.Cancelled
            throw AiException.Network("网络错误：${e.message}", e)
        }
    }

    // ---- 错误识别与正文清洗 ----
    /** 服务商 400 里是否明确提到图片 / 视觉 / 多模态，避免把无关参数错误当图片错误处理。 */
    private fun isImageRejection(err: AiException.BadRequest): Boolean {
        val text = err.message.orEmpty()
        return listOf("image", "vision", "multimodal", "图片").any { text.contains(it, ignoreCase = true) }
    }

    /** 去掉消息里的图片，并在正文后补一句模型看不到图的说明（仅用于不支持图片的服务端回退）。 */
    private fun stripImagesFromMessage(m: ChatMessage): ChatMessage {
        if (m.images.isEmpty()) return m
        val base = m.content.trim()
        val note = "[用户发来了一张图片，但当前模型服务不支持图片输入，未能看到图片内容]"
        return m.copy(
            content = if (base.isEmpty()) note else "$base\n$note",
            images = emptyList(),
        )
    }

    /** 剥离正文里的 `<think>...</think>` 思考段；未闭合的 `<think>` 视为整段思考一并丢弃。 */
    internal fun stripThinking(raw: String): String {
        val out = StringBuilder(raw.length)
        var rest = raw
        while (true) {
            val start = rest.indexOf("<think>")
            if (start < 0) break
            out.append(rest, 0, start)
            val end = rest.indexOf("</think>", start + 7)
            if (end < 0) return out.toString().trim()
            rest = rest.substring(end + 8)
        }
        out.append(rest)
        return out.toString().trim()
    }

    /**
     * 主聊天统一走 JSON Output；后台任务保持普通文本请求。
     *
     * 联网 server tool 是例外：DeepSeek 明确返回
     * `response_format: only text is supported together with deepseek_web_search`，
     * 所以开启联网时只靠 prompt，不能同时声明 response_format。
     */
    private fun jsonModeEnabled(
        allowTools: Boolean,
        jsonOutput: Boolean,
        webSearch: Boolean,
    ): Boolean = allowTools && jsonOutput && !webSearch

    /** 单元测试里 android.util.Log 是 stub，包一层避免正常请求日志把测试打挂。 */
    private fun logd(message: String) {
        runCatching { Log.d(TAG, message) }
    }

    /**
     * 输出错误日志，包一层避免单测里 Log 是 stub 时抛异常。
     * @param message 错误文本
     */
    private fun loge(message: String) {
        runCatching { Log.e(TAG, message) }
    }

    // ---- 参数常量与地址归一 ----
    companion object {
        /** 温度上限：与 CLI 的 `api.temperature` 区间一致，角色温度滑杆 / 归一化 / 导入导出都复用此值。 */
        const val MAX_TEMPERATURE = 2.0
        private const val FREQUENCY_PENALTY = 0.3
        private const val PRESENCE_PENALTY = 0.2

        /**
         * 构造默认 HTTP 客户端。
         * @return OkHttpClient
         */
        private fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()

        /** 用户可填 `https://host/v1` 或 `https://host/v1/chat/completions`。 */
        fun normalizeUrl(baseUrl: String): String {
            val trimmed = baseUrl.trim().trimEnd('/')
            return if (trimmed.endsWith("/chat/completions")) trimmed else "$trimmed/chat/completions"
        }
    }
}

// ---- 端点配置 ----
/** 发起一次请求所需的端点配置（由服务配置解密 Key 后组装）。 */
data class AiEndpointConfig(
    val baseUrl: String,
    val model: String,
    val temperature: Double,
    val maxOutputTokens: Int,
    val apiKey: String,
    /** 0=跟随默认（不发送字段），1=关闭思考，2=开启思考。 */
    val thinkingMode: Int = 0,
    /** 这个端点是否吃得下图片（服务配置里的支持视觉），据此决定塞图还是降级成文字。 */
    val supportsVision: Boolean = false,
    /** 是否声明服务端联网搜索工具（DeepSeek 原生的 deepseek_web_search / read_url）。 */
    val supportsWebSearch: Boolean = false,
    /** 是否把文件交给服务商解析；false = 本地抽文本（默认）。 */
    val supportsFileParsing: Boolean = false,
    /** 是否声明服务商非流式语音识别能力。 */
    val supportsSpeechRecognition: Boolean = false,
    /** 是否声明服务商非流式语音合成能力。 */
    val supportsSpeechSynthesis: Boolean = false,
    /** 语音合成音色标识；空 = 跟随服务商目录的默认音色。 */
    val ttsVoice: String = "",
    /**
     * 本机模型主文件绝对路径；非空表示这个端点走 llama.cpp 本机推理。
     *
     * [baseUrl] / [apiKey] 对本机端点无意义（为空），只按 [model] 与这里区分档位。
     */
    val localModelPath: String? = null,
    /**
     * 是否来自中转站模式的服务商（ai_providers.protocol = RELAY）。
     * 为 true 时不校验地址是否为憨包中转站，直接按中转站放行语音、余额与音色清单。
     */
    val relay: Boolean = false,
)
