package com.rabbitc.hanbao.core.voice

import com.rabbitc.hanbao.core.ai.ProviderCapabilityBridge
import com.rabbitc.hanbao.core.data.TtsProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 各服务商非流式语音合成的请求构造与响应解析回归。 */
class TtsProtocolCodecTest {

    /** 构造一份不含明文真实密钥的运行时配置。 */
    private fun config(
        protocol: TtsProtocol,
        url: String = "https://example.invalid/tts",
        voice: String = "default_voice",
        model: String = "test-model",
        maxChars: Int = 10_000,
    ) = TtsRuntimeConfig(
        endpoint = ProviderCapabilityBridge.TtsEndpoint(
            protocol = protocol,
            url = url,
            model = model,
            voices = emptyList(),
            defaultVoice = voice,
            maxChars = maxChars,
        ),
        apiKey = "sk-test-secret-value",
    )

    @Test
    fun `deepseek payload uses billed characters and wav format`() {
        val cfg = config(TtsProtocol.DEEPSEEK_TOOLS, url = "https://api.deepseek.com/v1/tools/tts", voice = "stella")
        assertEquals("https://api.deepseek.com/v1/tools/tts", TtsProtocolCodec.buildUrl(cfg))
        assertEquals("Authorization", TtsProtocolCodec.authHeaderName(cfg))
        assertEquals("Bearer sk-test-secret-value", TtsProtocolCodec.authHeaderValue(cfg))
        val payload = TtsProtocolCodec.buildPayload(cfg, "你好")
        assertTrue(payload.contains("\"voice_id\":\"stella\""))
        assertTrue(payload.contains("\"format\":\"wav\""))
        assertTrue(payload.contains("\"filter_markdown\":true"))

        val trimmed = TtsProtocolCodec.trimText(config(TtsProtocol.DEEPSEEK_TOOLS, maxChars = 5), "你好啊")
        assertEquals("你好", trimmed)
    }

    @Test
    fun `openai speech payload sends model input voice and wav`() {
        val cfg = config(TtsProtocol.OPENAI_SPEECH, voice = "alloy", model = "gpt-4o-mini-tts")
        val payload = TtsProtocolCodec.buildPayload(cfg, "hello")
        assertTrue(payload.contains("\"model\":\"gpt-4o-mini-tts\""))
        assertTrue(payload.contains("\"input\":\"hello\""))
        assertTrue(payload.contains("\"voice\":\"alloy\""))
        assertTrue(payload.contains("\"response_format\":\"wav\""))
        assertEquals("wav", TtsProtocolCodec.audioExtension(cfg))
    }

    @Test
    fun `minimax payload embeds voice setting and decodes hex mp3 response`() {
        val cfg = config(TtsProtocol.MINIMAX_T2A, voice = "female-shaonv", model = "speech-2.8-hd")
        val payload = TtsProtocolCodec.buildPayload(cfg, "今天好不好")
        assertTrue(payload.contains("\"voice_id\":\"female-shaonv\""))
        assertTrue(payload.contains("\"output_format\":\"hex\""))
        assertTrue(payload.contains("\"stream\":false"))
        assertEquals("mp3", TtsProtocolCodec.audioExtension(cfg))

        val mp3 = byteArrayOf('I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 4, 0, 0)
        val hex = mp3.joinToString("") { "%02x".format(it) }
        val raw = "{\"data\":{\"audio\":\"$hex\"},\"base_resp\":{\"status_code\":0}}".toByteArray()
        val parsed = TtsProtocolCodec.extractAudio(TtsProtocol.MINIMAX_T2A, raw).getOrThrow()
        assertTrue(parsed is TtsProtocolCodec.AudioPayload.Bytes)
        assertEquals("mp3", (parsed as TtsProtocolCodec.AudioPayload.Bytes).extension)
        assertTrue(mp3.contentEquals(parsed.data))
    }

    @Test
    fun `dashscope payload nests input and reads audio url without guessing hosts`() {
        val cfg = config(TtsProtocol.DASHSCOPE_TTS, voice = "longanhuan_v3.1", model = "qwen-audio-3.1-tts-flash")
        val payload = TtsProtocolCodec.buildPayload(cfg, "你好")
        assertTrue(payload.contains("\"voice\":\"longanhuan_v3.1\""))
        assertTrue(payload.contains("\"format\":\"wav\""))
        val raw = "{\"output\":{\"audio\":{\"url\":\"https://files.example.invalid/a.wav\"}}}".toByteArray()
        val parsed = TtsProtocolCodec.extractAudio(TtsProtocol.DASHSCOPE_TTS, raw).getOrThrow()
        assertEquals("https://files.example.invalid/a.wav", (parsed as TtsProtocolCodec.AudioPayload.RemoteUrl).url)

        val bad = "{\"output\":{\"audio\":{\"url\":\"http://files.example.invalid/a.wav\"}}}".toByteArray()
        assertFalse(TtsProtocolCodec.extractAudio(TtsProtocol.DASHSCOPE_TTS, bad).isSuccess)
    }

    @Test
    fun `elevenlabs uses path voice and xi api key header`() {
        val cfg = config(
            TtsProtocol.ELEVENLABS_TTS,
            url = "https://api.elevenlabs.io/v1/text-to-speech/{voice}",
            voice = "voice_custom_01",
            model = "eleven_v4",
        )
        assertEquals(
            "https://api.elevenlabs.io/v1/text-to-speech/voice_custom_01?output_format=mp3_44100_128",
            TtsProtocolCodec.buildUrl(cfg),
        )
        assertEquals("xi-api-key", TtsProtocolCodec.authHeaderName(cfg))
        assertEquals("sk-test-secret-value", TtsProtocolCodec.authHeaderValue(cfg))
        assertTrue(TtsProtocolCodec.buildPayload(cfg, "hi").contains("\"model_id\":\"eleven_v4\""))
    }

    @Test
    fun `audio signature checks reject plain text and accept real headers`() {
        val wav = "RIFF____WAVE".toByteArray()
        assertTrue(TtsProtocolCodec.isWav(wav))
        assertFalse(TtsProtocolCodec.isWav("{\"error\":\"bad\"}".toByteArray()))
        assertTrue(TtsProtocolCodec.isMp3(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0x00)))
        assertFalse(TtsProtocolCodec.isMp3(byteArrayOf(0x00, 0x01, 0x02, 0x03)))
        assertEquals("语音合成密钥无效，请检查 AI 服务配置", TtsProtocolCodec.describeHttpError(401))
        assertEquals("语音服务正忙，稍后再试", TtsProtocolCodec.describeHttpError(429))
        assertEquals(null, TtsProtocolCodec.decodeHex("xyz"))
    }
}
