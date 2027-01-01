package com.rabbitc.hanbao.core.voice

import android.content.Context
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

/** 本地语音合成失败，原因为给用户看的一句话。 */
class KokoroTtsException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 本地离线语音合成：Kokoro int8 multi-lang（sherpa-onnx），模型只提供中文 8 音色。
 *
 * [OfflineTts] 不是线程安全的：创建、推理与释放全部串行到同一个单线程执行器，
 * 协程调用方通过 [synthesize] 切回。模型文件由 [KokoroDownloader] 下到
 * filesDir/kokoro/，这里只做加载与推理；引擎首次合成时加载（真机约 1 到 3 秒），
 * 之后常驻内存，离开聊天页由 [release] 释放。
 */
object KokoroTts {

    /** 合成结果：单声道浮点采样与采样率。 */
    data class KokoroAudio(
        val samples: FloatArray,
        val sampleRate: Int,
    )

    /** 模型默认采样率，引擎未返回有效采样率时兜底。 */
    const val DEFAULT_SAMPLE_RATE = 24_000

    // ---- 单线程执行器与引擎 ----
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "kokoro-tts").apply { isDaemon = true }
    }
    private val dispatcher = executor.asCoroutineDispatcher()

    /** 只在单线程执行器内读写，不需要额外加锁。 */
    private var engine: OfflineTts? = null

    /** 模型文件齐全时返回 true，只做文件检查不加载引擎。 */
    fun isReady(context: Context): Boolean = KokoroModel.isReady(context)

    /**
     * 合成一段文本。
     *
     * 单次送进来的文本应当已经切句（见 [KokoroTextSplitter]）；音色 id 未知或为空时
     * 回退默认音色，模型实际音色数量不足时再按 [KokoroVoices.clampSid] 校正，避免原生层越界。
     * 原生加载或推理异常统一翻译成 [KokoroTtsException]，不把 Error 直接抛给上层。
     *
     * @param context 任意 Context，内部只用 applicationContext 对应的模型目录
     * @param text 已清洗并切好的单句文本
     * @param voiceId 音色存储 id，对应 [KokoroVoices]
     * @param speed 语速倍率，限制在 0.5 到 2.0
     * @return 合成出的单声道浮点音频
     */
    suspend fun synthesize(
        context: Context,
        text: String,
        voiceId: String?,
        speed: Float = 1f,
    ): KokoroAudio = withContext(dispatcher) {
        val input = text.trim()
        if (input.isEmpty()) return@withContext KokoroAudio(FloatArray(0), DEFAULT_SAMPLE_RATE)
        val app = context.applicationContext
        val tts = try {
            engine ?: buildEngine(app).also { engine = it }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw KokoroTtsException("本地语音合成模型加载失败", e)
        }
        val speakerCount = runCatching { tts.numSpeakers() }.getOrDefault(0)
        val sid = KokoroVoices.clampSid(KokoroVoices.sidOf(voiceId), speakerCount)
        val generated = try {
            tts.generate(input, sid, speed.coerceIn(0.5f, 2.0f))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            throw KokoroTtsException("本地语音合成失败，请稍后重试", e)
        }
        val rate = if (generated.sampleRate > 0) generated.sampleRate else DEFAULT_SAMPLE_RATE
        KokoroAudio(generated.samples ?: FloatArray(0), rate)
    }

    /** 释放原生引擎；排队在单线程执行器上，等正在进行的合成结束后再释放。 */
    fun release() {
        executor.execute {
            runCatching { engine?.release() }
            engine = null
        }
    }

    /** 构造 Kokoro 离线合成配置；绝对路径直接读 filesDir 下的模型，不打包进 APK 资源。 */
    private fun buildEngine(context: Context): OfflineTts {
        val dir = KokoroModel.dir(context)
        fun path(name: String): String = File(dir, name).absolutePath
        val config = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                kokoro = OfflineTtsKokoroModelConfig(
                    model = path(KokoroModel.MODEL_NAME),
                    voices = path(KokoroModel.VOICES_NAME),
                    tokens = path(KokoroModel.TOKENS_NAME),
                    lexicon = path(KokoroModel.LEXICON_NAME),
                    dictDir = KokoroModel.dictDir(context).absolutePath,
                    dataDir = "",
                    lang = "zh",
                    lengthScale = 1.0f,
                ),
                numThreads = minOf(4, Runtime.getRuntime().availableProcessors()).coerceAtLeast(1),
                debug = false,
                provider = "cpu",
            ),
            ruleFsts = listOf(
                KokoroModel.PHONE_RULE_NAME,
                KokoroModel.NUMBER_RULE_NAME,
                KokoroModel.DATE_RULE_NAME,
            ).joinToString(",") { path(it) },
            ruleFars = "",
            maxNumSentences = 1,
            silenceScale = 0.2f,
        )
        return OfflineTts(null, config)
    }
}
