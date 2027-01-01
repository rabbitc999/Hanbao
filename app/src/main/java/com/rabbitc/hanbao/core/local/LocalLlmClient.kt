package com.rabbitc.hanbao.core.local

import com.rabbitc.hanbao.core.ai.AiEndpointConfig
import com.rabbitc.hanbao.core.ai.AiException
import com.rabbitc.hanbao.core.ai.ChatMessage

/**
 * 本机大模型的聊天请求实现：把 OpenAI 风格的消息列表拼成 ChatML，
 * 交给 [LocalLlmRuntime] 走 llama.cpp 生成，再把思考块剥掉只留正文。
 *
 * 只支持纯文本：图片、文件、联网搜索、服务端工具这些声明了也不生效，
 * 本地模型能力字段一律 false，上层按无这些能力处理。
 */
class LocalLlmClient {

    // ---- 本机推理入口 ----
    /**
     * 发一次本机推理请求。
     *
     * @param config 端点配置；[AiEndpointConfig.localModelPath] 必须是模型主文件绝对路径
     * @param messages 按时间从旧到新的消息列表（system / user / assistant）
     * @return 模型正文；只有思考内容或空输出时抛 [AiException.EmptyOutput]，由上层走空内容重试
     */
    suspend fun completeChat(config: AiEndpointConfig, messages: List<ChatMessage>): String {
        val path = config.localModelPath?.takeIf { it.isNotBlank() }
            ?: throw AiException.BadRequest("本机模型未配置")
        val nCtx = LocalModelCatalog.DEFAULT_CONTEXT
        val maxTokens = config.maxOutputTokens.coerceIn(64, 2048)
        // 提示词预算 = 上下文长度 - 输出上限 - 模板标记余量
        val promptBudget = (nCtx - maxTokens - 32).coerceAtLeast(256)
        val built = LocalChatPrompt.build(messages, promptBudget)
        val raw = LocalLlmRuntime.generate(
            path = path,
            nCtx = nCtx,
            prompt = built.prompt,
            maxTokens = maxTokens,
            temperature = config.temperature,
            seed = (System.nanoTime() and 0x7FFFFFFFL).toInt(),
        )
        val text = LocalChatPrompt.stripThink(raw)
        if (text.isBlank()) throw AiException.EmptyOutput
        return text
    }
}
