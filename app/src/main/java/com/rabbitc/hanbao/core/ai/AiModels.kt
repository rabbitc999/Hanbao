package com.rabbitc.hanbao.core.ai

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// ---- 请求侧消息 ----
/**
 * 一条对话消息。
 *
 * [images] 为 base64 data-url 列表（仅 vision 请求使用）。
 * 序列化到 OpenAI Compatible 请求时：无图片为字符串 content，有图片为分段 content。
 */
data class ChatMessage(
    val role: String,
    val content: String,
    val images: List<String> = emptyList(),
    /** 服务商 Files API 的 file_id；非空时按 Chat Completions 的 file 块发送。 */
    val fileIds: List<String> = emptyList(),
) {
    /**
     * 转为JSONObject。
     * @return JsonObject
     */
    fun toJsonObject(): JsonObject = buildJsonObject {
        put("role", role)
        if (images.isEmpty() && fileIds.isEmpty()) {
            put("content", content)
        } else {
            val parts = buildList {
                if (content.isNotBlank()) {
                    add(
                        buildJsonObject {
                            put("type", "text")
                            put("text", content)
                        },
                    )
                }
                fileIds.forEach { id ->
                    add(
                        buildJsonObject {
                            put("type", "file")
                            put("file_id", id)
                        },
                    )
                }
                images.forEach { dataUrl ->
                    add(
                        buildJsonObject {
                            put("type", "image_url")
                            put("image_url", buildJsonObject { put("url", dataUrl) })
                        },
                    )
                }
            }
            put("content", JsonArray(parts))
        }
    }
}

// ---- 响应侧模型 ----
/** 一次补全里的单个候选：非流式带 [message]，流式带 [delta]。 */
@Serializable
data class ChatCompletionChoice(
    val index: Int = 0,
    val message: ChoiceMessage? = null,
    val delta: ChoiceMessage? = null,
    @SerialName("finish_reason") val finishReason: String? = null,
)

/** 候选里的消息体：正文与思考模式思维链。 */
@Serializable
data class ChoiceMessage(
    val role: String = "",
    val content: String = "",
    /** 思考模式（DeepSeek V4 等）思维链内容，与 content 同级。 */
    @SerialName("reasoning_content") val reasoningContent: String? = null,
)

/** Chat Completions 响应外壳；失败时错误放在 [error] 里。 */
@Serializable
data class ChatCompletionResponse(
    val id: String = "",
    val choices: List<ChatCompletionChoice> = emptyList(),
    val error: OpenAiError? = null,
)

/** OpenAI 兼容接口的错误体。 */
@Serializable
data class OpenAiError(
    val message: String = "",
    val type: String = "",
    val code: String = "",
)
