package com.rabbitc.hanbao.core.voice

import android.content.Context
import android.media.MediaPlayer
import com.rabbitc.hanbao.core.data.TtsProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// ---- 在线合成实现 ----
/**
 * 在线语音合成：一次提交完整文本，拿到完整音频后本地播放。
 *
 * 具体协议由 [TtsRuntimeConfig] 决定，DeepSeek / OpenAI 兼容 / 智谱 / 硅基流动 /
 * MiniMax / 阿里百炼 / ElevenLabs 共用这套请求、缓存、播放与取消流程；
 * 协议差异集中在 [TtsProtocolCodec]。失败时通过 onUnavailable 通知上层，
 * 由上层决定提示方式，绝不让用户点了声音图标却一片安静。
 */
class OnlineSpeechOutput(
    context: Context,
    private val config: TtsRuntimeConfig,
    private val onUnavailable: (String) -> Unit = {},
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build(),
) : SpeechOutput {

    private val appContext = context.applicationContext
    private var extension = TtsProtocolCodec.audioExtension(config)
    private var audioFile = File(appContext.cacheDir, "companion_online_tts.$extension")
    private val mainScope = MainScope()
    private val doneOnce = AtomicBoolean(true)

    private var player: MediaPlayer? = null
    private var pcmPlayer: PcmWavPlayer? = null
    private var call: okhttp3.Call? = null
    private var downloadCall: okhttp3.Call? = null
    private var stopCallback: (() -> Unit)? = null
    private var destroyed = false

    override val isSpeaking: Boolean get() = player?.isPlaying == true || pcmPlayer?.isPlaying == true

    // ---- 合成与播放 ----
    /**
     * 合成并朗读一段文字；无论成功、失败或中途停止，onDone 都恰好回调一次。
     * @param text 已清洗的纯文本
     * @param onDone 播放结束或失败后的回调
     */
    override suspend fun speak(text: String, onDone: () -> Unit) {
        doneOnce.set(false)
        stopCallback = onDone
        if (destroyed || text.isBlank()) {
            complete(onDone)
            return
        }
        cleanupPlayer()
        val bodyText = TtsProtocolCodec.trimText(config, text)
        if (bodyText.isBlank()) {
            complete(onDone)
            return
        }
        val payload = TtsProtocolCodec.buildPayload(config, bodyText)
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val request = Request.Builder()
                    .url(TtsProtocolCodec.buildUrl(config))
                    .header(TtsProtocolCodec.authHeaderName(config), TtsProtocolCodec.authHeaderValue(config))
                    .header("Content-Type", "application/json; charset=utf-8")
                    .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
                    .build()
                val current = client.newCall(request)
                call = current
                current.execute().use { response ->
                    if (!response.isSuccessful) {
                        throw TtsProtocolCodec.TtsFailure(
                            TtsProtocolCodec.describeHttpError(response.code),
                        )
                    }
                    // 局域网中转站按上游协议可能返回 MP3（MiniMax / ElevenLabs），
                    // 按 Content-Type 修正缓存后缀与播放路径，不让 .wav 缓存名骗过解码器。
                    val declaredType = response.header("Content-Type").orEmpty()
                    if (declaredType.contains("mpeg", ignoreCase = true) ||
                        declaredType.contains("mp3", ignoreCase = true)
                    ) {
                        extension = "mp3"
                        audioFile = File(appContext.cacheDir, "companion_online_tts.$extension")
                    }
                    val bytes = response.body?.bytes() ?: ByteArray(0)
                    val declared = response.body?.contentLength() ?: -1L
                    if (declared >= 0 && declared != bytes.size.toLong()) {
                        throw TtsProtocolCodec.TtsFailure("语音合成中途断开，请重试")
                    }
                    val effectiveProtocol =
                        if (extension == "mp3") TtsProtocol.ELEVENLABS_TTS else config.endpoint.protocol
                    TtsProtocolCodec.extractAudio(effectiveProtocol, bytes).getOrThrow()
                }
            }.fold(
                onSuccess = { audio ->
                    runCatching {
                        when (audio) {
                            is TtsProtocolCodec.AudioPayload.Bytes -> audio
                            is TtsProtocolCodec.AudioPayload.RemoteUrl -> downloadRemote(audio.url)
                        }
                    }
                },
                onFailure = { e ->
                    Result.failure(
                        if (e is TtsProtocolCodec.TtsFailure) e
                        else TtsProtocolCodec.TtsFailure("网络连接失败，请检查网络后重试"),
                    )
                },
            )
        }
        call = null
        downloadCall = null
        if (destroyed || doneOnce.get()) {
            complete(onDone)
            return
        }
        val audio = result.getOrNull()
        if (audio == null) {
            unavailable((result.exceptionOrNull() as? TtsProtocolCodec.TtsFailure)?.message ?: "语音合成失败，请稍后重试")
            complete(onDone)
            return
        }
        val written = withContext(Dispatchers.IO) {
            runCatching {
                audioFile.writeBytes(audio.data)
                true
            }.getOrDefault(false)
        }
        if (!written || destroyed) {
            if (!written && !destroyed) unavailable("音频保存失败，请重试")
            complete(onDone)
            return
        }
        mainScope.launch {
            playAudio(onDone)
        }
    }

    /** 百炼返回的是临时音频地址，按 https 白名单二次下载。 */
    private fun downloadRemote(url: String): TtsProtocolCodec.AudioPayload.Bytes {
        val request = Request.Builder().url(url).get().build()
        val current = client.newCall(request)
        downloadCall = current
        current.execute().use { response ->
            if (!response.isSuccessful) {
                throw TtsProtocolCodec.TtsFailure("音频下载失败，请重试")
            }
            val bytes = response.body?.bytes() ?: ByteArray(0)
            if (!TtsProtocolCodec.isWav(bytes)) {
                throw TtsProtocolCodec.TtsFailure("语音合成结果不完整，请重试")
            }
            return TtsProtocolCodec.AudioPayload.Bytes(bytes, "wav")
        }
    }

    /** 优先用 AudioTrack 直播 WAV 里的 PCM，失败再回退 MediaPlayer（MP3 等）。 */
    private fun playAudio(onDone: () -> Unit) {
        if (destroyed || doneOnce.get()) return
        if (extension == "wav") {
            val pcm = PcmWavPlayer()
            pcmPlayer = pcm
            if (pcm.play(audioFile) { complete(onDone) }) return
            pcmPlayer = null
        }
        val mp = MediaPlayer()
        player = mp
        mp.setOnCompletionListener {
            cleanupPlayer()
            complete(onDone)
        }
        mp.setOnErrorListener { _, _, _ ->
            cleanupPlayer()
            unavailable("音频播放失败")
            complete(onDone)
            true
        }
        val ok = runCatching {
            mp.setDataSource(audioFile.absolutePath)
            mp.prepare()
            mp.start()
            true
        }.getOrDefault(false)
        if (!ok) {
            cleanupPlayer()
            unavailable("音频播放失败")
            complete(onDone)
        }
    }

    // ---- 停止与释放 ----
    /** 停止播放并取消尚未完成的合成 / 下载请求。 */
    override fun stop() {
        call?.cancel()
        call = null
        downloadCall?.cancel()
        downloadCall = null
        cleanupPlayer()
        val cb = stopCallback
        stopCallback = null
        if (doneOnce.compareAndSet(false, true)) cb?.invoke()
    }

    /** 释放播放器与临时文件，页面销毁时调用。 */
    override fun destroy() {
        destroyed = true
        stop()
        pcmPlayer?.destroy()
        pcmPlayer = null
        mainScope.launch {
            runCatching {
                appContext.cacheDir.listFiles { f -> f.name.startsWith("companion_online_tts.") }
                    ?.forEach { runCatching { it.delete() } }
            }
        }
    }

    // ---- 工具 ----
    /** 停止并释放当前播放器；MediaPlayer 出错后只 release 不再 stop。 */
    private fun cleanupPlayer() {
        pcmPlayer?.stop()
        pcmPlayer = null
        // 直接 release：MediaPlayer 出错后再 stop 会冒出 state 0 的次生错误
        runCatching { player?.release() }
        player = null
    }

    /** 保证 onDone 恰好触发一次，避免 stop 与播放结束重复回调。 */
    private fun complete(onDone: () -> Unit) {
        stopCallback = null
        if (doneOnce.compareAndSet(false, true)) onDone()
    }

    /** 未销毁且尚未完成时上报不可用原因。 */
    private fun unavailable(message: String) {
        if (!destroyed && !doneOnce.get()) onUnavailable(message)
    }
}
