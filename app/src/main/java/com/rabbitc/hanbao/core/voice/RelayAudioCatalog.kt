package com.rabbitc.hanbao.core.voice

import com.rabbitc.hanbao.core.ai.AiEndpointConfig
import com.rabbitc.hanbao.core.ai.ProviderCapabilityBridge
import com.rabbitc.hanbao.core.ai.RelayDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

// ---- 数据模型 ----
/** 中转站提供的单个可选音色；sid 仅本机 Kokoro 音色使用。 */
data class RelayVoiceOption(
    val id: String,
    val label: String,
    val sid: Int? = null,
)

/** 中转站语音模型与音色清单；只含脱敏后的模型名与公开音色，不含路径与密钥。 */
data class RelayAudioModels(
    val asrModel: String = "",
    val asrReady: Boolean = false,
    val ttsModel: String = "",
    val ttsFormat: String = "",
    val ttsReady: Boolean = false,
    val ttsVoices: List<RelayVoiceOption> = emptyList(),
)

/**
 * 中转站的语音模型与音色清单客户端。
 *
 * 支持任意 http / https 地址：显式中转站模式的服务直接请求，
 * 其它服务需先被 [RelayDetector] 自动检测为中转站；复用端点里的 Bearer token，
 * 失败一律返回 null（fail-closed），不把地址或密钥拼进日志；角色音色芯片据此自动铺开。
 */
object RelayAudioCatalog {

    private const val MODELS_PATH = "/relay/audio/models"
    private val json = Json { ignoreUnknownKeys = true }
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    // ---- 拉取与解析 ----
    /**
     * 拉取中转站语音清单；未确认是中转站、缺 token 或请求失败都返回 null。
     * @param endpoint 已解密的伙伴能力端点
     */
    suspend fun fetch(endpoint: AiEndpointConfig): RelayAudioModels? = withContext(Dispatchers.IO) {
        if (!endpoint.relay && !RelayDetector.isRelay(endpoint.baseUrl)) return@withContext null
        val root = ProviderCapabilityBridge.relayRoot(endpoint.baseUrl) ?: return@withContext null
        if (endpoint.apiKey.isBlank()) return@withContext null
        val request = Request.Builder()
            .url("$root$MODELS_PATH")
            .header("Authorization", "Bearer ${endpoint.apiKey}")
            .get()
            .build()
        val raw = runCatching {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string()
            }
        }.getOrNull() ?: return@withContext null
        // 清单能解析出 data 段就说明对方是中转站，顺手登记检测结果
        parse(raw)?.also { RelayDetector.markDetected(endpoint.baseUrl) }
    }

    /** 纯解析：把中转站清单 JSON 转成可铺芯片的音色列表，字段缺失时安全降级。 */
    fun parse(raw: String): RelayAudioModels? = runCatching {
        val root = json.parseToJsonElement(raw).jsonObject["data"]?.jsonObject ?: return null
        val asr = root["asr"]?.jsonObject
        val tts = root["tts"]?.jsonObject
        RelayAudioModels(
            asrModel = asr?.stringOrEmpty("model").orEmpty(),
            asrReady = asr?.boolOrFalse("ready") == true,
            ttsModel = tts?.stringOrEmpty("model").orEmpty(),
            ttsFormat = tts?.stringOrEmpty("format").orEmpty(),
            ttsReady = tts?.boolOrFalse("ready") == true,
            ttsVoices = tts?.get("voices")?.jsonArray?.mapNotNull { element ->
                val obj = element.jsonObject
                val id = obj.stringOrEmpty("id")
                if (id.isEmpty()) {
                    null
                } else {
                    RelayVoiceOption(
                        id = id,
                        label = obj.stringOrEmpty("label").ifEmpty { id },
                        sid = obj["sid"]?.jsonPrimitive?.intOrNull,
                    )
                }
            }.orEmpty(),
        )
    }.getOrNull()

    /** 读取字符串字段，类型不符时返回空串。 */
    private fun JsonObject.stringOrEmpty(key: String): String =
        this[key]?.jsonPrimitive?.contentOrNull.orEmpty()

    /** 读取布尔字段，类型不符时返回 false。 */
    private fun JsonObject.boolOrFalse(key: String): Boolean =
        this[key]?.jsonPrimitive?.booleanOrNull == true
}
