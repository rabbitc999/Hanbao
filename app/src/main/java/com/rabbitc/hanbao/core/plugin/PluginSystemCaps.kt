package com.rabbitc.hanbao.core.plugin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * 系统能力受控开放的纯 JVM 参数校验与频率门控。
 *
 * 四类能力都按manifest 声明 → HostApi 注册 → 执行层复查三层把关：
 * `system:notify` / `system:clipboard` / `system:share` / `system:calendar`。
 * 这里集中做参数边界与每分钟调用上限，Android 实现只负责把通过校验的请求交给系统，
 * 既不申请新的危险权限（日历走系统日历 INSERT intent，由系统应用自己管权限），
 * 也不提供剪贴板读取，避免插件偷看用户复制的密码。
 */
object PluginSystemCaps {

    // ---- 限额与事件模型 ----
    /** 通知标题长度上限，超长部分截断。 */
    const val MAX_TITLE_CHARS = 60
    /** 通知 / 分享正文与剪贴板写入内容的长度上限。 */
    const val MAX_BODY_CHARS = 2_000
    /** 日历事件描述长度上限。 */
    const val MAX_DESCRIPTION_CHARS = 1_000
    /** 单个插件每分钟最多调用系统能力几次（按能力分别计数）。 */
    const val MAX_CALLS_PER_MINUTE = 5
    private const val WINDOW_MS = 60_000L
    /** 日历事件最长 7 天，防止插件写出跨年度的异常日程。 */
    private const val MAX_EVENT_SPAN_MS = 7L * 24 * 60 * 60 * 1000

    /** 一条校验过的日历事件，时间为 epoch 毫秒。 */
    data class CalendarEvent(
        val title: String,
        val description: String,
        val beginMs: Long,
        val endMs: Long,
    )

    // ---- 频率门控 ----
    /**
     * 频率闸门（纯 JVM 可测）：每个 `(capability, pluginId)` 独立计数。
     * @param capability 能力名（notify / clipboard / share / calendar）
     * @param pluginId 插件 id
     * @param nowMillis 当前毫秒时间戳
     * @param store 时间窗存储
     */
    fun allow(
        capability: String,
        pluginId: String,
        nowMillis: Long = System.currentTimeMillis(),
        store: ConcurrentHashMap<String, MutableList<Long>> = RATE_STORE,
    ): Boolean {
        val key = "$capability:$pluginId"
        val times = store.computeIfAbsent(key) { ArrayList() }
        times.removeAll { nowMillis - it > WINDOW_MS }
        if (times.size >= MAX_CALLS_PER_MINUTE) return false
        times += nowMillis
        return true
    }

    // ---- 请求参数解析 ----
    /** 解析 `host_notify` 的 JSON 请求；message 为空返回 null。 */
    fun parseNotify(reqJson: String): Pair<String, String>? {
        val obj = parse(reqJson) ?: return null
        val body = text(obj, "message").ifBlank { text(obj, "text") }
            .trim().take(MAX_BODY_CHARS)
        if (body.isEmpty()) return null
        val title = text(obj, "title").trim().take(MAX_TITLE_CHARS)
            .ifBlank { "插件提醒" }
        return title to body
    }

    /** 解析 `host_share` 的 JSON 请求；text 为空返回 null。 */
    fun parseShare(reqJson: String): Pair<String, String>? {
        val obj = parse(reqJson) ?: return null
        val body = text(obj, "text").trim().take(MAX_BODY_CHARS)
        if (body.isEmpty()) return null
        val title = text(obj, "title").trim().take(MAX_TITLE_CHARS)
        return title to body
    }

    /** 解析 `host_calendar_add`：title 与 begin_time 必填，时间跨度受上限约束。 */
    fun parseCalendar(reqJson: String): CalendarEvent? {
        val obj = parse(reqJson) ?: return null
        val title = text(obj, "title").trim().take(MAX_TITLE_CHARS)
        val begin = obj["begin_time"]?.jsonPrimitive?.longOrNull ?: return null
        if (title.isEmpty() || begin <= 0L) return null
        val end = obj["end_time"]?.jsonPrimitive?.longOrNull ?: (begin + 60 * 60 * 1000L)
        if (end <= begin || end - begin > MAX_EVENT_SPAN_MS) return null
        val description = text(obj, "description").trim().take(MAX_DESCRIPTION_CHARS)
        return CalendarEvent(title, description, begin, end)
    }

    /** 剪贴板写入内容清洗：只限长与去首尾空白，不做任何静默截断敏感判断。 */
    fun sanitizeClipboard(raw: String): String = raw.trim().take(MAX_BODY_CHARS)

    // ---- 内部解析工具 ----
    /** 把请求字符串解析成 JSON 对象，失败返回 null。 */
    private fun parse(raw: String): JsonObject? = runCatching {
        Json.parseToJsonElement(raw).jsonObject
    }.getOrNull()

    /** 从 JSON 对象里取字符串字段，缺失时返回空串。 */
    private fun text(obj: JsonObject, key: String): String =
        obj[key]?.jsonPrimitive?.content.orEmpty()

    private val RATE_STORE = ConcurrentHashMap<String, MutableList<Long>>()
}
