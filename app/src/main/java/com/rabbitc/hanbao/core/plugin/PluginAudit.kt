package com.rabbitc.hanbao.core.plugin

import com.rabbitc.hanbao.core.tool.ToolAuditRecord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * 插件结构化日志写入与查询：按行落进 Room 的 `plugin_logs` 表，
 * 同时受条数上限 [MAX_LINES] 与保留期 [RETENTION_DAYS] 天双重约束。
 *
 * 类别：
 * - `plugin`：Lua `host_log` 与宿主普通审计（兼容老口径）
 * - `tool`：工具协议审计（耗时 / 成败 / 超时 / 脱敏错误摘要）
 * - `host`：系统能力调用审计（notify / clipboard / share / calendar / read 等）
 * - `system`：插件启停与加载
 *
 * 所有写入前都过 [PluginLogSanitizer.redact]，敏感值绝不落库；
 * `log` 可能在插件线程或宿主回调里同步调用，不依赖页面生命周期，也不抛异常影响插件执行。
 */
class PluginAudit(private val dao: PluginLogDao) {

    // ---- 日志写入 ----
    /**
     * 写一条普通日志：换行压成空格、脱敏并按 [MAX_LINE_CHARS] 截断，随后插入并裁剪旧记录。
     * @param line 已格式化的日志行
     */
    fun log(line: String) {
        val safe = PluginLogSanitizer.redact(line)
        write(
            PluginLogEntity(
                line = safe,
                pluginId = extractPluginId(safe),
                category = CATEGORY_PLUGIN,
                level = extractLevel(safe),
            ),
        )
    }

    /** 写一条带插件身份与类别的结构化日志。 */
    fun logEntry(
        pluginId: String,
        category: String,
        level: String = "INFO",
        line: String,
        toolName: String = "",
        durationMs: Long = 0L,
        ok: Boolean = true,
    ) {
        write(
            PluginLogEntity(
                line = PluginLogSanitizer.redact(line),
                pluginId = pluginId.take(64),
                category = category,
                level = level,
                toolName = toolName.take(80),
                durationMs = durationMs.coerceAtLeast(0L),
                ok = ok,
            ),
        )
    }

    /** 工具协议审计：记录单次调用的工具名、耗时、成败、超时与脱敏错误摘要。 */
    fun logTool(record: ToolAuditRecord) {
        val status = when {
            record.timedOut -> "TIMEOUT"
            !record.ok -> "FAIL"
            else -> "OK"
        }
        val detail = if (record.ok) "" else " ${PluginLogSanitizer.redact(record.error, 160)}"
        val line = "[${record.pluginId.ifBlank { "tool" }}][TOOL][$status] " +
            "${record.name} ${record.durationMs}ms$detail"
        logEntry(
            pluginId = record.pluginId,
            category = CATEGORY_TOOL,
            level = if (record.ok) "INFO" else "WARN",
            line = line,
            toolName = record.name,
            durationMs = record.durationMs,
            ok = record.ok,
        )
    }

    /** 系统能力调用审计：只记能力与结果，不记正文 / 剪贴板 / 日历内容。 */
    fun logHost(pluginId: String, capability: String, ok: Boolean, detail: String = "") {
        val line = "[$pluginId][HOST] $capability ${if (ok) "ok" else "denied"}" +
            if (detail.isBlank()) "" else " ${PluginLogSanitizer.redact(detail, 120)}"
        logEntry(
            pluginId = pluginId,
            category = CATEGORY_HOST,
            level = if (ok) "INFO" else "WARN",
            line = line,
            ok = ok,
        )
    }

    // ---- 查询与过期清理 ----
    /** 读取最近日志（新→旧），供插件设置页展示。 */
    suspend fun recent(limit: Int = MAX_LINES, category: String? = null, pluginId: String? = null) =
        withContext(Dispatchers.IO) {
            when {
                !pluginId.isNullOrBlank() -> dao.recentForPlugin(pluginId, limit)
                !category.isNullOrBlank() -> dao.recentByCategory(category, limit)
                else -> dao.recent(limit)
            }
        }

    /** 清空日志；界面入口必须二次确认并告知后果。 */
    suspend fun clear() = withContext(Dispatchers.IO) { dao.clear() }

    /** 启动时清理超过 [RETENTION_DAYS] 天的历史日志，避免长期不写入时旧日志残留。 */
    suspend fun pruneExpired() = withContext(Dispatchers.IO) {
        runCatching { dao.deleteBefore(retentionCutoff()) }
    }

    // ---- 同步落库与字段解析 ----
    /** 同步写入 + 条数 / 保留期裁剪；插件调用线程不是 UI 线程，等这次写入完成保证日志不丢。 */
    private fun write(entry: PluginLogEntity) {
        runCatching {
            runBlocking(Dispatchers.IO) {
                dao.insert(entry)
                dao.trim(MAX_LINES)
                dao.deleteBefore(retentionCutoff())
            }
        }
    }

    /** 从 `[pluginId][LEVEL]` 前缀还原插件 id，兼容未带结构化列的旧日志写入点。 */
    private fun extractPluginId(line: String): String =
        line.removePrefix("[").substringBefore(']').take(64)

    /** 从 `[pluginId][LEVEL]` 前缀还原级别。 */
    private fun extractLevel(line: String): String =
        runCatching {
            val rest = line.substringAfter("][", "")
            rest.substringBefore(']').takeIf { it in setOf("DEBUG", "INFO", "WARN", "ERROR") }
        }.getOrNull() ?: "INFO"

    // ---- 类别与保留期常量 ----
    companion object {
        const val MAX_LINES = 500
        /** 插件日志在数据库里只保留最近 30 天。 */
        const val RETENTION_DAYS = 30
        const val RETENTION_MILLIS = RETENTION_DAYS * 24L * 60 * 60 * 1000

        /** 计算保留期截止时间：早于该时间的日志应删除。 */
        fun retentionCutoff(now: Long = System.currentTimeMillis()): Long = now - RETENTION_MILLIS
        // 要装得下 PluginLog.MAX_BODY_CHARS(320) + 插件 id / 级别前缀。
        const val MAX_LINE_CHARS = 400
        const val CATEGORY_PLUGIN = "plugin"
        const val CATEGORY_TOOL = "tool"
        const val CATEGORY_HOST = "host"
        const val CATEGORY_SYSTEM = "system"
        val CATEGORIES = listOf("all", CATEGORY_PLUGIN, CATEGORY_TOOL, CATEGORY_HOST, CATEGORY_SYSTEM)
    }
}
