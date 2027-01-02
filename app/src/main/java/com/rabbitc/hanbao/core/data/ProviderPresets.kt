package com.rabbitc.hanbao.core.data

/** 内置服务商预设，用户仍可自由填写自定义 Base URL。 */
data class ProviderPreset(
    val name: String,
    val baseUrl: String,
    val defaultModel: String,
)

/** 内置服务商预设，提供默认 Base URL 与推荐模型。 */
object ProviderPresets {

    // ---- 内置预设 ----
    /**
     * 只填官方文档给出的 OpenAI Chat Completions 兼容地址；
     * 模型名用各家当前推荐的通用 / 高性价比档，用户可随时改或用获取模型列表重选。
     *
     * 注意：
     * - 充值页 / 余额接口 / 联网与 Files 能力统一在 ProviderCatalog 里维护，预设不等于能力声明。
     * - 阿里百炼新版域名带 WorkspaceId，这里保留仍可用的通用兼容域名。
     * - 部分推理模型输出 thought token，默认最大输出偏小时容易空回复。
     */
    val all = listOf(
        ProviderPreset("DeepSeek", "https://api.deepseek.com", "deepseek-flash"),
        ProviderPreset("OpenAI", "https://api.openai.com/v1", "gpt-6.2-sol"),
        ProviderPreset("Gemini", "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-4-hydrogen"),
        ProviderPreset("Kimi", "https://api.moonshot.cn/v1", "kimi-k3"),
        ProviderPreset("智谱 GLM", "https://open.bigmodel.cn/api/paas/v4", "glm-5.3-flash"),
        ProviderPreset("阿里百炼 Qwen", "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen3.8-max"),
        ProviderPreset("MiniMax", "https://api.minimax.cn/v1", "MiniMax-M4"),
        ProviderPreset("硅基流动", "https://api.siliconflow.cn/v1", "deepseek-ai/DeepSeek-V3.2"),
        ProviderPreset("OpenRouter", "https://openrouter.ai/api/v1", "openai/gpt-4o-mini"),
        ProviderPreset("Groq", "https://api.groq.com/openai/v1", "llama-3.3-70b-versatile"),
        // 只提供语音合成，添加后可单独作为角色嘴巴的在线音色来源
        ProviderPreset("ElevenLabs", "https://api.elevenlabs.io", "eleven_v4"),
    )

    // ---- 自定义兜底与地址匹配 ----
    /** 非预设 Base URL 的兜底选项：不填地址与模型，只用于 UI 标记自定义服务。 */
    const val OTHER_NAME = "其他"
    val other = ProviderPreset(OTHER_NAME, "", "")

    /**
     * 憨包中转站模式的显示名与协议标记。
     *
     * 选中后地址、模型与 Key 全由用户按中转站实际填写，App 不校验地址准不准；
     * 协议列写 [RELAY_PROTOCOL]，解析能力时按憨包中转站放行语音、余额与音色清单，
     * 不再走服务商目录，也不探测 /relay/status。
     */
    const val RELAY_NAME = "憨包中转站"
    const val RELAY_PROTOCOL = "RELAY"
    val relay = ProviderPreset(RELAY_NAME, "", "")

    /** 预设芯片的完整顺序：官方预设在前，憨包中转站模式与兜底的自定义在后。 */
    val choices: List<ProviderPreset> = all + relay + other

    /** 名称是否等于某个官方预设、憨包中转站或兜底名；用于切换憨包中转站模式时判断要不要改名称。 */
    fun isBuiltInChoiceName(name: String): Boolean {
        val trimmed = name.trim()
        return trimmed.isEmpty() ||
            trimmed == OTHER_NAME ||
            trimmed == RELAY_NAME ||
            all.any { it.name.equals(trimmed, ignoreCase = true) }
    }

    /**
     * 按 Base URL 匹配预设芯片；不在官方清单里的地址（含空串）一律归其他。
     *
     * 只比较规范化后的 Base URL（去首尾空白与末尾斜杠），不按服务名猜，
     * 避免用户改了名字后仍误高亮旧预设。
     */
    fun matchByBaseUrl(baseUrl: String): ProviderPreset {
        val normalized = baseUrl.trim().trimEnd('/')
        if (normalized.isEmpty()) return other
        return all.firstOrNull {
            it.baseUrl.trim().trimEnd('/').equals(normalized, ignoreCase = true)
        } ?: other
    }
}
