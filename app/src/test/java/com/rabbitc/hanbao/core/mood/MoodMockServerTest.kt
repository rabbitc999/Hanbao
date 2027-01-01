package com.rabbitc.hanbao.core.mood

import com.rabbitc.hanbao.core.ai.ChatMessage
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/** 真发一次 HTTP 到 mock server，确认 `<<MOOD:>>` 能穿过协议并正确剥离。 */
class MoodMockServerTest {

    @Test
    fun `情绪哨兵能打到本地 mock 服务器并解析`() = runBlocking {
        val port = System.getenv("MOCK_AI_PORT") ?: run {
            println("MoodMockServerTest 跳过：没有设置 MOCK_AI_PORT")
            return@runBlocking
        }
        val client = OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
        // 只发触发词，让 mock 服务器返回带情绪哨兵的固定回复。
        val body = buildJsonObject {
            put("model", "mock-chat")
            put("stream", false)
            put("messages", buildJsonArray {
                add(ChatMessage("user", "#mood").toJsonObject())
            })
        }
        val request = Request.Builder()
            .url("http://127.0.0.1:$port/v1/chat/completions")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val reply = client.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            assertTrue("HTTP ${response.code}: $text", response.isSuccessful)
            val obj = Json.parseToJsonElement(text) as JsonObject
            val choices = obj["choices"] as kotlinx.serialization.json.JsonArray
            val message = choices[0] as JsonObject
            (message["message"] as JsonObject)["content"]!!.jsonPrimitive.content
        }

        // 解析响应正文，确认哨兵被剥离且字段可读。
        val (bodyText, directive) = MoodDirective.parseAndStrip(reply)
        assertEquals("嗯，我听见了。", bodyText.trim())
        assertEquals(-0.4, directive!!.v, 0.0001)
        assertTrue(directive.why.contains("不在乎"))
    }
}
