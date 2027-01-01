package com.rabbitc.hanbao.core.data

// ---- ASR 协议族 ----
/**
 * 在线语音识别的协议族。
 *
 * 各家非流式转写接口形状不同，能力目录只声明协议与公开模型名，
 * 具体 multipart / JSON 请求由 core/voice 下对应实现负责，
 * 避免把某一家私有字段透传给别的服务商。
 */
enum class AsrProtocol {
    /** DeepSeek：POST /v1/tools/asr，multipart 只有 file，只收 16 位 PCM WAV 或 Ogg Opus。 */
    DEEPSEEK_TOOLS,

    /** OpenAI 兼容：POST /v1/audio/transcriptions，multipart file + model，各家格式白名单不同。 */
    OPENAI_TRANSCRIPTIONS,

    /** 阿里百炼：同步多模态生成接口，JSON + Base64 Data URI，响应 output.text。 */
    DASHSCOPE_AUDIO,
}

// ---- 能力声明 ----
/**
 * 服务商附加能力目录。
 *
 * 这里只放官方公开可查的地址，不含任何 API Key：
 * - [rechargeUrl]：浏览器打开的充值 / 账单页。找不到精确充值页时退到控制台账单首页，
 *   登录后在页面内点充值即可，绝不放来路不明的第三方链接。
 * - [balanceUrl]：可直接 GET 的余额接口；没有公开接口就留 null，卡片显示不支持。
 * - [webSearchApi] / [filesApi] / [asrApi] / [ttsApi]：官方文档地址，供能力开关与实现参考。
 * - [asrProtocol] / [asrModel]：非流式语音识别的协议与公开模型名；null 表示官方未提供 ASR。
 * - [ttsProtocol] / [ttsModel] / [ttsVoices]：非流式语音合成的协议、模型与公开音色；null 表示未提供 TTS。
 *
 * 匹配优先看 Base URL 域名（改过显示名也能识别），其次才看预设名称。
 */
data class ProviderCapability(
    val rechargeUrl: String? = null,
    val balanceUrl: String? = null,
    val webSearchApi: String? = null,
    val filesApi: String? = null,
    val asrApi: String? = null,
    val asrProtocol: AsrProtocol? = null,
    val asrModel: String = "",
    val asrMaxBytes: Long = 25L * 1024 * 1024,
    val asrMaxDurationMs: Long = 300_000L,
    val ttsApi: String? = null,
    val ttsProtocol: TtsProtocol? = null,
    /** 相对于 Base URL 根的路径；{voice} 表示由音色 id 替换的路径段。 */
    val ttsPath: String = "/v1/audio/speech",
    val ttsModel: String = "",
    val ttsVoices: List<TtsVoiceOption> = emptyList(),
    /** 合成接口的文本上限：DeepSeek 按计费字符，OpenAI 兼容按普通字符。 */
    val ttsMaxChars: Int = 4_096,
    val note: String = "",
)

/** 内置服务商能力目录，按 Base URL 域名匹配对应能力声明。 */
object ProviderCatalog {

    // ---- 内置服务目录 ----
    private val entries = listOf(
        ProviderCapability(
            rechargeUrl = "https://platform.deepseek.com/top_up",
            balanceUrl = "https://api.deepseek.com/user/balance",
            webSearchApi = "https://api-docs.deepseek.com/zh-cn/guides/web_search",
            filesApi = "https://api.deepseek.com/files",
            asrApi = "https://api.deepseek.com/v1/tools/asr",
            asrProtocol = AsrProtocol.DEEPSEEK_TOOLS,
            asrMaxBytes = 8L * 1024 * 1024,
            asrMaxDurationMs = 120_000L,
            ttsApi = "https://api.deepseek.com/v1/tools/tts",
            ttsProtocol = TtsProtocol.DEEPSEEK_TOOLS,
            ttsPath = "/v1/tools/tts",
            ttsVoices = listOf(
                TtsVoiceOption("stella", "海星（女声）"),
                TtsVoiceOption("tide", "暗潮（男声）"),
            ),
            ttsMaxChars = 10_000,
            note = "联网工具 deepseek_web_search / deepseek_read_url 与 JSON Output 互斥；" +
                "语音识别一次上传完整 16 位 PCM WAV，非流式，限时 0.39 元/小时；" +
                "语音合成一次提交完整文本，非流式，汉字算 2 个计费字符，限时 1.5 元/万字符。",
        ).withName("DeepSeek", "api.deepseek.com"),
        ProviderCapability(
            rechargeUrl = "https://platform.openai.com/account/billing",
            webSearchApi = "https://api.openai.com/v1/responses",
            filesApi = "https://api.openai.com/v1/files",
            asrApi = "https://api.openai.com/v1/audio/transcriptions",
            asrProtocol = AsrProtocol.OPENAI_TRANSCRIPTIONS,
            asrModel = "gpt-transcribe",
            ttsApi = "https://api.openai.com/v1/audio/speech",
            ttsProtocol = TtsProtocol.OPENAI_SPEECH,
            ttsModel = "gpt-4o-mini-tts",
            ttsVoices = listOf(
                TtsVoiceOption("alloy", "Alloy"),
                TtsVoiceOption("ash", "Ash"),
                TtsVoiceOption("coral", "Coral"),
                TtsVoiceOption("echo", "Echo"),
                TtsVoiceOption("fable", "Fable"),
                TtsVoiceOption("nova", "Nova"),
                TtsVoiceOption("onyx", "Onyx"),
                TtsVoiceOption("sage", "Sage"),
                TtsVoiceOption("shimmer", "Shimmer"),
            ),
            note = "联网搜索 / File Search 属于 Responses API 内置工具，Chat Completions 不能直接用；" +
                "转写推荐 gpt-transcribe，whisper-1 等旧模型 2027-02-26 停服；" +
                "语音合成一次最多 4096 字符，tts 系列模型将于 2027-01-06 停服。",
        ).withName("OpenAI", "api.openai.com"),
        ProviderCapability(
            rechargeUrl = "https://aistudio.google.com/apikey",
            webSearchApi = "https://ai.google.dev/gemini-api/docs/grounding",
            filesApi = "https://generativelanguage.googleapis.com/v1beta/files",
            note = "OpenAI 兼容端点不支持 google_search 工具；余额走 Cloud Billing 账户，没有公开 GET 接口。",
        ).withName("Gemini", "generativelanguage.googleapis.com"),
        ProviderCapability(
            rechargeUrl = "https://platform.kimi.com/console/account",
            balanceUrl = "https://api.moonshot.cn/v1/users/me/balance",
            webSearchApi = "https://api.moonshot.cn/v1/tools/search",
            filesApi = "https://api.moonshot.cn/v1/files",
            note = "官方搜索接口 POST /v1/tools/search、/v1/tools/search_pro、/v1/tools/fetch；官方暂不提供托管 ASR 接口。",
        ).withName("Kimi", "api.moonshot.cn"),
        ProviderCapability(
            rechargeUrl = "https://open.bigmodel.cn/finance/overview",
            balanceUrl = null,
            webSearchApi = "https://open.bigmodel.cn/api/paas/v4/web_search",
            filesApi = "https://open.bigmodel.cn/api/paas/v4/files",
            asrApi = "https://open.bigmodel.cn/api/paas/v4/audio/transcriptions",
            asrProtocol = AsrProtocol.OPENAI_TRANSCRIPTIONS,
            asrModel = "glm-asr-2512",
            asrMaxDurationMs = 30_000L,
            ttsApi = "https://open.bigmodel.cn/api/paas/v4/audio/speech",
            ttsProtocol = TtsProtocol.OPENAI_SPEECH,
            ttsPath = "/api/paas/v4/audio/speech",
            ttsModel = "glm-tts",
            ttsVoices = listOf(
                TtsVoiceOption("tongtong", "彤彤（默认）"),
                TtsVoiceOption("chuichui", "锤锤"),
                TtsVoiceOption("xiaochen", "小陈"),
                TtsVoiceOption("jam", "动动动物圈 jam"),
                TtsVoiceOption("kazi", "动动动物圈 kazi"),
                TtsVoiceOption("douji", "动动动物圈 douji"),
                TtsVoiceOption("luodo", "动动动物圈 luodo"),
            ),
            ttsMaxChars = 1_024,
            note = "联网可 POST /api/paas/v4/web_search 或传 {\"type\":\"web_search\"} 工具；" +
                "语音识别仅收 wav / mp3 且单次不超过 30 秒；语音合成支持系统音色与复刻音色，单次最多 1024 字符。",
        ).withName("智谱 GLM", "open.bigmodel.cn"),
        ProviderCapability(
            rechargeUrl = "https://usercenter2.aliyun.com/home",
            webSearchApi = "https://help.aliyun.com/zh/model-studio/web-search",
            filesApi = "https://dashscope.aliyuncs.com/compatible-mode/v1/files",
            asrApi = "https://dashscope.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation",
            asrProtocol = AsrProtocol.DASHSCOPE_AUDIO,
            asrModel = "qwen-audio-3.1-asr-flash",
            asrMaxBytes = 10L * 1024 * 1024,
            ttsApi = "https://help.aliyun.com/zh/model-studio/qwen-tts",
            ttsProtocol = TtsProtocol.DASHSCOPE_TTS,
            ttsPath = "/api/v1/services/audio/tts/SpeechSynthesizer",
            ttsModel = "qwen-audio-3.1-tts-flash",
            ttsVoices = listOf(
                TtsVoiceOption("longanhuan_v3.1", "龙安欢_v3.1（女声）"),
                TtsVoiceOption("longyan_v3.1", "龙颜_v3.1（温暖女声）"),
                TtsVoiceOption("longcheng_v3.1", "龙橙_v3.1（磁性男声）"),
                TtsVoiceOption("longze_v3.1", "龙泽_v3.1（元气男声）"),
            ),
            note = "Chat Completions 用 enable_search + search_options；语音识别走同步多模态接口，" +
                "音频以 Base64 Data URI 发送，5 分钟内直接返回 output.text；语音合成需把 Base URL " +
                "填成带业务空间 ID 的 https://<WorkspaceId>.cn-beijing.maas.aliyuncs.com/compatible-mode/v1，" +
                "支持系统音色、声音复刻与声音设计。",
        ).withName("阿里百炼 Qwen", "dashscope.aliyuncs.com", "maas.aliyuncs.com"),
        ProviderCapability(
            rechargeUrl = "https://platform.minimaxi.com/",
            asrApi = "https://api.minimax.io/v1/speech_to_text",
            asrProtocol = AsrProtocol.OPENAI_TRANSCRIPTIONS,
            asrModel = "asr-1.0",
            ttsApi = "https://api.minimax.cn/v1/t2a_v2",
            ttsProtocol = TtsProtocol.MINIMAX_T2A,
            ttsPath = "/v1/t2a_v2",
            ttsModel = "speech-2.8-hd",
            ttsVoices = listOf(
                TtsVoiceOption("female-shaonv", "少女音色"),
                TtsVoiceOption("female-tianmei", "甜美女性"),
                TtsVoiceOption("female-yujie", "御姐音色"),
                TtsVoiceOption("male-qn-qingse", "青涩青年"),
                TtsVoiceOption("male-qn-jingying", "精英青年"),
                TtsVoiceOption("junlang_nanyou", "俊朗男友"),
            ),
            ttsMaxChars = 10_000,
            note = "控制台内充值；未查到公开余额 API 与独立联网 / Files 文档地址。" +
                "语音合成支持系统音色与声音复刻，复刻后把得到的 voice_id 直接填进音色栏。",
        ).withName("MiniMax", "api.minimax.cn", "api.minimaxi.com", "api.minimax.io"),
        ProviderCapability(
            rechargeUrl = "https://cloud.siliconflow.cn/me/bills",
            asrApi = "https://api.siliconflow.cn/v1/audio/transcriptions",
            asrProtocol = AsrProtocol.OPENAI_TRANSCRIPTIONS,
            asrModel = "FunAudioLLM/SenseVoiceSmall",
            asrMaxBytes = 50L * 1024 * 1024,
            ttsApi = "https://api.siliconflow.cn/v1/audio/speech",
            ttsProtocol = TtsProtocol.OPENAI_SPEECH,
            ttsModel = "FunAudioLLM/CosyVoice2-0.5B",
            ttsVoices = listOf(
                TtsVoiceOption("FunAudioLLM/CosyVoice2-0.5B:alex", "沉稳男声 alex"),
                TtsVoiceOption("FunAudioLLM/CosyVoice2-0.5B:benjamin", "低沉男声 benjamin"),
                TtsVoiceOption("FunAudioLLM/CosyVoice2-0.5B:charles", "磁性男声 charles"),
                TtsVoiceOption("FunAudioLLM/CosyVoice2-0.5B:david", "欢快男声 david"),
                TtsVoiceOption("FunAudioLLM/CosyVoice2-0.5B:anna", "沉稳女声 anna"),
                TtsVoiceOption("FunAudioLLM/CosyVoice2-0.5B:bella", "激情女声 bella"),
                TtsVoiceOption("FunAudioLLM/CosyVoice2-0.5B:claire", "温柔女声 claire"),
                TtsVoiceOption("FunAudioLLM/CosyVoice2-0.5B:diana", "欢快女声 diana"),
            ),
            note = "账单页内充值；语音识别走 OpenAI 兼容 multipart，只公开 file 与 model 两个字段；" +
                "语音合成支持 CosyVoice2 预置与自定义克隆音色，音色标识需带模型名前缀。",
        ).withName("硅基流动", "api.siliconflow.cn"),
        ProviderCapability(
            rechargeUrl = "https://openrouter.ai/credits",
            note = "额度页可充值；余额请走控制台额度页，OpenRouter 未公开简单 GET 余额接口。",
        ).withName("OpenRouter", "openrouter.ai"),
        ProviderCapability(
            rechargeUrl = "https://console.groq.com/",
            filesApi = "https://api.groq.com/openai/v1/files",
            note = "Files API 为 OpenAI 兼容 /openai/v1/files；无公开余额查询接口。",
        ).withName("Groq", "api.groq.com"),
        ProviderCapability(
            rechargeUrl = "https://elevenlabs.io/app/subscription",
            ttsApi = "https://api.elevenlabs.io/v1/text-to-speech",
            ttsProtocol = TtsProtocol.ELEVENLABS_TTS,
            ttsPath = "/v1/text-to-speech/{voice}",
            ttsModel = "eleven_v4",
            ttsMaxChars = 5_000,
            note = "仅提供语音合成能力：用 xi-api-key 鉴权，音色 ID 从控制台音色库或声音复刻获取后填进音色栏。",
        ).withName("ElevenLabs", "api.elevenlabs.io"),
    )

    // ---- 匹配索引 ----
    /** 名称 / 域名 -> 能力，内部匹配用，不暴露可变 Map。 */
    private class Entry(
        val capability: ProviderCapability,
        val names: Set<String>,
        val hosts: Set<String>,
    )

    // 统一转小写后建档，匹配时不必关心大小写；一个能力声明可挂多个域名别名。
    /**
     * withName。
     * @param name 名称
     * @param hosts 输入参数 hosts
     */
    private fun ProviderCapability.withName(name: String, vararg hosts: String) =
        Entry(this, setOf(name.lowercase()), hosts.map { it.lowercase() }.toSet())

    // ---- 对外查询 ----
    /**
     * 找不到就返回 null：自定义服务、代理中转都不显示充值按钮。
     */
    fun find(name: String, baseUrl: String): ProviderCapability? {
        val host = baseUrl.trim().lowercase()
        return entries.firstOrNull { e -> e.hosts.any(host::contains) }
            ?.capability
            ?: entries.firstOrNull { e -> name.trim().lowercase() in e.names }?.capability
    }

    /** 供设置页 / 测试展示：已知服务商数量。 */
    val size: Int get() = entries.size

    /**
     * 按名称 / Base URL 取该服务商公开的语音合成音色，供设置页铺标签。
     * 未知服务返回空表，由页面只显示自定义一项。
     */
    fun ttsVoicesFor(name: String, baseUrl: String): List<TtsVoiceOption> =
        find(name, baseUrl)?.ttsVoices.orEmpty()
}
