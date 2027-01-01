package com.rabbitc.hanbao.core.plugin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 角色级提示词增强设置：按角色存放在 `personalityJson` 的 `plugin_enhancement` 字段里。
 *
 * 为什么不放进 [plugin_state]：那张表按插件 id 全局共享，没有角色维度；而理工科人设、
 * 语言增强这类设置需要同一插件在不同角色下各有一份且与情绪、关系等角色级开关同生命周期。
 * 这里沿用 [com.rabbitc.hanbao.core.companion.PersonaSettings] 的读-改-写口径，
 * 不重写整份人格 JSON，避免冲掉关系档案、军师设定等其它字段。
 *
 * 每层结构为 `pluginId -> (settingKey -> settingValue)`，值统一是字符串，
 * 与 manifest 的 default 及 Lua `host_setting` 的返回口径一致。
 */
object RolePluginEnhancements {

    /** personalityJson 中存放角色级插件增强设置的键名。 */
    const val JSON_KEY = "plugin_enhancement"

    /** 角色级总开关键名：与插件自身启停键解耦，便于任何增强插件都能被角色单独关掉。 */
    const val ENABLED_KEY = "__enabled"

    private val json = Json { ignoreUnknownKeys = true; coerceInputValues = true }

    // ---- 模板与读取 ----
    /**
     * 从已加载的插件清单生成新建角色的默认模板。
     *
     * 只取声明 `promptEnhancement = true` 的插件，各项参数默认值来自 manifest 的 `roleScoped` 项，
     * 但总开关一律默认关闭：新角色不该凭空带上理工科人设或语言风格增强，要由用户显式打开。
     * 模板快照在角色创建时落进 personalityJson，之后改 manifest 默认值不会回写已有角色；
     * 老角色没有这份快照时仍按 [enabledOf] 的缺省开启口径兼容。
     *
     * @param manifests 当前宿主的插件清单
     * @return 插件 id 到设置键值表的映射
     */
    fun defaultsOf(manifests: List<PluginManifest>): Map<String, Map<String, String>> =
        manifests.filter { it.promptEnhancement }.associate { manifest ->
            manifest.id to (
                mapOf(ENABLED_KEY to "false") +
                    manifest.roleSettings().associate { it.key to it.default }
                )
        }

    /**
     * 读取一份人格 JSON 里的全部角色级插件增强设置。
     *
     * 字段缺失或 JSON 不合法时返回空表，由调用方按 manifest 默认模板补齐，绝不抛异常打断聊天。
     *
     * @param personalityJson 角色人格 JSON
     */
    fun of(personalityJson: String): Map<String, Map<String, String>> {
        val root = runCatching {
            json.parseToJsonElement(personalityJson).jsonObject[JSON_KEY]?.jsonObject
        }.getOrNull() ?: return emptyMap()
        return root.mapValues { (_, node) ->
            runCatching {
                node.jsonObject.mapValues { (_, value) -> value.jsonPrimitive.content }
            }.getOrDefault(emptyMap())
        }
    }

    /**
     * 读取某个插件在该角色下的设置值；没有记录时返回空表。
     *
     * @param personalityJson 角色人格 JSON
     * @param pluginId 插件规范 id
     */
    fun valuesOf(personalityJson: String, pluginId: String): Map<String, String> =
        of(personalityJson)[pluginId].orEmpty()

    /**
     * 某个插件在该角色下是否启用提示词增强；缺省为开，与全局插件开关是两层关系。
     *
     * @param personalityJson 角色人格 JSON
     * @param pluginId 插件规范 id
     */
    fun enabledOf(personalityJson: String, pluginId: String): Boolean {
        val value = valuesOf(personalityJson, pluginId)[ENABLED_KEY] ?: return true
        return value == "true" || value == "1"
    }

    // ---- 落库 ----
    /**
     * 单项写入：只改指定插件的一个设置键，保留该插件其它键与人格 JSON 的其它字段。
     *
     * @param personalityJson 角色人格 JSON
     * @param pluginId 插件规范 id
     * @param key 设置键
     * @param value 设置值（统一字符串）
     * @return 写回后的完整人格 JSON
     */
    fun write(
        personalityJson: String,
        pluginId: String,
        key: String,
        value: String,
    ): String = writeValues(personalityJson, pluginId, mapOf(key to value))

    /**
     * 批量写入一个插件的设置项，用于模板初始化或整页回填。
     *
     * @param personalityJson 角色人格 JSON
     * @param pluginId 插件规范 id
     * @param values 要覆盖的键值表
     * @return 写回后的完整人格 JSON
     */
    fun writeValues(
        personalityJson: String,
        pluginId: String,
        values: Map<String, String>,
    ): String {
        if (pluginId.isBlank() || values.isEmpty()) return personalityJson
        val current = of(personalityJson).toMutableMap()
        val merged = current[pluginId].orEmpty().toMutableMap().apply { putAll(values) }
        current[pluginId] = merged
        return writeAll(personalityJson, current)
    }

    /**
     * 整表写入，保留 personalityJson 中除 [JSON_KEY] 外的所有字段。
     *
     * @param personalityJson 角色人格 JSON
     * @param all 插件 id 到设置键值表的映射
     * @return 写回后的完整人格 JSON
     */
    fun writeAll(
        personalityJson: String,
        all: Map<String, Map<String, String>>,
    ): String {
        val root = runCatching {
            json.parseToJsonElement(personalityJson).jsonObject
        }.getOrDefault(JsonObject(emptyMap()))
        val enhancement = buildJsonObject {
            all.forEach { (pluginId, values) ->
                put(pluginId, buildJsonObject {
                    values.forEach { (key, value) -> put(key, JsonPrimitive(value)) }
                })
            }
        }
        return json.encodeToString(
            JsonObject.serializer(),
            JsonObject(root + (JSON_KEY to enhancement)),
        )
    }
}
