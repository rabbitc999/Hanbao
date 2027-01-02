package com.rabbitc.hanbao.core.ai

import com.rabbitc.hanbao.core.data.ProviderCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 憨包中转站自动检测。
 *
 * 任何 http / https 地址只要满足 [ProviderCapabilityBridge.relayRoot] 的格式要求都按「可能是中转站」处理，
 * 不再限定局域网私有网段或 localhost；真正判定靠带 Bearer token 探测 `GET {root}/relay/status`，
 * 返回 200 且响应为 `data.ok = true` 加 `llm` / `asr` / `tts` 三段对象的形状才认定为中转站。
 *
 * 结果按根地址缓存在进程内：命中的中转站常驻缓存，未命中的负结果按 token 与短 TTL 缓存，
 * 避免每条消息都多打一次探测请求；[detect] 传 force 可强制重新探测。
 */
object RelayDetector {

    private const val STATUS_PATH = "/relay/status"

    /** 未命中负结果的缓存时长：中转站可能后启动，短时间内允许重新探测。 */
    private const val NEGATIVE_TTL_MS = 60_000L

    private val json = Json { ignoreUnknownKeys = true }
    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    /** 一条检测结果：命中的中转站不过期，未命中的按 token 指纹与时间失效。 */
    private data class Entry(val detected: Boolean, val tokenHash: Int, val expiresAt: Long)

    private val cache = ConcurrentHashMap<String, Entry>()

    // ---- 缓存查询 ----
    /** 归一化根地址是否已被检测为憨包中转站；只查缓存，不发请求。 */
    fun isRelay(baseUrl: String): Boolean {
        val root = ProviderCapabilityBridge.relayRoot(baseUrl) ?: return false
        return cache[root]?.detected == true
    }

    // ---- 自动探测 ----
    /**
     * 检测端点是否为憨包中转站；同一根地址与 token 的负结果在 TTL 内直接复用缓存。
     *
     * @param endpoint 已解密的端点（需要 apiKey 作 Bearer token）
     * @param force 忽略缓存重新探测
     * @return 是中转站返回 true
     */
    suspend fun detect(endpoint: AiEndpointConfig, force: Boolean = false): Boolean =
        withContext(Dispatchers.IO) {
            val root = ProviderCapabilityBridge.relayRoot(endpoint.baseUrl) ?: return@withContext false
            val tokenHash = endpoint.apiKey.hashCode()
            val cached = cache[root]
            if (!force && cached != null) {
                if (cached.detected) return@withContext true
                if (cached.tokenHash == tokenHash && System.currentTimeMillis() < cached.expiresAt) {
                    return@withContext false
                }
            }
            // 没有 token 不探测：状态接口要求 Bearer，错误 token 只会拿到 401
            if (endpoint.apiKey.isBlank()) return@withContext false
            // 官方服务商目录里的地址不走中转，避免拿正式 key 去打无关路径
            if (ProviderCatalog.find("", endpoint.baseUrl) != null) {
                cache[root] = Entry(false, tokenHash, System.currentTimeMillis() + NEGATIVE_TTL_MS)
                return@withContext false
            }
            val detected = probe(root, endpoint.apiKey)
            val expiresAt = if (detected) {
                Long.MAX_VALUE
            } else {
                System.currentTimeMillis() + NEGATIVE_TTL_MS
            }
            cache[root] = Entry(detected, tokenHash, expiresAt)
            detected
        }

    /** 发一次 `/relay/status` 探测；网络异常、非 2xx 或形状不符一律按否处理。 */
    private fun probe(root: String, apiKey: String): Boolean {
        val request = Request.Builder()
            .url("$root$STATUS_PATH")
            .header("Authorization", "Bearer $apiKey")
            .get()
            .build()
        val raw = runCatching {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string()
            }
        }.getOrNull() ?: return false
        return isRelayStatus(raw)
    }

    /** 纯解析：`/relay/status` 的响应形状是否为憨包中转站状态。 */
    fun isRelayStatus(raw: String): Boolean = runCatching {
        val data = json.parseToJsonElement(raw).jsonObject["data"]?.jsonObject ?: return false
        data["ok"]?.jsonPrimitive?.booleanOrNull == true &&
            data["llm"]?.jsonObject != null &&
            data["asr"]?.jsonObject != null &&
            data["tts"]?.jsonObject != null
    }.getOrDefault(false)

    // ---- 外部登记与单测 ----
    /** 登记一个已确认的中转站根地址（例如音色清单接口已成功返回）。 */
    fun markDetected(baseUrl: String) {
        val root = ProviderCapabilityBridge.relayRoot(baseUrl) ?: return
        cache[root] = Entry(true, 0, Long.MAX_VALUE)
    }

    /** 清空检测缓存；供单测使用，不涉及任何密钥。 */
    fun reset() {
        cache.clear()
    }
}
