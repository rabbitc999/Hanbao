package com.rabbitc.hanbao.core.plugin

import com.rabbitc.hanbao.core.data.db.AttachmentEntity
import com.rabbitc.hanbao.core.data.db.MessageEntity
import com.rabbitc.hanbao.core.files.AttachmentMedia
import com.rabbitc.hanbao.core.forward.ForwardSnapshot
import com.rabbitc.hanbao.core.mood.MoodDirective
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * 插件会话历史只读 + 附件按需取回的有界数据面（纯 JVM，可单测）。
 *
 * 硬约束：
 * 1. **只读且同会话**：插件只能读当前会话，不能传别的 conversation_id 越权；
 * 2. **不进模型上下文**：这是给插件工具用的按需查询，不改变 DshContext 的拼装口径；
 * 3. **不泄露客户端注入块**：剥掉 `<system-reminder>...</system-reminder>` 与静默占位，
 *    转发记录还原成可读正文而不是裸 `[[FORWARD]]` JSON；
 * 4. **附件只返图片切片**：文件文字识别只走服务商 `file_id`，软件内部不做本地抽取；
 * 5. **严格有界**：条数 / 字数 / 切片数 / 字节四重上限，一次调用最多取一段切片。
 */
object PluginHostData {

    // ---- 有界查询常量 ----
    const val MAX_HISTORY_LIMIT = 20
    const val MAX_HISTORY_CHARS = 4_000
    const val MAX_MESSAGE_CHARS = 800
    const val MAX_QUERY_CHARS = 120
    const val MAX_ATTACHMENT_SLICES = 1
    const val MAX_ATTACHMENT_BYTES = 450_000

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val SYSTEM_REMINDER = Regex("(?s)<system-reminder>.*?</system-reminder>")

    // ---- 会话历史只读查询 ----
    /**
     * 从按新→旧排列的会话消息里取一段只读历史，返回 JSON 字符串信封。
     *
     * @param reqJson `{"conversation_id":1,"limit":10,"offset":0,"query":"天气","max_chars":4000}`
     * @param messages 已经按新→旧排好（如 MessageDao.getLatest），会再次按会话隔离过滤
     * @param currentConversationId 当前会话 id；请求里给别的 id 直接拒绝
     */
    fun historyRead(reqJson: String, messages: List<MessageEntity>, currentConversationId: Long): String {
        val req = parseObject(reqJson) ?: return err("请求格式非法")
        val requestedConv = req["conversation_id"]?.jsonPrimitive?.longOrNull
        if (requestedConv != null && requestedConv != currentConversationId) {
            return err("只能读取当前会话")
        }
        if (currentConversationId < 0) return err("无会话上下文")
        val limit = (req["limit"]?.jsonPrimitive?.longOrNull ?: 10L)
            .toInt().coerceIn(1, MAX_HISTORY_LIMIT)
        val offset = (req["offset"]?.jsonPrimitive?.longOrNull ?: 0L)
            .toInt().coerceAtLeast(0)
        val query = req["query"]?.jsonPrimitive?.content?.trim().orEmpty().take(MAX_QUERY_CHARS)
        val maxChars = (req["max_chars"]?.jsonPrimitive?.longOrNull ?: MAX_HISTORY_CHARS.toLong())
            .toInt().coerceIn(200, MAX_HISTORY_CHARS)

        val scoped = messages.asSequence()
            .filter { it.conversationId == currentConversationId }
            .filter { it.role in setOf("user", "assistant", ForwardSnapshot.ROLE) }
            .mapNotNull { m ->
                val text = when (m.role) {
                    ForwardSnapshot.ROLE -> ForwardSnapshot.decode(m.content)?.promptText().orEmpty()
                    "assistant" -> m.content
                    else -> m.content
                }
                if (MoodDirective.silenceNote(text) != null || text.isBlank()) return@mapNotNull null
                val clean = SYSTEM_REMINDER.replace(text, "").trim().take(MAX_MESSAGE_CHARS)
                if (clean.isEmpty()) return@mapNotNull null
                m to clean
            }
            .toList()

        val matched = if (query.isEmpty()) scoped
        else scoped.filter { (_, text) -> text.contains(query, ignoreCase = true) }
        val picked = matched.drop(offset).take(limit)
        var used = 0
        val rows = ArrayList<JsonObject>(picked.size)
        var truncated = false
        for ((m, text) in picked) {
            val room = maxChars - used
            if (room <= 0) { truncated = true; break }
            val chunk = if (text.length > room) {
                truncated = true
                text.take(room)
            } else text
            used += chunk.length
            rows += buildJsonObject {
                put("id", m.id)
                put("role", if (m.role == ForwardSnapshot.ROLE) "user" else m.role)
                put("content", chunk)
                put("created_at", m.createdAt)
            }
        }
        return buildJsonObject {
            put("ok", true)
            put("messages", kotlinx.serialization.json.JsonArray(rows))
            put("returned", rows.size)
            put("total", matched.size)
            put("truncated", truncated || matched.size > offset + limit)
        }.toString()
    }

    // ---- 图片附件按需读取 ----
    /**
     * 按需读取一条图片附件的一段切片 data-url。
     *
     * @param reqJson `{"attachment_id":10,"slice":2}`
     * @param attachment 附件行；null / 非当前会话 / 非图片都拒绝
     * @param owningConversationId 附件所属消息的会话 id
     * @param currentConversationId 当前会话 id
     */
    fun attachmentRead(
        reqJson: String,
        attachment: AttachmentEntity?,
        owningConversationId: Long?,
        currentConversationId: Long,
    ): String {
        val req = parseObject(reqJson) ?: return err("请求格式非法")
        val id = attachment?.id
        if (attachment == null || id == null || currentConversationId < 0 ||
            owningConversationId != currentConversationId
        ) return err("无权读取该附件")
        val paths = AttachmentMedia.decodeSlicePaths(attachment.slicePaths).ifEmpty {
            listOf(attachment.localPath)
        }
        val isImage = attachment.mimeType.startsWith("image/") || paths.any { it.endsWith(".jpg", true) }
        if (!isImage || paths.isEmpty()) {
            return err("仅支持图片切片按需读取；文件识别只走服务商")
        }
        val requestedSlice = req["slice"]?.jsonPrimitive?.longOrNull?.toInt()
        val start = (requestedSlice ?: 0).coerceIn(0, paths.lastIndex)
        val count = if (requestedSlice != null) 1 else MAX_ATTACHMENT_SLICES
        val urls = ArrayList<String>(count)
        var bytes = 0
        for (i in start until minOf(paths.size, start + count)) {
            val url = AttachmentMedia.encodeFile(paths[i]) ?: continue
            val approx = AttachmentWindowBytes.ofDataUrl(url)
            if (bytes + approx > MAX_ATTACHMENT_BYTES) {
                if (urls.isEmpty()) return err("切片超过单次读取上限")
                break
            }
            urls += url
            bytes += approx
        }
        if (urls.isEmpty()) return err("切片文件不可读")
        return buildJsonObject {
            put("ok", true)
            put("attachment_id", id)
            put("slice_start", start)
            put("total_slices", paths.size)
            put("slices", kotlinx.serialization.json.JsonArray(urls.map { kotlinx.serialization.json.JsonPrimitive(it) }))
            put("bytes", bytes)
            put(
                "note",
                if (paths.size <= 1) "" else "【长图共 ${paths.size} 段，本次为第 ${start + 1} 段】",
            )
            put("truncated", start + urls.size < paths.size)
        }.toString()
    }

    /** 把请求 JSON 解析成对象，非法格式返回 null 由调用方统一回错误信封。 */
    private fun parseObject(raw: String): JsonObject? = runCatching {
        json.parseToJsonElement(raw) as? JsonObject
    }.getOrNull()

    /** 构造失败 JSON 信封，包含 ok 为 false 与简短原因。 */
    private fun err(reason: String): String = buildJsonObject {
        put("ok", false)
        put("error", reason)
    }.toString()
}

// ---- 请求解析与错误信封 ----
/** 只算 data-url 近似原始字节（base64 3/4），避免依赖上层 context 包造成循环引用。 */
private object AttachmentWindowBytes {
    /** 按 base64 长度估算 data-url 对应的原始字节数，避免依赖上层包造成循环引用。 */
    fun ofDataUrl(url: String): Int {
        val b64 = url.substringAfter("base64,", "")
        return if (b64.isEmpty()) 0 else b64.length * 3 / 4
    }
}

// ---- 宿主只读数据源抽象 ----
/** 供 HostBridge 使用的只读查询抽象，便于 JVM 单测注入假数据。 */
interface PluginReadOnlySource {
    /** 当前会话 id；非会话上下文返回 -1。 */
    fun currentConversationId(): Long

    /** 历史只读查询；返回 JSON 信封。 */
    fun historyRead(reqJson: String): String

    /** 附件切片按需读取；返回 JSON 信封。 */
    fun attachmentRead(reqJson: String): String
}
