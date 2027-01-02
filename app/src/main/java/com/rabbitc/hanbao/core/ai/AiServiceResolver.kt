package com.rabbitc.hanbao.core.ai

import com.rabbitc.hanbao.core.companion.PersonaSettings
import com.rabbitc.hanbao.core.data.ProviderPresets
import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.core.data.db.CompanionEntity
import com.rabbitc.hanbao.core.security.AndroidApiKeyVault

/** 解析某个角色应使用的服务商端点（角色绑定优先，其次默认服务）。 */
class AiServiceResolver(private val db: AppDatabase) {

    private val vault = AndroidApiKeyVault()

    // ---- 角色感官选择常量 ----
    companion object {
        /** 角色耳朵 / 眼睛 / 手掌 / 嘴巴：跟随大脑（默认、和大脑移植）。 */
        const val INHERIT_BRAIN = 0L

        /** 角色耳朵 / 眼睛 / 手掌：不使用该能力；角色嘴巴：明确使用系统默认合成。 */
        const val DISABLED = -1L

        /** 角色嘴巴：使用本机 Kokoro 离线语音合成（需先到伙伴能力页下载模型）。 */
        const val LOCAL_TTS = -2L
    }

    // ---- 感官端点解析 ----
    /**
     * 按角色某个感官选择的服务商解析端点。
     *
     * 0 表示跟随大脑绑定服务，-1 表示明确不使用，>0 表示使用指定服务；
     * 指定服务不存在或密钥无效时返回 null，由调用方给出对应提示。
     */
    suspend fun resolveModality(companion: CompanionEntity, providerId: Long): AiEndpointConfig? {
        val targetId = ModalitySelection.providerId(companion.boundProviderId, providerId) ?: return null
        val provider = if (targetId == INHERIT_BRAIN) {
            db.aiProviderDao().getDefault()
        } else {
            db.aiProviderDao().getById(targetId)
        } ?: return null
        return runCatching { resolveProvider(provider, companion) }.getOrNull()
    }

    /** 角色耳朵：必须声明非流式语音识别且能力桥接面能推导出 ASR 接口。 */
    suspend fun resolveEar(companion: CompanionEntity): AiEndpointConfig? {
        val endpoint = resolveModality(companion, companion.earProviderId) ?: return null
        if (!endpoint.supportsSpeechRecognition) return null
        // 非中转站模式的服务先自动探测一次 /relay/status，命中才按中转站推导
        if (!endpoint.relay) RelayDetector.detect(endpoint)
        return endpoint.takeIf { ProviderCapabilityBridge.resolveAsr(it) != null }
    }

    /** 角色眼睛：必须声明图片理解能力。 */
    suspend fun resolveEye(companion: CompanionEntity): AiEndpointConfig? =
        resolveModality(companion, companion.eyeProviderId)
            ?.takeIf { it.supportsVision }

    /** 角色手掌：必须声明文件解析且能推导出服务商 Files API。 */
    suspend fun resolveHand(companion: CompanionEntity): AiEndpointConfig? =
        resolveModality(companion, companion.handProviderId)
            ?.takeIf {
                it.supportsFileParsing &&
                    !ProviderCapabilityBridge.isRelay(it) &&
                    runCatching { ProviderCapabilityBridge.filesUrl(it.baseUrl) }.getOrDefault("").isNotBlank()
            }

    /**
     * 角色嘴巴：解析在线语音合成端点；返回 null 表示走系统默认合成。
     *
     * 嘴巴选系统（-1）时 [ModalitySelection.providerId] 返回 null，自然落到系统合成；
     * 选默认（0）或指定服务时，只有该服务声明语音合成且能力桥接面推导出接口才走在线，
     * 否则同样回退系统合成，不让用户点了声音却一片安静。
     */
    suspend fun resolveMouth(companion: CompanionEntity): AiEndpointConfig? {
        // 本地合成不是在线端点，由聊天页按 mouthProviderId == LOCAL_TTS 单独分流
        if (companion.mouthProviderId == LOCAL_TTS) return null
        val endpoint = resolveModality(companion, companion.mouthProviderId) ?: return null
        if (!endpoint.supportsSpeechSynthesis) return null
        // 非中转站模式的服务先自动探测一次 /relay/status，命中才按中转站推导
        if (!endpoint.relay) RelayDetector.detect(endpoint)
        if (ProviderCapabilityBridge.resolveTts(endpoint) == null) return null
        // 音色是角色自己的属性，优先用角色设置里的音色；缺省回退服务商上的旧值或目录默认。
        val voice = PersonaSettings.mouthVoiceOf(companion.personalityJson)
        return if (voice.isNotEmpty()) endpoint.copy(ttsVoice = voice) else endpoint
    }

    /**
     * 按服务 id 直接解析端点（含解密后的 Key），供角色编辑页拉取中转站语音清单使用。
     * 不依赖角色实体，避免新建角色时还没有数据库记录。
     */
    suspend fun resolveByProviderId(providerId: Long): AiEndpointConfig? {
        val provider = db.aiProviderDao().getById(providerId) ?: return null
        return runCatching { resolveProvider(provider, null) }.getOrNull()
    }

    // ---- 大脑端点解析 ----
    /**
     * 解析配置。
     * @param companion 角色实体
     */
    suspend fun resolve(companion: CompanionEntity): AiEndpointConfig {
        val provider = if (companion.boundProviderId > 0) {
            db.aiProviderDao().getById(companion.boundProviderId)
        } else {
            db.aiProviderDao().getDefault()
        } ?: throw AiException.BadRequest("尚未配置伙伴能力，请先在伙伴能力页添加并设为默认")
        return resolveProvider(provider, companion)
    }

    /** 解析指定服务配置。 */
    private suspend fun resolveProvider(
        provider: com.rabbitc.hanbao.core.data.db.AiProviderEntity,
        companion: com.rabbitc.hanbao.core.data.db.CompanionEntity? = null,
    ): AiEndpointConfig {
        // 本机模型走 llama.cpp 推理，不要 API Key、不发 HTTP；
        // baseUrl 存的是模型主文件绝对路径，文件被删了直接告诉用户去哪重新下。
        if (provider.protocol == com.rabbitc.hanbao.core.local.LocalLlmProtocol.PROTOCOL) {
            val path = provider.baseUrl
            if (path.isBlank() || !java.io.File(path).isFile) {
                throw AiException.BadRequest("本机模型文件不存在，请到伙伴能力页重新下载或切换档位")
            }
            val props = AiPropertyOverride.resolve(
                temperature = companion?.aiTemperature ?: AiPropertyOverride.DEFAULT_TEMPERATURE,
                thinkingMode = companion?.aiThinkingMode ?: 0,
            )
            return AiEndpointConfig(
                baseUrl = "",
                model = provider.model,
                temperature = props.temperature,
                maxOutputTokens = provider.maxOutputTokens,
                apiKey = "",
                thinkingMode = props.thinkingMode,
                localModelPath = path,
            )
        }
        val key = if (provider.apiKeyRef.isNotBlank()) vault.decrypt(provider.apiKeyRef).orEmpty() else ""
        if (key.isBlank()) throw AiException.Auth("API Key 未配置或解密失败，请在伙伴能力页重新填写")
        // 温度与深度思考是角色自己的单一属性；伙伴能力不再单独配置这两项
        val props = AiPropertyOverride.resolve(
            temperature = companion?.aiTemperature ?: AiPropertyOverride.DEFAULT_TEMPERATURE,
            thinkingMode = companion?.aiThinkingMode ?: 0,
        )
        return AiEndpointConfig(
            baseUrl = provider.baseUrl,
            model = provider.model,
            temperature = props.temperature,
            maxOutputTokens = provider.maxOutputTokens,
            apiKey = key,
            thinkingMode = props.thinkingMode,
            supportsVision = provider.supportsVision,
            supportsWebSearch = provider.supportsWebSearch,
            supportsFileParsing = provider.supportsFileParsing,
            supportsSpeechRecognition = provider.supportsSpeechRecognition,
            supportsSpeechSynthesis = provider.supportsSpeechSynthesis,
            ttsVoice = provider.ttsVoice,
            relay = provider.protocol == ProviderPresets.RELAY_PROTOCOL,
        )
    }
}

/**
 * 角色感官能力（耳朵 / 眼睛 / 手掌 / 嘴巴）的服务选择纯计算，便于单测。
 *
 * 返回 null 表示明确不使用；返回 0 表示跟随默认伙伴能力（角色未单独绑定大脑时），
 * 返回正数表示要使用指定 id 的伙伴能力。
 */
object ModalitySelection {
    // ---- 选择计算 ----
    /** 按角色大脑绑定与某感官的取值，算出真正应查询的服务 id。 */
    fun providerId(boundProviderId: Long, modalityProviderId: Long): Long? =
        when (modalityProviderId) {
            AiServiceResolver.DISABLED, AiServiceResolver.LOCAL_TTS -> null
            AiServiceResolver.INHERIT_BRAIN -> boundProviderId
            else -> modalityProviderId
        }
}

/**
 * 眼睛 / 手掌在角色编辑页的开关与存储值互转。
 *
 * 眼睛和手掌始终跟随大脑服务：开关打开写 0（与大脑一致），关闭写 -1（不使用）。
 * 历史数据里指向其他模型厂商的 id 仍按开启显示，保存时归一成 0，
 * 因为跨厂商的 file_id 与图片 data-url 无法互通，指定别家服务并不会真正生效。
 */
object ModalityToggle {
    // ---- 开关与存储值互转 ----
    /** 开关是否打开；只有明确置为 -1 才算关闭，历史指定服务视为打开。 */
    fun isEnabled(providerId: Long): Boolean = providerId != AiServiceResolver.DISABLED

    /** 开关状态写回 ProviderId 字段：开 = 与大脑一致，关 = 不使用。 */
    fun providerId(enabled: Boolean): Long =
        if (enabled) AiServiceResolver.INHERIT_BRAIN else AiServiceResolver.DISABLED
}

/** 角色单一 AI 属性的归一化，便于单测；不再有服务级温度 / 深度思考可跟随。 */
object AiPropertyOverride {
    // ---- 角色 AI 属性归一化 ----
    /** 角色感情温度默认值，与界面滑杆初始值一致。 */
    const val DEFAULT_TEMPERATURE = 0.8

    /** 归一化后的角色 AI 属性：感情温度与深度思考档位。 */
    data class Result(
        val temperature: Double,
        val thinkingMode: Int,
    )

    /**
     * 把角色属性归一化到请求口径：
     * 历史 -1（跟随服务）归位为默认温度 0.8 / 深度思考关；
     * 历史 1（显式关闭思考）收敛成 0（不向不支持 thinking 字段的服务发禁用指令）。
     */
    @JvmStatic
    fun resolve(temperature: Double, thinkingMode: Int): Result = Result(
        temperature = (if (temperature >= 0) temperature else DEFAULT_TEMPERATURE)
            .coerceIn(0.0, OpenAiCompatibleClient.MAX_TEMPERATURE),
        thinkingMode = if (thinkingMode == 2) 2 else 0,
    )
}
