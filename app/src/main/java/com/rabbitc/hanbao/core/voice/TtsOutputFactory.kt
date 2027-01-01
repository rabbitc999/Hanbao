package com.rabbitc.hanbao.core.voice

import android.content.Context
import com.rabbitc.hanbao.core.ai.AiEndpointConfig
import com.rabbitc.hanbao.core.ai.ProviderCapabilityBridge

/**
 * 一次在线语音合成的运行时配置。
 *
 * 由 AI 端点经过能力桥接推导而来，只含公开接口、音色与解密后的 Key；
 * 不实现日志输出，避免密钥被顺手打进 logcat。
 */
data class TtsRuntimeConfig(
    val endpoint: ProviderCapabilityBridge.TtsEndpoint,
    val apiKey: String,
)

/** 一次本地语音合成的运行时配置：角色档案里选中的 Kokoro 音色 id。 */
data class LocalTtsConfig(
    val voiceId: String,
)

/** 语音播报实现工厂：角色嘴巴选定本地时走本地合成，选定在线服务时走在线实现，否则走系统合成。 */
object TtsOutputFactory {

    /**
     * 从 AI 端点解析在线合成配置；未声明能力、缺少密钥或目录未公开接口时返回 null。
     * @param endpoint 已解密的 AI 服务端点
     */
    fun resolve(endpoint: AiEndpointConfig?): TtsRuntimeConfig? {
        if (endpoint == null || endpoint.apiKey.isBlank()) return null
        val tts = ProviderCapabilityBridge.resolveTts(endpoint) ?: return null
        return TtsRuntimeConfig(tts, endpoint.apiKey)
    }

    /**
     * 创建播报实现。
     * @param context 上下文
     * @param config 在线合成配置，null 表示不用在线合成
     * @param local 本地合成配置，非 null 时优先使用本地 Kokoro 合成
     * @param onUnavailable 不可用或失败时给用户的一句话提示
     */
    fun create(
        context: Context,
        config: TtsRuntimeConfig?,
        local: LocalTtsConfig?,
        onUnavailable: (String) -> Unit,
    ): SpeechOutput = when {
        local != null -> KokoroSpeechOutput(context, local.voiceId, onUnavailable)
        config != null -> OnlineSpeechOutput(context, config, onUnavailable)
        else -> SystemSpeechOutput(context, onUnavailable)
    }
}
