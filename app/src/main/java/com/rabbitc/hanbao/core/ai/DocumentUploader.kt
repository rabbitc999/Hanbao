package com.rabbitc.hanbao.core.ai

import com.rabbitc.hanbao.core.files.FileDoc
import com.rabbitc.hanbao.core.files.FileTextExtractor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 服务商 Files API 的上传与解析。
 *
 * 走模型文件解析时，原始文件交给服务商解析，客户端**不再**抽文本 / 渲染 PDF；
 * 上传成功拿到 `file_id`，之后在对话消息里用 `{"type":"file","file_id":...}` 引用。
 *
 * Files API 地址、`purpose` 与能力门槛统一由 [ProviderCapabilityBridge] 推导，
 * 服务商不支持时直接报错，不退回本地识别。
 */
object DocumentUploader {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** 解析最多 120 秒，上传本身也要留时间；比聊天请求宽松。 */
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    // ---- 能力推导与地址 ----
    /** 纯文本 / 表格用 `user_data`，PDF / Word 用 `text_recognition`；统一由桥接层决定。 */
    fun purposeFor(name: String): String = ProviderCapabilityBridge.purposeFor(name)

    /** 由聊天 Base URL 推导 Files API 地址；统一由桥接层决定。 */
    fun filesUrl(baseUrl: String): String = ProviderCapabilityBridge.filesUrl(baseUrl)

    // ---- 上传与解析等待 ----
    // 内部切到 IO 调度器，先做能力校验再上传；服务商报错原样抛出，不降级本地识别。
    /** 上传并等待解析完成，返回 file_id。 */
    suspend fun upload(endpoint: AiEndpointConfig, file: File, name: String): String =
        withContext(Dispatchers.IO) {
            val purpose = ProviderCapabilityBridge.assertFileParsing(endpoint, name)
            val mime = when (FileTextExtractor.kindOf(name)) {
                FileDoc.Kind.PDF -> "application/pdf"
                FileDoc.Kind.DOCX ->
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                FileDoc.Kind.XLSX ->
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
                FileDoc.Kind.TEXT -> "text/plain"
            }
            // purpose 必须在 file 之前：DeepSeek 的表单解析依赖这个顺序
            val body = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("purpose", purpose)
                .addFormDataPart("file", name, file.asRequestBody(mime.toMediaTypeOrNull()))
                .build()
            val request = Request.Builder()
                .url(ProviderCapabilityBridge.filesUrl(endpoint.baseUrl))
                .header("Authorization", "Bearer ${endpoint.apiKey}")
                .post(body)
                .build()

            client.newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw classifyHttpError(response.code, text)
                }
                val obj = runCatching { json.parseToJsonElement(text) as? JsonObject }
                    .getOrNull()
                    ?: throw AiException.Parse("文件解析响应不是 JSON")
                obj["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: throw AiException.Parse("文件解析成功但没返回 file_id")
            }
        }

}
