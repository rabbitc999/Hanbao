package com.rabbitc.hanbao.core.voice

import com.rabbitc.hanbao.core.ai.AiEndpointConfig
import com.rabbitc.hanbao.core.ai.ProviderCapabilityBridge
import com.rabbitc.hanbao.core.data.AsrProtocol
import okhttp3.OkHttpClient

/**
 * 在线语音识别客户端工厂。
 *
 * 唯一入口是 [ProviderCapabilityBridge.resolveAsr]：只有 AI 服务页开启语音识别、
 * 服务商目录公开了 ASR 协议且端点为合法 https 时，才创建对应实现；
 * 其余情况返回 null，由聊天页降级系统识别。Key 从 [AiEndpointConfig.apiKey] 运行时注入，
 * 不进任何静态字段、日志或构造参数记录。
 */
object OnlineAsrClient {

    /**
     * 按当前 AI 服务配置创建非流式转写器。
     *
     * @param endpoint 已解析的当前角色 AI 服务端点（含 Keystore 解密出的 Key）
     * @param client 可选 OkHttpClient，单测可注入 MockWebServer 客户端
     * @return 支持则返回实现，否则 null
     */
    fun create(
        endpoint: AiEndpointConfig,
        client: OkHttpClient? = null,
    ): OnlineTranscriber? {
        val asr = ProviderCapabilityBridge.resolveAsr(endpoint) ?: return null
        val key = { endpoint.apiKey }
        return when (asr.protocol) {
            AsrProtocol.DEEPSEEK_TOOLS -> DeepSeekTranscriber(
                apiKeyProvider = key,
                asrUrl = asr.url,
                maxBytes = asr.maxBytes,
                client = client ?: OnlineAsrHttp.client(),
            )

            AsrProtocol.OPENAI_TRANSCRIPTIONS -> OpenAiCompatibleTranscriber(
                apiKeyProvider = key,
                asrUrl = asr.url,
                model = asr.model,
                maxBytes = asr.maxBytes,
                client = client ?: OnlineAsrHttp.client(),
            )

            AsrProtocol.DASHSCOPE_AUDIO -> DashScopeTranscriber(
                apiKeyProvider = key,
                asrUrl = asr.url,
                model = asr.model,
                maxBytes = asr.maxBytes,
                client = client ?: OnlineAsrHttp.client(),
            )
        }
    }
}
