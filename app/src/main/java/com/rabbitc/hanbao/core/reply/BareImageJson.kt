package com.rabbitc.hanbao.core.reply

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 兜底解析模型只回了一张图的情况。
 *
 * 正常回复外壳是 `{"text": "...", "image": [{"type": "svg", "content": "..."}]}`，
 * 但模型（尤其画图时）偶尔会直接回单个 `{"type":"svg","content":"..."}`。
 * 这种 JSON 不能当普通正文落库，否则聊天页会把整段源码摊出来。
 */
object BareImageJson {

    /** 从裸 JSON 里提取出的单张图片（svg 或 html）。 */
    data class Image(val type: String, val content: String)

    // ---- 宽松解析配置 ----
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    // ---- 裸图片解析 ----
    /**
     * 解析。
     * @param raw 原始输入
     */
    fun parse(raw: String): Image? {
        val text = raw.trim()
        if (text.isEmpty() || (text[0] != '{' && text[0] != '[')) return null
        val element = runCatching { json.parseToJsonElement(text) }.getOrNull() ?: return null
        val obj = when (element) {
            is JsonObject -> element
            is JsonArray -> runCatching { element.firstOrNull()?.jsonObject }.getOrNull()
            else -> null
        } ?: return null

        val type = obj["type"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase() ?: return null
        if (type != "svg" && type != "html") return null
        val content = obj["content"]?.jsonPrimitive?.contentOrNull?.trim() ?: return null
        if (content.isBlank()) return null
        return Image(type, content.take(60_000))
    }
}
