package com.rabbitc.hanbao.core.voice

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException

/**
 * DeepSeek 非流式在线语音识别：POST `/v1/tools/asr`。
 *
 * 只接收 16 位 PCM WAV 或 Ogg Opus，一次上传完整音频、返回完整转写文本；
 * 鉴权复用用户在 AI 服务页配置的 DeepSeek Key（由 Keystore 托管解密），
 * Key 只进入运行时 Authorization 头，绝不写日志、源码或备份。
 *
 * @param apiKeyProvider 运行时读取 Key 的回调；返回空串时直接报鉴权失败
 * @param asrUrl 由 [com.rabbitc.hanbao.core.ai.ProviderCapabilityBridge] 推导的完整 ASR 地址
 * @param maxBytes 单次上传体积上限，DeepSeek 官方为 8 MiB
 * @param client 外部可注入 OkHttpClient，便于单测用 MockWebServer 替换
 */
class DeepSeekTranscriber(
    private val apiKeyProvider: () -> String,
    private val asrUrl: String,
    private val maxBytes: Long = OnlineAsrRules.MAX_WAV_BYTES,
    private val client: OkHttpClient = OnlineAsrHttp.client(),
    private val json: Json = Json { ignoreUnknownKeys = true },
) : OnlineTranscriber {

    override val id: String = "deepseek-asr"

    // ---- 请求与取消 ----
    @Volatile
    private var currentCall: Call? = null

    /** 取消进行中的上传 / 识别，避免用户放弃后仍计费。 */
    override fun cancel() {
        currentCall?.cancel()
        currentCall = null
    }

    /**
     * 上传 16 位 PCM WAV 并取回完整转写文本。
     *
     * @param wav 已由 [WavConverter] 转成 16 kHz / 16 bit / 单声道的 WAV
     * @return 清洗后的转写正文与服务端字段
     */
    override suspend fun transcribe(wav: File): OnlineTranscriber.Result =
        withContext(Dispatchers.IO) {
            val bytes = wav.readBytes()
            if (bytes.size > maxBytes) {
                throw OnlineTranscriber.TranscribeException(413, "语音太长了，请缩短后再试")
            }
            val apiKey = apiKeyProvider()
            if (apiKey.isBlank()) {
                throw OnlineTranscriber.TranscribeException(401, "语音识别密钥无效，请检查 AI 服务配置")
            }
            val fileBody = bytes.toRequestBody("audio/wav".toMediaType())
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", "speech.wav", fileBody)
                .build()
            val request = Request.Builder()
                .url(asrUrl)
                .header("Authorization", "Bearer $apiKey")
                .post(body)
                .build()

            val call = client.newCall(request)
            currentCall = call
            val response = try {
                call.execute()
            } catch (e: IOException) {
                if (call.isCanceled()) {
                    throw OnlineTranscriber.TranscribeException(null, "已取消语音识别")
                }
                throw OnlineTranscriber.TranscribeException(null, "网络不稳定，语音转文字暂时不可用")
            } finally {
                if (currentCall === call) currentCall = null
            }

            response.use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw OnlineTranscriber.TranscribeException(
                        resp.code,
                        OnlineAsrRules.describeHttpError(resp.code),
                    )
                }
                val parsed = runCatching {
                    json.decodeFromString<DeepSeekAsrResponse>(raw)
                }.getOrElse {
                    throw OnlineTranscriber.TranscribeException(null, "识别结果解析失败")
                }
                OnlineTranscriber.Result(
                    text = VoiceMessages.cleanTranscript(parsed.text),
                    durationMs = parsed.durationMs,
                    requestId = parsed.requestId,
                )
            }
        }
}
