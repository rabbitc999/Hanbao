package com.rabbitc.hanbao.core.plugin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * 消息长按菜单的插件扩展协议（`ui[].point = "message_action"`）。
 *
 * 插件只要在 manifest 里声明扩展点 + `launch.tool`，并在用户打开开关后，
 * 宿主就会在长按任意非系统消息时自动追加菜单项；点击时把所选消息压成结构化
 * `message` 对象并进 `launch.args` 交给插件处理，宿主不硬编码任何插件 id。
 *
 * 纯 JVM 规则面，便于单测覆盖资格判定与参数合并。
 */
object MessageActionProtocol {
    const val POINT = "message_action"
    /** 菜单里的插件扩展项上限，避免长按菜单被刷屏。 */
    const val MAX_ITEMS = 4
    const val MAX_LABEL_CHARS = 8
    const val MAX_MESSAGE_CHARS = 4_000

    /** 宿主交给插件的结构化所选消息。 */
    data class SelectedMessage(
        val id: Long,
        val role: String,
        /** 剥掉关系 / 情绪哨兵与画图围栏后的纯文字。 */
        val text: String,
        /** 带 `[图片]` / `[文件]` 占位的展示文字。 */
        val display: String,
        val createdAt: Long,
        val sender: String,
        val conversationId: Long,
    )

    /** 该插件是否具备可用的消息动作声明：已启用 + 声明 point + tool 已导出。 */
    fun eligibleExtension(manifest: PluginManifest, enabled: Boolean): PluginUiExtension? {
        if (!enabled) return null
        val ext = manifest.ui.firstOrNull { it.point == POINT && it.launch != null } ?: return null
        val launch = ext.launch ?: return null
        if (launch.tool.isBlank() || launch.tool !in manifest.tools) return null
        return ext
    }

    /** 合并 `launch.args` 与 `message` 对象；基础参数在前，消息字段固定注入不覆盖其它键。 */
    fun mergeArgs(baseArgs: String, selected: SelectedMessage): String {
        val base = runCatching { Json.parseToJsonElement(baseArgs.ifBlank { "{}" }).jsonObject }
            .getOrDefault(buildJsonObject {})
        return buildJsonObject {
            base.forEach { (k, v) -> put(k, v) }
            put("message", buildJsonObject {
                put("id", selected.id)
                put("role", selected.role)
                put("text", selected.text.take(MAX_MESSAGE_CHARS))
                put("display", selected.display.take(MAX_MESSAGE_CHARS))
                put("createdAt", selected.createdAt)
                put("sender", selected.sender)
                put("conversationId", selected.conversationId)
            })
        }.toString()
    }
}
