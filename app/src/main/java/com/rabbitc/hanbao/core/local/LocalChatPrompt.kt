package com.rabbitc.hanbao.core.local

import com.rabbitc.hanbao.core.ai.ChatMessage
import kotlin.math.ceil

/**
 * 本机模型的提示词拼装与输出清洗（纯函数，便于 JVM 单测）。
 *
 * Qwen3.5 / Qwen3 的对话格式是 ChatML：
 * `<|im_start|>role\n内容<|im_end|>\n`，最后以 `<|im_start|>assistant\n` 收尾。
 * 这里不走 llama.cpp 的 jinja 模板引擎，手工拼装：一是稳（模板随仓库变体多），
 * 二是快（手机端每次请求都解析一遍模板不划算）。代价是不支持模板里的小众开关，
 * 思考模式的输出统一在 [stripThink] 里剥掉。
 */
object LocalChatPrompt {

    // ---- 常量 ----
    private const val IM_START = "<|im_start|>"
    private const val IM_END = "<|im_end|>"
    private const val THINK_OPEN = "<think>"
    private const val THINK_CLOSE = "</think>"

    /** 每条消息模板标记（角色、换行、结束符）的大致 token 开销。 */
    private const val MESSAGE_OVERHEAD_TOKENS = 6

    /** 系统提示最多占提示词预算的比例：留出足够空间给最近几轮对话。 */
    private const val SYSTEM_BUDGET_RATIO = 0.7

    // ---- token 估算 ----
    /**
     * 粗估一段文本的 token 数。
     *
     * 不引 llama.cpp 的分词器：裁剪上下文只需要量级正确。
     * 中日韩字符按 1 字 1 token，其余（英文、数字、符号）按 4 字符 1 token 向上取整；
     * 对 Qwen 系词表略偏保守（估多不估少），宁可多裁一点也不能撑爆上下文。
     */
    fun estimateTokens(text: String): Int {
        if (text.isEmpty()) return 0
        var wide = 0
        var narrow = 0
        for (ch in text) {
            if (ch.code > 0x2E80) wide++ else narrow++
        }
        return wide + ceil(narrow / 4.0).toInt()
    }

    // ---- 提示词组装 ----
    /** 一次组装的结果：拼好的提示词、保留/丢弃的消息条数、提示词估算 token 数。 */
    data class Built(
        val prompt: String,
        val promptTokens: Int,
        val keptMessages: Int,
        val droppedMessages: Int,
    )

    /**
     * 把消息列表拼成 ChatML 提示词，并按预算裁剪历史。
     *
     * 规则：
     *   1. 所有 system 消息合并成最前面的一条 system 块，超长时从尾部截断；
     *   2. 其余 user / assistant 消息从最新往回塞，塞不下就丢最旧的（至少保留最新一条）；
     *   3. 最后一条 user 本身超长时截断它的开头（保留结尾，通常问题在结尾）；
     *   4. 末尾补 `<|im_start|>assistant\n` 让模型接着答。
     *
     * @param messages 按时间从旧到新排列的消息（与 OpenAI 请求同序）
     * @param promptBudgetTokens 提示词可用的 token 预算（上下文长度减去输出上限与余量）
     */
    fun build(messages: List<ChatMessage>, promptBudgetTokens: Int): Built {
        val budget = promptBudgetTokens.coerceAtLeast(256)

        // ---- 系统块 ----
        val systemRaw = messages.filter { it.role == "system" }
            .joinToString("\n\n") { it.content.trim() }
            .trim()
        val systemBudget = (budget * SYSTEM_BUDGET_RATIO).toInt().coerceAtLeast(64)
        val system = truncateToTokens(systemRaw, systemBudget)
        val systemTokens = if (system.isEmpty()) 0 else estimateTokens(system) + MESSAGE_OVERHEAD_TOKENS

        // ---- 对话消息 ----
        val dialogue = messages.filter { it.role == "user" || it.role == "assistant" }
        val dialogueBudget = (budget - systemTokens).coerceAtLeast(64)

        val keptReversed = ArrayList<ChatMessage>()
        var used = 0
        for (i in dialogue.indices.reversed()) {
            val m = dialogue[i]
            val content = m.content.trim()
            if (content.isEmpty()) continue
            val cost = estimateTokens(content) + MESSAGE_OVERHEAD_TOKENS
            if (keptReversed.isEmpty()) {
                // 最新一条无论多长都要保留，放不下就截断
                val fit = dialogueBudget - MESSAGE_OVERHEAD_TOKENS
                val clipped = truncateKeepingTail(content, fit.coerceAtLeast(32))
                keptReversed.add(m.copy(content = clipped, images = emptyList(), fileIds = emptyList()))
                used += estimateTokens(clipped) + MESSAGE_OVERHEAD_TOKENS
            } else if (used + cost <= dialogueBudget) {
                keptReversed.add(m.copy(images = emptyList(), fileIds = emptyList()))
                used += cost
            } else {
                break
            }
        }
        val kept = keptReversed.reversed()

        // ---- 拼 ChatML ----
        val sb = StringBuilder()
        if (system.isNotEmpty()) {
            sb.append(IM_START).append("system\n").append(system).append(IM_END).append('\n')
        }
        for (m in kept) {
            val role = if (m.role == "assistant") "assistant" else "user"
            sb.append(IM_START).append(role).append('\n')
                .append(m.content.trim()).append(IM_END).append('\n')
        }
        sb.append(IM_START).append("assistant\n")
        val prompt = sb.toString()

        return Built(
            prompt = prompt,
            promptTokens = estimateTokens(prompt) + systemTokens,
            keptMessages = kept.size,
            droppedMessages = (dialogue.size - kept.size).coerceAtLeast(0),
        )
    }

    // ---- 输出清洗 ----
    /**
     * 去掉思考块与漏出的特殊标记，只留能上屏的正文。
     *
     * 思考模型（Qwen3 / 部分 Qwen3.5 档位）会先输出 `<think>...</think>` 再给正文：
     * 有闭合标签就取最后一个闭合标签之后的内容；只有开头没有闭合说明思考被输出上限截断，
     * 没有正文可显示，返回空串（由调用方按空输出处理）。
     */
    fun stripThink(raw: String): String {
        if (raw.isEmpty()) return ""
        var text = raw
        val close = text.lastIndexOf(THINK_CLOSE)
        if (close >= 0) {
            text = text.substring(close + THINK_CLOSE.length)
        } else if (text.contains(THINK_OPEN)) {
            return ""
        }
        text = text.replace(IM_END, "")
            .replace(IM_START, "")
            .replace("<|endoftext|>", "")
        return text.trim()
    }

    // ---- 截断工具 ----
    /** 按估算 token 截断文本，保留开头。 */
    private fun truncateToTokens(text: String, maxTokens: Int): String {
        if (text.isEmpty()) return ""
        val est = estimateTokens(text)
        if (est <= maxTokens) return text
        val ratio = maxTokens.toDouble() / est
        val take = (text.length * ratio).toInt().coerceIn(1, text.length)
        return text.substring(0, take).trimEnd()
    }

    /** 按估算 token 截断文本，保留结尾（最新一条用户消息的提问通常在结尾）。 */
    private fun truncateKeepingTail(text: String, maxTokens: Int): String {
        if (text.isEmpty()) return ""
        val est = estimateTokens(text)
        if (est <= maxTokens) return text
        val ratio = maxTokens.toDouble() / est
        val keep = (text.length * ratio).toInt().coerceIn(1, text.length)
        return text.substring(text.length - keep).trimStart()
    }
}
