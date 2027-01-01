package com.rabbitc.hanbao.core.ai

import com.rabbitc.hanbao.core.local.LocalLlmClient

/**
 * 统一请求入口：单聊 / 记忆 / 画像 / 主动消息都只认这个类。
 *
 * 在线服务走 OpenAI 兼容的 HTTP（非流式）；[AiEndpointConfig.localModelPath] 非空时
 * 走 llama.cpp 本机推理，不发网络请求、不要 API Key。
 */
class AiClient(
    private val remote: OpenAiCompatibleClient = OpenAiCompatibleClient(),
    private val local: LocalLlmClient = LocalLlmClient(),
) {

    /** 非流式完整回复；本机模型端点自动分流到本机推理。 */
    suspend fun completeChat(
        config: AiEndpointConfig,
        messages: List<ChatMessage>,
        allowTools: Boolean = false,
        jsonOutput: Boolean = true,
        webSearch: Boolean = false,
    ): String =
        if (config.localModelPath != null) {
            // 本机模型不带服务端工具 / 联网搜索 / 文件解析，调用方传进来的能力开关直接忽略
            local.completeChat(config, messages)
        } else {
            remote.completeChat(config, messages, allowTools, jsonOutput, webSearch)
        }
}
