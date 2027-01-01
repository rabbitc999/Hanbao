package com.rabbitc.hanbao.core.voice

import com.rabbitc.hanbao.core.data.TtsProtocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * 各服务商非流式语音合成的协议编解码纯计算。
 *
 * 拆出来是为了让请求体、文本裁剪、响应解析都能在 JVM 单测里验证，
 * 同时把协议差异集中在一处：新增服务商只需在 [TtsProtocol]、目录与本文件各加一支。
 */
object TtsProtocolCodec {

    private val json = Json { ignoreUnknownKeys = true }

    /** 在线合成返回的结果：要么是现成音频，要么是百炼给出的临时音频地址。 */
    sealed class AudioPayload {
        /** 服务商直接返回的音频字节及文件扩展名。 */
        data class Bytes(val data: ByteArray, val extension: String) : AudioPayload()
        /** 服务商返回的临时音频地址，需再下载。 */
        data class RemoteUrl(val url: String) : AudioPayload()
    }

    // ---- 请求构造 ----
    /**
     * 按协议构造完整请求地址；ElevenLabs 的音色写在路径里，其余服务商音色在请求体中。
     * @param config 运行时配置
     */
    fun buildUrl(config: TtsRuntimeConfig): String {
        val endpoint = config.endpoint
        if (endpoint.protocol == TtsProtocol.ELEVENLABS_TTS) {
            val base = endpoint.url.replace("{voice}", endpoint.defaultVoice)
            return "$base?output_format=mp3_44100_128"
        }
        return endpoint.url
    }

    /** 鉴权头名字：ElevenLabs 用 xi-api-key，其余服务商用 Bearer。 */
    fun authHeaderName(config: TtsRuntimeConfig): String =
        if (config.endpoint.protocol == TtsProtocol.ELEVENLABS_TTS) "xi-api-key" else "Authorization"

    /** 鉴权头值。 */
    fun authHeaderValue(config: TtsRuntimeConfig): String =
        if (config.endpoint.protocol == TtsProtocol.ELEVENLABS_TTS) {
            config.apiKey
        } else {
            "Bearer ${config.apiKey}"
        }

    /** 缓存音频文件的后缀；直接播放 WAV 或 MP3，不依赖文件名骗过解码器。 */
    fun audioExtension(config: TtsRuntimeConfig): String = when (config.endpoint.protocol) {
        TtsProtocol.DEEPSEEK_TOOLS, TtsProtocol.OPENAI_SPEECH, TtsProtocol.DASHSCOPE_TTS -> "wav"
        TtsProtocol.MINIMAX_T2A, TtsProtocol.ELEVENLABS_TTS -> "mp3"
    }

    /**
     * 按服务商口径裁剪文本长度。
     *
     * DeepSeek 按计费字符计算（汉字算 2 个），其余按字符数；
     * 截断时尽量停在标点或空格处，避免把词从中间劈开后念得发怪。
     */
    fun trimText(config: TtsRuntimeConfig, raw: String): String {
        val limit = config.endpoint.maxChars.coerceAtLeast(1)
        val source = raw.trim()
        if (config.endpoint.protocol == TtsProtocol.DEEPSEEK_TOOLS) {
            var billed = 0
            val sb = StringBuilder()
            for (ch in source) {
                val cost = if (ch.code > 0x7F) 2 else 1
                if (billed + cost > limit) break
                sb.append(ch)
                billed += cost
            }
            return trimAtBoundary(sb.toString())
        }
        return trimAtBoundary(source.take(limit))
    }

    /** 在末尾最后一个句读 / 空格处收尾，找不到就保持原样。 */
    private fun trimAtBoundary(text: String): String {
        if (text.length < 24) return text
        val cut = text.takeLast(24).indexOfLast { it in "，。！？；、,.!?; \n" }
        return if (cut >= 0) text.dropLast(24 - cut - 1).trim() else text
    }

    /**
     * 构造 JSON 请求体；每家只发送自己公开的字段，不把私有参数漏给别家。
     * @param config 运行时配置
     * @param text 已裁剪的待朗读文本
     */
    fun buildPayload(config: TtsRuntimeConfig, text: String): String {
        val endpoint = config.endpoint
        return when (endpoint.protocol) {
            TtsProtocol.DEEPSEEK_TOOLS -> buildJsonObject {
                put("text", text)
                put("voice_id", endpoint.defaultVoice)
                put("format", "wav")
                put("filter_markdown", true)
            }.toString()

            TtsProtocol.OPENAI_SPEECH -> buildJsonObject {
                if (endpoint.model.isNotBlank()) put("model", endpoint.model)
                put("input", text)
                if (endpoint.defaultVoice.isNotBlank()) put("voice", endpoint.defaultVoice)
                put("response_format", "wav")
            }.toString()

            TtsProtocol.MINIMAX_T2A -> buildJsonObject {
                if (endpoint.model.isNotBlank()) put("model", endpoint.model)
                put("text", text)
                put("stream", false)
                put("output_format", "hex")
                put("voice_setting", buildJsonObject {
                    put("voice_id", endpoint.defaultVoice)
                })
                put("audio_setting", buildJsonObject {
                    put("format", "mp3")
                    put("sample_rate", 32000)
                    put("bitrate", 128000)
                    put("channel", 1)
                })
            }.toString()

            TtsProtocol.DASHSCOPE_TTS -> buildJsonObject {
                if (endpoint.model.isNotBlank()) put("model", endpoint.model)
                put("input", buildJsonObject {
                    put("text", text)
                    put("voice", endpoint.defaultVoice)
                    put("format", "wav")
                    put("sample_rate", 24000)
                })
            }.toString()

            TtsProtocol.ELEVENLABS_TTS -> buildJsonObject {
                put("text", text)
                if (endpoint.model.isNotBlank()) put("model_id", endpoint.model)
            }.toString()
        }
    }

    // ---- 响应解析 ----
    /**
     * 从响应体取出可播放的音频；结果不对时返回失败原因而不是把错误页存成音频。
     * @param protocol 协议族
     * @param raw 响应字节
     */
    fun extractAudio(protocol: TtsProtocol, raw: ByteArray): Result<AudioPayload> {
        if (raw.isEmpty()) return Result.failure(TtsFailure("语音合成结果为空，请重试"))
        return when (protocol) {
            TtsProtocol.DEEPSEEK_TOOLS, TtsProtocol.OPENAI_SPEECH -> {
                if (!isWav(raw)) {
                    Result.failure(TtsFailure("语音合成结果不完整，请重试"))
                } else {
                    Result.success(AudioPayload.Bytes(raw, "wav"))
                }
            }

            TtsProtocol.ELEVENLABS_TTS -> {
                if (!isMp3(raw)) {
                    Result.failure(TtsFailure("语音合成结果不完整，请重试"))
                } else {
                    Result.success(AudioPayload.Bytes(raw, "mp3"))
                }
            }

            TtsProtocol.MINIMAX_T2A -> runCatching {
                val root = json.parseToJsonElement(raw.decodeToString()).jsonObject
                val status = root["base_resp"]?.jsonObject?.get("status_code")?.jsonPrimitive?.longOrNull
                if (status != null && status != 0L) {
                    throw TtsFailure("语音合成失败，请稍后重试")
                }
                val hex = root["data"]?.jsonObject?.get("audio")?.jsonPrimitive?.content.orEmpty()
                val bytes = decodeHex(hex) ?: throw TtsFailure("语音合成结果损坏，请重试")
                if (!isMp3(bytes)) throw TtsFailure("语音合成结果不完整，请重试")
                AudioPayload.Bytes(bytes, "mp3")
            }

            TtsProtocol.DASHSCOPE_TTS -> runCatching {
                val root = json.parseToJsonElement(raw.decodeToString()).jsonObject
                val url = root["output"]?.jsonObject?.get("audio")?.jsonObject?.get("url")
                    ?.jsonPrimitive?.content.orEmpty()
                if (!url.startsWith("https://") || '@' in url.substringAfter("://").substringBefore('/')) {
                    throw TtsFailure("语音合成结果无效，请重试")
                }
                AudioPayload.RemoteUrl(url)
            }
        }
    }

    /** 判断响应是否为最小合法的 RIFF/WAVE 头，防止把错误文本存成音频。 */
    fun isWav(bytes: ByteArray): Boolean =
        bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'A'.code.toByte() &&
            bytes[10] == 'V'.code.toByte() && bytes[11] == 'E'.code.toByte()

    /** 判断响应是否为常见 MP3 头（ID3 标签或 MPEG 帧同步）。 */
    fun isMp3(bytes: ByteArray): Boolean =
        bytes.size >= 4 && (
            (bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()) ||
                (bytes[0] == 0xFF.toByte() && (bytes[1].toInt() and 0xE0) == 0xE0)
            )

    /** 十六进制字符串解码；MiniMax 非流式接口默认用 hex 返回音频。 */
    fun decodeHex(raw: String): ByteArray? {
        if (raw.isEmpty() || raw.length % 2 != 0) return null
        val out = ByteArray(raw.length / 2)
        for (i in out.indices) {
            val hi = hexDigit(raw[i * 2]) ?: return null
            val lo = hexDigit(raw[i * 2 + 1]) ?: return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /** 单个十六进制字符转数值，非法字符返回 null。 */
    private fun hexDigit(ch: Char): Int? = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> null
    }

    /** 只给用户看一句话，不把 HTTP 码或技术词摆到聊天页。 */
    fun describeHttpError(status: Int): String = when (status) {
        400 -> "这段话暂时无法朗读，换个说法试试"
        401, 403 -> "语音合成密钥无效，请检查 AI 服务配置"
        404 -> "当前 AI 服务没有开通语音合成接口"
        413 -> "朗读内容太长了，请缩短后再试"
        429 -> "语音服务正忙，稍后再试"
        503, 504 -> "语音服务暂时不可用，请稍后重试"
        else -> "语音合成失败，请稍后重试"
    }

    /** 协议层失败：只带给用户看的一句话，不泄露端点与密钥。 */
    class TtsFailure(message: String) : Exception(message)
}
