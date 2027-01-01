package com.rabbitc.hanbao.core.voice

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 在线语音转写服务的统一契约。
 *
 * 当前只接 DeepSeek 的非流式接口：一次上传完整音频、返回完整文本，
 * 没有 partial 回调，也不在客户端保存音频到第三方以外的任何位置。
 * 换服务商只需新增一个实现，聊天页只依赖 [Result] 与 [TranscribeException]。
 */
interface OnlineTranscriber {

    /** 服务商标识，用于设置与错误归类。 */
    val id: String

    /**
     * 把已转成 16 位 PCM WAV 的音频一次转写成文字。
     *
     * @param wav 符合服务商要求的 WAV 文件，调用方负责限制体积与时长
     * @return 转写正文与服务端返回的时长、追踪 ID
     */
    suspend fun transcribe(wav: File): Result

    /** 取消进行中的请求，避免用户放弃录音后仍产生计费。 */
    fun cancel()

    /** 转写成功结果。 */
    data class Result(
        val text: String,
        val durationMs: Long = 0L,
        val requestId: String = "",
    )

    /** 可展示给用户的转写失败，携带 HTTP 状态码便于区分限流、鉴权与格式错误。 */
    class TranscribeException(val status: Int?, message: String) : Exception(message)
}

/** DeepSeek 非流式 ASR 响应体：只取业务字段，未知字段一律忽略。 */
@Serializable
data class DeepSeekAsrResponse(
    val text: String = "",
    @SerialName("duration_ms") val durationMs: Long = 0L,
    @SerialName("request_id") val requestId: String = "",
)

/** OpenAI 兼容 / 硅基 / 智谱 / MiniMax 转写响应：只取 text，未知字段忽略。 */
@Serializable
data class OpenAiAsrResponse(val text: String = "")

/** 阿里百炼同步多模态响应：只取 output.text，未知字段忽略。 */
@Serializable
data class DashScopeAsrResponse(val output: DashScopeAsrOutput? = null) {
    /** 阿里百炼响应的 output 对象，取其中的 text 字段。 */
    @Serializable
    data class DashScopeAsrOutput(val text: String = "")
}

/** 在线转写的公共口径：上传 WAV 格式、体积上限与错误提示。 */
object OnlineAsrRules {

    // ---- 上传限制 ----
    /** DeepSeek ASR 单次上传硬上限 8 MiB；其他服务商上限从能力目录读取。 */
    const val MAX_WAV_BYTES = 8L * 1024 * 1024

    /** 转成上传 WAV 的目标采样率：60 秒约 1.92 MB，稳在 8 MiB 内。 */
    const val WAV_SAMPLE_RATE = 16_000

    /** 只把 HTTP 状态翻译成给用户看的一句话，不暴露错误码与技术词。 */
    fun describeHttpError(status: Int): String = when (status) {
        400 -> "音频格式不支持，请重试"
        401, 403 -> "语音识别密钥无效，请检查 AI 服务配置"
        404 -> "当前 AI 服务没有开通语音识别接口"
        408 -> "上传超时，请检查网络"
        413 -> "语音太长了，请缩短后再试"
        429 -> "识别服务正忙，稍后再试"
        503, 504 -> "识别服务暂时不可用，请稍后重试"
        else -> "语音识别失败，请稍后重试"
    }
}

/** 非流式语音识别共用的 OkHttp 客户端：允许 8 MiB 弱网上传与 60 秒服务识别。 */
object OnlineAsrHttp {
    /** 创建默认客户端；单测可另传 MockWebServer 对应客户端。 */
    fun client(): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()
}
