package com.rabbitc.hanbao.core.ai

import com.rabbitc.hanbao.core.data.AsrProtocol
import com.rabbitc.hanbao.core.data.ProviderCatalog
import com.rabbitc.hanbao.core.data.TtsProtocol
import com.rabbitc.hanbao.core.data.TtsVoiceOption
import com.rabbitc.hanbao.core.files.FileDoc
import com.rabbitc.hanbao.core.files.FileTextExtractor
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// ---- 能力快照与脱敏视图 ----
/**
 * 一次服务商能力快照：把当前端点声明了什么与服务商目录公开了什么合成一份只读事实。
 *
 * 为什么需要桥接层：文件 / 图片识别只能由服务商完成，软件内部不做文字抽取与图片识别；
 * 但宿主、聊天页与插件都需要知道当前服务到底能不能吃文件 / 图片 / 联网工具，
 * 否则插件会凭空声称能力，用户也会在不支持的服务上白等一次失败请求。
 *
 * [filesApiUrl] 只供上传实现使用；[toJson] 是给插件看的脱敏视图，
 * 不包含 `apiKey`、`baseUrl`、Keystore 引用或任何带凭证的地址。
 */
data class ProviderCapabilitySnapshot(
    val vision: Boolean = false,
    val webSearch: Boolean = false,
    val fileParsing: Boolean = false,
    val balanceApi: Boolean = false,
    /** 当前服务是否声明非流式语音识别能力。 */
    val speechRecognition: Boolean = false,
    /** 当前服务是否声明非流式语音合成能力。 */
    val speechSynthesis: Boolean = false,
    /** 服务商 Files API 地址（公开文档地址，仅内部上传用，不进插件快照）。 */
    val filesApiUrl: String = "",
    /** 公开充值页地址；找不到公开页时为空。 */
    val rechargeUrl: String = "",
    /** 服务商能力说明（公开文档口径）。 */
    val note: String = "",
    /** 允许交给服务商解析的后缀（小写，不含点）。 */
    val fileExtensions: List<String> = emptyList(),
) {
    /** 转成插件可读的能力快照 JSON；只放布尔能力与公开说明，绝不泄露端点与密钥。 */
    fun toJson(): String = buildJsonObject {
        put("ok", true)
        put(
            "capabilities",
            buildJsonObject {
                put("vision", vision)
                put("web_search", webSearch)
                put("file_parsing", fileParsing)
                put("balance_api", balanceApi)
                put("speech_recognition", speechRecognition)
                put("speech_synthesis", speechSynthesis)
                put("files_api", filesApiUrl.isNotBlank())
            },
        )
        put("file_extensions", fileExtensions.joinToString(","))
        put("note", note.take(MAX_NOTE_CHARS))
    }.toString()

    companion object {
        /** 说明文案上限，避免服务商备注撑爆插件日志与上下文。 */
        const val MAX_NOTE_CHARS = 240

        /** 无服务 / 无能力时的安全快照（默认全关，fail-closed）。 */
        val EMPTY = ProviderCapabilitySnapshot()
    }
}

// ---- 能力推导与上传校验 ----
/**
 * 服务商能力桥接：统一 Files API 地址推导、`purpose` 选择与能力快照。
 *
 * 硬规则：
 * 1. 文件识别只走服务商 `file_id`，本类不读文件内容、不抽正文、不渲染 PDF；
 * 2. 只走 https，拒绝带用户名密码的地址；
 * 3. 已知服务商优先用 [ProviderCatalog] 的公开 Files API 地址，未知中转按 `baseUrl` 推导，
 *    推导不出来就 fail-closed，不猜接口路径；
 * 4. 中转站不限局域网，显式选中转站模式直接放行，否则由 [RelayDetector] 自动探测；
 *    文件识别仍只走 https。
 */
object ProviderCapabilityBridge {

    /** 允许交给服务商解析的后缀；其余格式明确拒绝，不悄悄当纯文本上传。 */
    val FILE_EXTENSIONS: List<String> = listOf("pdf", "docx", "xlsx", "txt", "md", "csv")

    /** 由当前端点组装能力快照：开关看端点声明，公开接口与备注看服务商目录。 */
    fun snapshot(endpoint: AiEndpointConfig): ProviderCapabilitySnapshot {
        val catalog = ProviderCatalog.find("", endpoint.baseUrl)
        // 中转站没有 Files API：即使地址是 https 也不推导文件上传路径，文件识别 fail-closed
        val filesApi = if (isRelay(endpoint)) {
            ""
        } else {
            catalog?.filesApi
                ?.takeIf { it.startsWith("https://") && '@' !in it }
                ?: runCatching { deriveFilesUrl(endpoint.baseUrl) }.getOrDefault("")
        }
        return ProviderCapabilitySnapshot(
            vision = endpoint.supportsVision,
            webSearch = endpoint.supportsWebSearch,
            fileParsing = endpoint.supportsFileParsing && filesApi.isNotBlank(),
            balanceApi = catalog?.balanceUrl != null || isRelay(endpoint),
            speechRecognition = resolveAsr(endpoint) != null,
            speechSynthesis = resolveTts(endpoint) != null,
            filesApiUrl = filesApi,
            rechargeUrl = catalog?.rechargeUrl.orEmpty(),
            note = catalog?.note.orEmpty(),
            fileExtensions = if (endpoint.supportsFileParsing && filesApi.isNotBlank()) {
                FILE_EXTENSIONS
            } else {
                emptyList()
            },
        )
    }

    /**
     * 推导 Files API 地址。
     * - 已知服务商用目录里的公开地址（如 OpenAI 的 `/v1/files`）；
     * - 自定义 / 中转服务按聊天 Base URL 推导，`.../chat/completions` 也能吃；
     * - DeepSeek 的 Files API 在根路径，`/v1` 只给 chat 用，上传要去掉。
     */
    fun filesUrl(baseUrl: String): String {
        val catalog = ProviderCatalog.find("", baseUrl)
        catalog?.filesApi?.takeIf { it.startsWith("https://") && '@' !in it }?.let { return it }
        return deriveFilesUrl(baseUrl)
    }

    // ---- 快照脱敏与上传用途 ----
    /**
     * 能力快照的二次脱敏（纵深防御）：即使调用方误把端点或密钥拼进说明，
     * 也绝不让 `sk-` / `ks:` / Bearer / data-url / 地址出现在插件可见结果里。
     */
    fun sanitizeSnapshotJson(raw: String): String {
        var text = raw
            .replace(Regex("(?i)(sk-[a-z0-9_\\-]{6,}|bearer\\s+[a-z0-9._\\-]{6,}|ks:[a-z0-9._\\-]{6,})"), "***")
            .replace(Regex("https?://[^\\s\"\\\\]+"), "***")
        if (text.length > MAX_SNAPSHOT_CHARS) text = text.take(MAX_SNAPSHOT_CHARS)
        return text
    }

    /** 插件可见能力快照的最大字符数。 */
    const val MAX_SNAPSHOT_CHARS = 1_200

    /** 纯文本 / 表格用 `user_data`，PDF / Word 用 `text_recognition`。 */
    fun purposeFor(name: String): String = when (FileTextExtractor.kindOf(name)) {
        FileDoc.Kind.PDF, FileDoc.Kind.DOCX -> "text_recognition"
        FileDoc.Kind.XLSX, FileDoc.Kind.TEXT -> "user_data"
    }

    /**
     * 上传前的 fail-closed 校验：不开文件解析或格式不支持就直接报错，
     * 绝不退回本地文字抽取。返回应当使用的 `purpose`。
     */
    fun assertFileParsing(endpoint: AiEndpointConfig, name: String): String {
        if (!endpoint.supportsFileParsing) {
            throw AiException.BadRequest("文件识别只走服务商：请先在伙伴能力页开启模型文件解析")
        }
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext !in FILE_EXTENSIONS) {
            throw AiException.BadRequest("服务商文件解析暂不支持 .$ext 格式")
        }
        if (isRelay(endpoint) || filesUrl(endpoint.baseUrl).isBlank()) {
            throw AiException.BadRequest("当前服务商未声明 Files API，无法上传文件")
        }
        return purposeFor(name)
    }

    // ---- 地址推导 ----
    /** 推导自定义端点的 Files API 地址；非法地址直接抛参数错误，不发请求。 */
    private fun deriveFilesUrl(baseUrl: String): String {
        val trimmed = baseUrl.trim().trimEnd('/')
        if (!trimmed.startsWith("https://")) {
            throw AiException.BadRequest("服务商文件解析只支持 https 地址")
        }
        val authority = runCatching {
            java.net.URI(trimmed).host.orEmpty()
        }.getOrDefault("")
        if (authority.isEmpty() || '@' in trimmed.substringAfter("://").substringBefore('/')) {
            throw AiException.BadRequest("服务商地址非法")
        }
        if (trimmed.endsWith("/files")) return trimmed
        val base = trimmed.removeSuffix("/chat/completions").trimEnd('/')
        // DeepSeek 的 Files API 在根路径：/v1 是给 chat 用的
        val root = if (authority == "api.deepseek.com" && base.endsWith("/v1")) {
            base.removeSuffix("/v1")
        } else {
            base
        }
        return "$root/files"
    }

    // ---- 语音识别能力解析 ----
    /** 一次非流式语音识别的公开端点配置；不含任何密钥。 */
    data class AsrEndpoint(
        val protocol: AsrProtocol,
        val url: String,
        val model: String,
        val maxBytes: Long,
        val maxDurationMs: Long,
    )

    /**
     * 从当前 AI 端点推导语音识别接口；未声明、非 https 或不认识的服务返回 null（fail-closed）。
     *
     * 只走能力桥接面：用户必须在伙伴能力页开启语音识别，且服务商目录明确公开 ASR 协议，
     * 才允许把录音上传给该服务商；绝不对未知中转猜测接口路径。
     */
    fun resolveAsr(endpoint: AiEndpointConfig): AsrEndpoint? {
        if (!endpoint.supportsSpeechRecognition) return null
        val base = endpoint.baseUrl.trim().trimEnd('/')
        if ('@' in base.substringAfter("://").substringBefore('/')) return null
        // 中转站（显式中转站模式，或自动检测为憨包中转站）：ASR 走 OpenAI 兼容 multipart，由 CLI 按上游协议转发；
        // 仍需在伙伴能力页明确打开语音识别开关且持有 Bearer token，不猜公网未知中转。
        val relay = relayRoot(base)?.takeIf { isRelay(endpoint) }
        if (relay != null) {
            return AsrEndpoint(
                protocol = AsrProtocol.OPENAI_TRANSCRIPTIONS,
                url = "$relay/v1/audio/transcriptions",
                model = "",
                maxBytes = 25L * 1024 * 1024,
                maxDurationMs = 300_000L,
            )
        }
        if (!base.startsWith("https://")) return null
        val catalog = ProviderCatalog.find("", base) ?: return null
        val protocol = catalog.asrProtocol ?: return null
        val url = when (protocol) {
            AsrProtocol.DEEPSEEK_TOOLS -> {
                val root = base.removeSuffix("/v1").trimEnd('/')
                if (root.endsWith("/v1/tools/asr")) root else "$root/v1/tools/asr"
            }

            AsrProtocol.OPENAI_TRANSCRIPTIONS -> {
                val root = base.removeSuffix("/chat/completions").trimEnd('/')
                if (root.endsWith("/audio/transcriptions")) root else "$root/audio/transcriptions"
            }

            AsrProtocol.DASHSCOPE_AUDIO -> {
                val root = base.removeSuffix("/compatible-mode/v1").trimEnd('/')
                if (root.endsWith("/multimodal-generation/generation")) {
                    root
                } else {
                    "$root/api/v1/services/aigc/multimodal-generation/generation"
                }
            }
        }
        if (!url.startsWith("https://")) return null
        return AsrEndpoint(
            protocol = protocol,
            url = url,
            model = catalog.asrModel,
            maxBytes = catalog.asrMaxBytes,
            maxDurationMs = catalog.asrMaxDurationMs,
        )
    }

    // ---- 语音合成能力解析 ----
    /** 一次非流式语音合成的公开端点配置；不含任何密钥。 */
    data class TtsEndpoint(
        val protocol: TtsProtocol,
        val url: String,
        val model: String,
        val voices: List<TtsVoiceOption>,
        val defaultVoice: String,
        val maxChars: Int,
    )

    /**
     * 从当前 AI 端点推导语音合成接口；未声明、非 https 或目录未公开 TTS 协议时返回 null（fail-closed）。
     *
     * 与 [resolveAsr] 同一条硬规则：用户必须在伙伴能力页开启语音合成，
     * 且服务商目录明确公开 TTS 协议，才允许把朗读文本上传给该服务商。
     */
    fun resolveTts(endpoint: AiEndpointConfig): TtsEndpoint? {
        if (!endpoint.supportsSpeechSynthesis) return null
        val base = endpoint.baseUrl.trim().trimEnd('/')
        if ('@' in base.substringAfter("://").substringBefore('/')) return null
        // 带 {WorkspaceId} 这类占位符的地址不是可用端点，绝不拿去发请求
        if ('{' in base || '}' in base) return null
        // 中转站（显式中转站模式，或自动检测为憨包中转站）：固定 OpenAI 兼容 WAV 合成接口，音色与上游模型由 CLI 配置决定。
        val relay = relayRoot(base)?.takeIf { isRelay(endpoint) }
        if (relay != null) {
            val voice = endpoint.ttsVoice.trim().takeIf { isValidTtsVoice(it) }.orEmpty()
            return TtsEndpoint(
                protocol = TtsProtocol.OPENAI_SPEECH,
                url = "$relay/v1/audio/speech",
                model = "",
                voices = emptyList(),
                defaultVoice = voice,
                maxChars = 4_096,
            )
        }
        if (!base.startsWith("https://")) return null
        val catalog = ProviderCatalog.find("", base) ?: return null
        val protocol = catalog.ttsProtocol ?: return null
        val uri = runCatching { java.net.URI(base) }.getOrNull() ?: return null
        val host = uri.host.orEmpty()
        if (host.isEmpty()) return null
        val url = when (protocol) {
            TtsProtocol.DASHSCOPE_TTS -> {
                // 百炼语音合成的地址必须带业务空间 ID，老 dashscope 域名无法推导，直接拒绝
                if (!DASHSCOPE_HOST_RE.matches(host)) return null
                "https://$host${catalog.ttsPath}"
            }

            else -> "https://$host${catalog.ttsPath}"
        }
        if (!url.startsWith("https://")) return null
        val configured = endpoint.ttsVoice.trim()
        val fallback = catalog.ttsVoices.firstOrNull()?.id.orEmpty()
        val voice = if (configured.isNotEmpty() && isValidTtsVoice(configured)) configured else fallback
        // ElevenLabs 必须指定音色 ID，没填就不发一个把占位符当音色的坏请求
        if (protocol == TtsProtocol.ELEVENLABS_TTS && voice.isEmpty()) return null
        return TtsEndpoint(
            protocol = protocol,
            url = url,
            model = catalog.ttsModel,
            voices = catalog.ttsVoices,
            defaultVoice = voice,
            maxChars = catalog.ttsMaxChars,
        )
    }

    /** 百炼业务空间专属域名，例如 abc123.cn-beijing.maas.aliyuncs.com。 */
    private val DASHSCOPE_HOST_RE =
        Regex("^[a-z0-9-]+\\.(cn-beijing|ap-southeast-1|eu-central-1)\\.maas\\.aliyuncs\\.com$")

    /** 音色 id 白名单：允许自定义克隆音色，但挡掉会改写 URL 路径的字符。 */
    private val TTS_VOICE_RE = Regex("^[A-Za-z0-9._:/() -]{1,120}$")

    /** 音色标识是否可用于请求；空串表示跟随服务商默认。 */
    fun isValidTtsVoice(value: String): Boolean =
        value.isEmpty() || TTS_VOICE_RE.matches(value)

    // ---- 中转站地址 ----
    /** 端点是否按憨包中转站处理：显式中转站模式，或自动检测命中的中转站地址。 */
    fun isRelay(endpoint: AiEndpointConfig): Boolean =
        relayRoot(endpoint.baseUrl)?.let { endpoint.relay || RelayDetector.isRelay(endpoint.baseUrl) } == true

    /**
     * 归一化中转站根地址（只保留 scheme、host 与端口）。
     *
     * 任何 http / https 地址都允许当作中转站候选，不再限定局域网私有网段或 localhost；
     * 是否真的是憨包中转站由 [RelayDetector] 探测 /relay/status 自动判定，
     * 显式选了中转站模式的服务商则直接按中转站放行、不校验地址。
     * 带用户名密码或含占位符的地址一律不认，返回 null。
     */
    fun relayRoot(baseUrl: String): String? {
        val base = baseUrl.trim().trimEnd('/')
        if (!base.startsWith("http://", ignoreCase = true) &&
            !base.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        if ('@' in base.substringAfter("://").substringBefore('/')) return null
        if ('{' in base || '}' in base) return null
        val uri = runCatching { java.net.URI(base) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase().orEmpty()
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host.orEmpty()
        if (host.isEmpty()) return null
        val portPart = uri.port.let { if (it > 0) ":$it" else "" }
        return "$scheme://$host$portPart"
    }
}
