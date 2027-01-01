package com.rabbitc.hanbao.core.voice

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException

/**
 * 阿里百炼同步语音识别：POST `/api/v1/services/aigc/multimodal-generation/generation`。
 *
 * 百炼不走 multipart，而是 JSON 里的 Base64 Data URI，并显式关闭 SSE 取一次性结果；
 * 响应在 `output.text`，5 分钟内短音频直接返回。只发送公开的 model 与音频字段，
 * 不拼接热词、说话人分离等未声明参数。
 *
 * @param apiKeyProvider 运行时读取当前服务 Key 的回调
 * @param asrUrl 由能力桥接面推导的完整地址
 * @param model 服务商公开的同步转写模型名
 * @param maxBytes Base64 之后允许的最大请求体字节数
 */
class DashScopeTranscriber(
    private val apiKeyProvider: () -> String,
    private val asrUrl: String,
    private val model: String,
    private val maxBytes: Long,
    private val client: OkHttpClient = OnlineAsrHttp.client(),
    private val json: Json = Json { ignoreUnknownKeys = true },
) : OnlineTranscriber {

    // ---- 标识与取消 ----
    override val id: String = "dashscope-asr"

    @Volatile
    private var currentCall: Call? = null

    /** 取消进行中的上传 / 识别。 */
    override fun cancel() {
        currentCall?.cancel()
        currentCall = null
    }

    // ---- 音频编码与转写请求 ----
    /** 把 16 位 PCM WAV 编成 Data URI 并同步取回转写文本。 */
    override suspend fun transcribe(wav: File): OnlineTranscriber.Result =
        withContext(Dispatchers.IO) {
            val encoded = Base64.encodeToString(wav.readBytes(), Base64.NO_WRAP)
            val dataUri = "data:audio/wav;base64,$encoded"
            if (dataUri.toByteArray().size > maxBytes) {
                throw OnlineTranscriber.TranscribeException(413, "语音太长了，请缩短后再试")
            }
            val apiKey = apiKeyProvider()
            if (apiKey.isBlank()) {
                throw OnlineTranscriber.TranscribeException(401, "语音识别密钥无效，请检查 AI 服务配置")
            }
            val payload = buildJsonObject {
                put("model", model)
                putJsonObject("input") {
                    putJsonArray("messages") {
                        add(buildJsonObject {
                            put("role", "user")
                            putJsonArray("content") {
                                add(buildJsonObject {
                                    put("type", "input_audio")
                                    putJsonObject("input_audio") { put("data", dataUri) }
                                })
                            }
                        })
                    }
                }
                putJsonObject("parameters") {
                    put("format", "wav")
                    put("sample_rate", OnlineAsrRules.WAV_SAMPLE_RATE)
                }
            }.toString()
            val request = Request.Builder()
                .url(asrUrl)
                .header("Authorization", "Bearer $apiKey")
                .header("X-DashScope-SSE", "disable")
                .post(payload.toRequestBody("application/json".toMediaType()))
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
                    json.decodeFromString<DashScopeAsrResponse>(raw)
                }.getOrElse {
                    throw OnlineTranscriber.TranscribeException(null, "识别结果解析失败")
                }
                OnlineTranscriber.Result(
                    text = VoiceMessages.cleanTranscript(parsed.output?.text.orEmpty()),
                )
            }
        }
}
