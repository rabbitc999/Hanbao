package com.rabbitc.hanbao.core.data

/**
 * 在线语音合成的协议族。
 *
 * 语音合成与语音识别一样走能力目录：目录只声明协议族、公开接口与音色，
 * 具体 JSON 请求与音频校验放在 core/voice 下对应实现，避免把某一家私有字段透传给别家。
 * 目录里没有声明 TTS 的服务一律不可播报，绝不猜接口路径。
 */
enum class TtsProtocol {
    /** DeepSeek：POST /v1/tools/tts，JSON text + voice_id + format，整段返回 audio/wav。 */
    DEEPSEEK_TOOLS,

    /** OpenAI 兼容：POST /v1/audio/speech，JSON input + model + voice + response_format，直接返回音频二进制。 */
    OPENAI_SPEECH,

    /** MiniMax：POST /v1/t2a_v2，JSON 返回 data.audio 十六进制字符串，解码后是 MP3。 */
    MINIMAX_T2A,

    /** 阿里百炼 Qwen-Audio-TTS：POST /api/v1/services/audio/tts/SpeechSynthesizer，返回 output.audio.url 再下载。 */
    DASHSCOPE_TTS,

    /** ElevenLabs：POST /v1/text-to-speech/{voice_id}，xi-api-key 鉴权，返回 MP3。 */
    ELEVENLABS_TTS,
}

/** 一次语音合成的公开音色选项：标识与展示名。 */
data class TtsVoiceOption(
    val id: String,
    val label: String,
)
