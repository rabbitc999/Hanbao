package com.rabbitc.hanbao.core.plugin

/**
 * 插件日志脱敏（纯 JVM，可单测）。
 *
 * 硬规则：真实 Key / token / 密码绝不落进任何日志、数据库或 git 提交。
 * 这里在写入 `plugin_logs` 前做最后一道兜底：把 `sk-` / `Bearer ` / `ks:`
 * 开头的凭据与 `data:image/...;base64,` 大段图片串打码，再统一压成单行并限长。
 * 与 CLI `plugin::engine::log_sanitizer` 对齐。
 */
object PluginLogSanitizer {

    // ---- 脱敏规则与入口 ----
    private val SECRET = Regex("(?i)(sk-[a-z0-9_\\-]{6,}|bearer\\s+[a-z0-9._\\-]{6,}|ks:[a-z0-9._\\-]{6,})")
    private val DATA_URL = Regex("data:image/[a-z0-9.+-]+;base64,[A-Za-z0-9+/=]+")

    /** 脱敏并截到 [maxChars] 字；换行压成空格。 */
    fun redact(raw: String, maxChars: Int = PluginAudit.MAX_LINE_CHARS): String {
        val flat = DATA_URL.replace(raw.replace('\n', ' ').replace('\r', ' '), "data:image/***")
        return SECRET.replace(flat, "***").take(maxChars)
    }
}
