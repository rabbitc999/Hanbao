package com.rabbitc.hanbao.core.plugin

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

// ---- 清单主结构 ----
/**
 * 插件清单（`manifest.toml` 优先，兼容 `manifest.json`）。
 *
 * 只声明"插件能做什么"，不含实现。`kind` 决定 SKILL.md 的注入方式：
 * prompt 类由 `on_prompt` 运行时决定，tool 类随工具注册注入。
 */
@Serializable
data class PluginManifest(
    val id: String,
    val name: String,
    /** 展示用作者名；内置插件统一署名小兔糖糖_OvO。 */
    val author: String = "小兔糖糖_OvO",
    /** 命名空间：同名包可用 authorId.pluginId 访问。 */
    val authorId: String = "rabbitc",
    val version: String = "1.0.0",
    /** 许可证名或 SPDX 标识（如 MIT、Apache-2.0）；空串表示未声明。 */
    val license: String = "",
    /** 许可证全文或说明链接，可选；仅展示不打开。 */
    @SerialName("licenseUrl") val licenseUrl: String = "",
    @SerialName("minAppVersion") val minAppVersion: String = "",
    @SerialName("apiVersion") val apiVersion: Int = 1,
    /**
     * 可选插件：默认不随 APK / CLI 标准包分发与加载，构建或运行加 `--all-plugin` 才纳入。
     * 用于游戏、彩蛋类插件（棋类 / 猜拳等），核心能力插件不标。
     */
    val optional: Boolean = false,
    /**
     * 宿主 API 兼容区间。缺省 0 表示不限（兼容老插件）；填写后加载时校验当前宿主 API 版本
     * （[HOST_API_VERSION]）落在 [apiVersionMin, apiVersionMax] 内，否则拒绝加载并记审计。
     */
    @SerialName("apiVersionMin") val apiVersionMin: Int = 0,
    @SerialName("apiVersionMax") val apiVersionMax: Int = 0,
    /** 依赖的插件（id + 版本下限）。加载时要求依赖已扫描到且版本满足，否则拒绝加载。 */
    @SerialName("dependsOn") val dependsOn: List<PluginDependency> = emptyList(),
    val kind: List<String> = listOf("tool"),
    val hooks: List<String> = emptyList(),
    val commands: List<String> = emptyList(),
    val tools: List<String> = emptyList(),
    val timers: List<PluginTimer> = emptyList(),
    /** 主动触发条件：keyword / daily / idle，由宿主在安全点评估后调 `on_trigger`。 */
    val triggers: List<PluginTrigger> = emptyList(),
    /** 声明式 UI 扩展点：chat_toolbar / settings_page / detail_page。 */
    val ui: List<PluginUiExtension> = emptyList(),
    /** HTML 画布页面声明；老插件缺省 null，继续走聊天页直出。 */
    @SerialName("webview") val webview: PluginWebViewSpec? = null,
    /** 允许 require 的其他插件模块；设置与密钥不会随模块共享。 */
    val moduleDependencies: List<PluginModuleDependency> = emptyList(),
    val permissions: List<String> = emptyList(),
    val settings: List<PluginSettingDef> = emptyList(),
    /**
     * 技能文档组：Markdown 文件名列表，支持单个字符串写法（老清单）与数组写法。
     *
     * 共享说明（SKILL.md）给 on_prompt 的 inject_skill；
     * `SKILL.<工具名>.md` 在 load_skill 或参数不合法时按工具按需加载，
     * 避免一个插件多个工具时把整篇说明重复塞给模型。选择规则见 [PluginSkills]。
     */
    val skill: List<String> = emptyList(),
    /**
     * 声明式提示词增强：插件无需写 Lua `on_prompt`，在这里写一段文本即可注入动态上下文。
     *
     * 用途：用户插件可据此声明《你有能力真正完成下面的事》这类能力提示，
     * 不必为了拼一段静态文本额外建 LuaState。与 `on_prompt` 返回的 fragment 合并，
     * 声明式在前、Lua 在后；两者都为空时本插件不注入任何提示词。
     */
    @SerialName("promptText") val promptText: String = "",
    /**
     * 角色级提示词增强：只有显式声明 true 的插件才进入角色设置里的增强页并受角色开关控制。
     *
     * 与 [promptText] / `on_prompt` 的运行时上下文片段严格区分：位置天气、对局状态、技能说明
     * 等片段始终注入，不显示为角色能力，也不由角色开关门控。缺省 false，老插件行为不变。
     */
    @SerialName("promptEnhancement") val promptEnhancement: Boolean = false,
    /** 可选介绍页：插件详情 Activity 会渲染这个 Markdown 文件。 */
    val readme: String = "README.md",
    val entry: String = "main.lua",
) {
    val isPrompt: Boolean get() = "prompt" in kind
    val isTool: Boolean get() = "tool" in kind
    /** 是否参与角色级提示词增强：需要声明增强身份，且有可供角色配置的设置项。 */
    val isRoleEnhancement: Boolean get() = promptEnhancement && roleSettings().isNotEmpty()
    /**
     * 是否注册了钩子。
     * @param name 名称
     */
    fun hasHook(name: String): Boolean = name in hooks

    /** API 兼容区间是否覆盖当前宿主版本；min/max 为 0 表示该侧不限。 */
    fun apiCompatible(hostVersion: Int = HOST_API_VERSION): Boolean =
        (apiVersionMin <= 0 || hostVersion >= apiVersionMin) &&
            (apiVersionMax <= 0 || hostVersion <= apiVersionMax)

    // ---- 清单解析与改写 ----
    companion object {
        /** 当前宿主实现的插件 API 版本。manifest 的 apiVersionMin/Max 与之比对。 */
        const val HOST_API_VERSION = 2

        /** 宽松解析：插件作者多写字段、少写可选字段都不该让整个插件加载失败。 */
        val json = Json {
            ignoreUnknownKeys = true
            coerceInputValues = true
        }

        /**
         * 解析 JSON 清单；TOML 清单请走 [load] 或 [parseToml]。
         *
         * skill 字段兼容老版的单个字符串写法：先归一成数组再反序列化，
         * 其余字段保持严格类型，避免宽松转换掩盖真正的清单错误。
         * @param text 文本
         */
        fun parse(text: String): PluginManifest {
            val element = json.parseToJsonElement(text)
            val normalized = if (element is JsonObject) {
                val skill = element["skill"]
                if (skill is JsonPrimitive && skill.isString) {
                    JsonObject(element + ("skill" to JsonArray(listOf(JsonPrimitive(skill.content)))))
                } else {
                    element
                }
            } else {
                element
            }
            return json.decodeFromJsonElement(serializer(), normalized)
        }

        /** 解析 TOML 清单：先转成等价 JSON，再复用同一套宽松反序列化。 */
        fun parseToml(text: String): PluginManifest = parse(Toml.toJson(text))

        /** 在插件目录里找清单：优先 manifest.toml，其次 manifest.json；都没有返回 null。 */
        fun findFile(dir: File): File? =
            listOf("manifest.toml", "manifest.json").map { File(dir, it) }.firstOrNull { it.isFile }

        /** 从目录加载清单（自动识别 TOML / JSON）。 */
        fun loadDir(dir: File): PluginManifest {
            val file = findFile(dir) ?: error("插件目录缺少 manifest.toml / manifest.json: ${dir.name}")
            return load(file)
        }

        /** 从清单文件加载（按扩展名识别 TOML / JSON）。 */
        fun load(file: File): PluginManifest =
            (if (file.name.endsWith(".toml")) parseToml(file.readText(Charsets.UTF_8))
            else parse(file.readText(Charsets.UTF_8)))

        /** 序列化回 JSON：导入期改写 entry（源码→字节码）后落盘用，保留全部字段。 */
        fun toJson(manifest: PluginManifest): String = json.encodeToString(serializer(), manifest)

        /**
         * 改写清单里的 entry 字段：TOML 保留原格式只替换顶层 entry 行，JSON 走序列化写回。
         * 导入与构建期把入口编译成 .luac 后调用，避免把用户的 TOML 清单改成 JSON。
         */
        fun updateEntry(file: File, entry: String) {
            if (!file.name.endsWith(".toml")) {
                file.writeText(toJson(parse(file.readText(Charsets.UTF_8)).copy(entry = entry)), Charsets.UTF_8)
                return
            }
            val text = file.readText(Charsets.UTF_8)
            val line = """(?m)^entry\s*=\s*(?:"[^"]*"|'[^']*')\s*(?:#.*)?$""".toRegex()
            val replaced = line.replaceFirst(text, "entry = \"$entry\"")
            file.writeText(
                if (replaced != text) replaced else text.trimEnd() + "\nentry = \"$entry\"\n",
                Charsets.UTF_8,
            )
        }
    }
}

// ---- 画布与依赖声明 ----
/**
 * HTML 画布声明：入口是构建期打包好的单文件内联 HTML（CSS + JS 内联，无外链资源）。
 *
 * 页面只通过 `canvas://action?d=<base64url(json)>` 回传动作、通过 `window.onState` 接收状态；
 * 联网需在 manifest.permissions 里另声明 `webview:<域名>`，否则完全禁网。
 */
@Serializable
data class PluginWebViewSpec(
    val entry: String = "",
) {
    /** 入口合法性：相对路径、无 ..、仅 .html。 */
    val isValid: Boolean
        get() = entry.isNotBlank() && !entry.startsWith("/") && !entry.contains("\\") &&
            !entry.split("/").contains("..") && entry.endsWith(".html", ignoreCase = true) &&
            entry.length <= 120
}

/** 插件依赖声明：按 id 依赖另一插件，[minVersion] 为最低版本（含），空表示不限制版本。 */
@Serializable
data class PluginDependency(
    val id: String,
    @SerialName("minVersion") val minVersion: String = "",
)

// ---- 语义化版本比较 ----
/**
 * 语义化版本比较（只比数字段，忽略 `v` 前缀与预发布后缀），纯函数便于单测。
 * 例如 1.10.0 > 1.9.0；无法解析时返回 false（保守：不认为满足，避免误放行）。
 */
fun versionAtLeast(actual: String, required: String): Boolean {
    if (required.isBlank()) return true
    /**
     * 解析。
     * @param v 输入参数 v
     */
    fun parse(v: String): List<Int>? {
        val core = v.trim().lowercase().removePrefix("v").split('-', '+').first()
        if (core.isEmpty()) return null
        val parts = core.split('.')
        return parts.map { it.toIntOrNull() ?: return null }
    }
    val a = parse(actual) ?: return false
    val b = parse(required) ?: return false
    for (i in 0 until maxOf(a.size, b.size)) {
        val ai = a.getOrElse(i) { 0 }
        val bi = b.getOrElse(i) { 0 }
        if (ai > bi) return true
        if (ai < bi) return false
    }
    return true
}

/** manifest 里声明的一个定时任务：id 与间隔分钟数。 */
@Serializable
data class PluginTimer(
    val id: String,
    @SerialName("interval_minutes") val intervalMinutes: Int = 15,
)

// ---- 定时任务与主动触发 ----
/**
 * 主动触发条件声明：让插件不必自己起定时轮询，由宿主在安全点统一评估。
 *
 * - `keyword`：用户发送文本包含 [value]（不分大小写）时触发；
 * - `daily`：设备本地时间到达 [value]（`HH:mm`）时触发，配合 WorkManager 周期检查；
 * - `idle`：用户距上次输入超过 [value] 分钟时触发，最小 15 分钟防打扰。
 *
 * [cooldownMinutes] 是同一触发器的最短间隔，默认 30 分钟，避免高频刷通知。
 */
@Serializable
data class PluginTrigger(
    val id: String = "",
    val type: String = "",
    val value: String = "",
    @SerialName("cooldownMinutes") val cooldownMinutes: Int = 30,
) {
    /** 声明是否合法；非法声明在加载阶段就被拒绝，不进入评估器。 */
    val isValid: Boolean
        get() = id.matches(Regex("[a-zA-Z0-9_-]{1,48}")) &&
            type in setOf("keyword", "daily", "idle") &&
            when (type) {
                "keyword" -> value.trim().length in 1..40
                "daily" -> runCatching {
                    val parts = value.split(':')
                    parts.size == 2 && parts[0].toInt() in 0..23 && parts[1].toInt() in 0..59
                }.getOrDefault(false)
                "idle" -> (value.toIntOrNull() ?: 0) >= 15
                else -> false
            } && cooldownMinutes in 1..1440
}

// ---- UI 扩展与模块依赖 ----
/**
 * UI 扩展点声明：声明入口位置、图标与点开后做什么。
 *
 * `point = "chat_more"` 表示插件主动申请出现在聊天页+更多面板：插件可选加入，
 * 未声明的默认不显示。[label] 作为面板图标下的名称，[icon] 是插件包内的 SVG 相对路径，
 * 由插件自带（不引用宿主系统图标）；读取失败时用默认图标兜底。
 *
 * [launch] 是启动参数：
 * - `point = "chat_more"`：聊天更多面板点击时若声明了它，直接打开插件画布页并按
 *   [PluginLaunch.tool] / [PluginLaunch.args] 执行工具；缺省才回退到插件详情页。
 * - `point = "message_action"`：消息长按菜单的插件动作项。长按任意非系统消息时，
 *   宿主自动追加已启用插件的这些菜单项；点击后把所选消息作为 `message` 字段并进
 *   [PluginLaunch.args] 交给 [PluginLaunch.tool] 处理，宿主不认识任何具体插件。
 *
 * 这样点开即用 / 长按即用都由插件自己声明，宿主不硬编码插件 id。
 */
@Serializable
data class PluginUiExtension(
    val point: String,
    val label: String = "",
    val icon: String = "",
    val launch: PluginLaunch? = null,
)

/**
 * UI 扩展点的启动参数：点入口或消息长按动作时 dispatch 的工具与参数。
 *
 * [tool] 是 spec 里的工具名；[args] 是基础参数 JSON 字符串；[title] 是画布页标题（缺省用 label）。
 * [direct] = true 表示直接执行：dispatch 一次工具、把 direct_reply 作为助手消息上屏，
 * 不打开画布页——适合消息处理这类点一下就出结果、无需选择的插件。
 * 默认 false 走画布页，工具需产出 HTML 交互界面（纪念日清单 / 猜拳 / 棋类）。
 * `message_action` 的动作还会额外注入 `message` 对象：
 * `{id, role, text, display, createdAt, sender, conversationId}`。
 */
@Serializable
data class PluginLaunch(
    val tool: String = "",
    val args: String = "{}",
    val title: String = "",
    val direct: Boolean = false,
)

/**
 * 跨插件 Lua 模块依赖。只开放 `modules` 列出的包内路径；
 * 被加载的模块运行在调用方 LuaState 中，读到的是调用方的 host_* 能力，不共享设置与密钥。
 */
@Serializable
data class PluginModuleDependency(
    val plugin: String,
    val modules: List<String> = emptyList(),
)

// ---- 设置项声明与值校验 ----
/**
 * 设置项声明。`section` / `group` 只是标题节点，不含 `key`。
 * 扁平数组（无 section/group）等价于一个无标题分组。
 */
@Serializable
data class PluginSettingDef(
    val key: String = "",
    val type: String = "string",
    val label: String = "",
    val default: String = "",
    val section: String = "",
    val group: String = "",
    val items: List<PluginSettingDef> = emptyList(),
    val options: List<String> = emptyList(),
    /** choice 类型是否多选；多选时值用英文逗号连接。 */
    val multiple: Boolean = false,
    /**
     * 角色级设置项：从插件设置页隐藏，改由角色设置里的提示词增强页按角色维护。
     *
     * 条目本身仍留在 manifest.settings，其 default 同时充当新建角色时的模板默认值，
     * 以及 CLI 侧 host_setting 的回落值；标记只影响 Android 设置页的展示归属。
     */
    val roleScoped: Boolean = false,
) {
    val isSection: Boolean get() = section.isNotBlank() && key.isBlank() && items.isNotEmpty()
    val isGroup: Boolean get() = group.isNotBlank() && key.isBlank() && items.isNotEmpty()
    val isSecret: Boolean get() = type == "secret"
}

/**
 * 设置值类型校验，纯 JVM 可测。
 *
 * 日期时间用 java.time 解析，避免把格式错误带进插件；image 只接受本地路径，
 * content:// 绝不持久化（相册选择后先复制进 filesDir 再存路径）。
 */
fun pluginSettingValueValid(def: PluginSettingDef, value: String): Boolean = when (def.type) {
    "int" -> value.toIntOrNull() != null
    "number" -> value.toDoubleOrNull() != null
    "bool" -> value == "true" || value == "false"
    "date" -> runCatching { java.time.LocalDate.parse(value) }.isSuccess
    "dateTime" -> runCatching { java.time.LocalDateTime.parse(value.replace(' ', 'T')) }.isSuccess
    "time" -> runCatching { java.time.LocalTime.parse(value) }.isSuccess
    "choice", "enum" -> {
        // options 支持 "显示文本|存储值"：校验按竖线右边的真实值比对。
        val allowed = def.options.map { it.substringAfter('|', it) }
        value.split(',').all { it.isBlank() || allowed.isEmpty() || it in allowed }
    }
    "secret" -> true
    "image" -> value.isBlank() || (!value.startsWith("content://") && !value.startsWith("file://"))
    else -> true
}
