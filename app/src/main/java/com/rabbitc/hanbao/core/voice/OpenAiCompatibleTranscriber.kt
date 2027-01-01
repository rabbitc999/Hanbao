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
 * OpenAI 兼容的非流式语音转写：POST `/v1/audio/transcriptions`。
 *
 * OpenAI、硅基流动、智谱 GLM、MiniMax 都使用 multipart 的 `file` + `model` 两个字段，
 * 响应都含 `text`；各家不公开的字段（language / prompt / 时间戳）一律不传，
 * 避免把某家的私有参数发给另一家导致 400。
 *
 * @param apiKeyProvider 运行时读取当前服务 Key 的回调
 * @param asrUrl 由能力桥接面推导的完整转写地址
 * @param model 服务商公开的转写模型名
 * @param maxBytes 单次上传上限，按服务商目录取值
 */
class OpenAiCompatibleTranscriber(
    private val apiKeyProvider: () -> String,
    private val asrUrl: String,
    private val model: String,
    private val maxBytes: Long,
    private val client: OkHttpClient = OnlineAsrHttp.client(),
    private val json: Json = Json { ignoreUnknownKeys = true },
) : OnlineTranscriber {

    override val id: String = "openai-compatible-asr"

    // ---- 取消控制 ----
    @Volatile
    private var currentCall: Call? = null

    // currentCall 用 Volatile 保证跨线程可见；finally 中按引用相等清理，避免误清后来发起的新请求。
    /** 取消进行中的上传 / 识别。 */
    override fun cancel() {
        currentCall?.cancel()
        currentCall = null
    }

    // ---- 上传与转写 ----
    // 在 IO 线程读文件并同步执行请求；先校验体积与密钥再发请求，取消与网络、解析异常统一包成 TranscribeException 交给上层提示。
    /** 上传 16 位 PCM WAV 并返回转写正文。 */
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
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("model", model)
                .addFormDataPart("file", "speech.wav", bytes.toRequestBody("audio/wav".toMediaType()))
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
                    json.decodeFromString<OpenAiAsrResponse>(raw)
                }.getOrElse {
                    throw OnlineTranscriber.TranscribeException(null, "识别结果解析失败")
                }
                OnlineTranscriber.Result(text = VoiceMessages.cleanTranscript(parsed.text))
            }
        }
}
