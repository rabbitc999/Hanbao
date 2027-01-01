package com.rabbitc.hanbao.core.voice

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 本地离线语音识别：SenseVoice（sherpa-onnx）整段识别，不联网、不计费。
 *
 * 实现与在线转写相同的 [OnlineTranscriber] 契约，聊天页的录音、WAV 转换与回填
 * 链路不需要分支。模型文件由 [SenseVoiceDownloader] 下到 filesDir/sensevoice/，
 * 这里只做加载与推理：识别器首次 transcribe 时在 IO 线程加载，之后进程内复用。
 */
class SenseVoiceTranscriber private constructor(
    private val modelFile: File,
    private val tokensFile: File,
) : OnlineTranscriber {

    override val id: String = "sensevoice-local"

    // ---- 识别器懒加载 ----
    /** 首次调用在 IO 线程加载模型（真机约 2 到 4 秒），之后复用；加载失败下次还会重试。 */
    @Volatile
    private var recognizer: OfflineRecognizer? = null

    private fun ensureRecognizer(): OfflineRecognizer =
        recognizer ?: synchronized(this) {
            recognizer ?: buildRecognizer().also { recognizer = it }
        }

    /**
     * 构造 SenseVoice 离线识别配置。
     *
     * assetManager 传 null 让原生层走文件加载分支，绝对路径直接读取 filesDir 下的模型，
     * 不需要把 239 MB 权重塞进 assets；modelType 显式写 sense_voice 与模型权重对应。
     */
    private fun buildRecognizer(): OfflineRecognizer {
        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = FEATURE_DIM),
            modelConfig = OfflineModelConfig(
                senseVoice = OfflineSenseVoiceModelConfig(
                    model = modelFile.absolutePath,
                    language = LANGUAGE,
                    useInverseTextNormalization = true,
                ),
                tokens = tokensFile.absolutePath,
                numThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4),
                debug = false,
                provider = "cpu",
                modelType = MODEL_TYPE,
            ),
        )
        return OfflineRecognizer(null, config)
    }

    /**
     * 识别一段 16 位 PCM WAV。
     *
     * 只接受 [WavConverter] 产出的单声道或双声道 16 位 WAV；SenseVoice 离线模型
     * 一次吃完整段音频，没有 partial 结果，与聊天页按住录、松手识别一次交互一致。
     * 原生加载或推理异常统一翻译成 [OnlineTranscriber.TranscribeException]，
     * 避免 UnsatisfiedLinkError 这类 Error 穿过聊天页只捕获 Exception 的兜底。
     *
     * @param wav 已转成标准 PCM WAV 的临时音频
     * @return 识别正文与本次推理耗时
     */
    override suspend fun transcribe(wav: File): OnlineTranscriber.Result = withContext(Dispatchers.IO) {
        val (samples, sampleRate) = readWavSamples(wav)
        if (samples.isEmpty()) {
            throw OnlineTranscriber.TranscribeException(400, "没听到声音，按住再试一次")
        }
        val rec = try {
            ensureRecognizer()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            throw OnlineTranscriber.TranscribeException(null, "本地语音识别暂不可用，请检查模型文件或改用在线识别")
        }
        val startedAt = System.currentTimeMillis()
        val rawText = try {
            val stream = rec.createStream()
            try {
                stream.acceptWaveform(samples, sampleRate)
                rec.decode(stream)
                rec.getResult(stream).text
            } finally {
                stream.release()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            throw OnlineTranscriber.TranscribeException(null, "本地语音识别失败，请稍后重试")
        }
        val text = rawText.trim()
        if (text.isEmpty()) {
            throw OnlineTranscriber.TranscribeException(400, "没有听清，再试一次")
        }
        OnlineTranscriber.Result(
            text = text,
            durationMs = System.currentTimeMillis() - startedAt,
            requestId = "local-${System.currentTimeMillis()}",
        )
    }

    // 离线推理几百毫秒内结束且不占网络，没有可中断的远程请求，取消交给上层协程。
    override fun cancel() = Unit

    /** 释放原生识别器；内存吃紧或模型被删除后调用，下次 transcribe 会重新加载。 */
    fun release() {
        synchronized(this) {
            runCatching { recognizer?.release() }
            recognizer = null
        }
    }

    companion object {
        // ---- 模型参数 ----
        /** SenseVoice 特征采样率固定 16 kHz。 */
        private const val SAMPLE_RATE = 16_000
        private const val FEATURE_DIM = 80
        private const val MODEL_TYPE = "sense_voice"

        /** auto 自动判别中英日韩粤；锁定中文可改 zh。 */
        private const val LANGUAGE = "auto"

        // ---- 入口 ----
        /** 模型文件就绪且安装包带 onnx 原生库时返回识别器，否则返回 null。只做文件检查，不加载模型，可在主线程调用。 */
        fun createIfAvailable(context: Context): SenseVoiceTranscriber? {
            if (!com.rabbitc.hanbao.core.NativeFeatures.hasOnnx()) return null
            if (!SenseVoiceModel.isReady(context)) return null
            return SenseVoiceTranscriber(
                modelFile = SenseVoiceModel.modelFile(context),
                tokensFile = SenseVoiceModel.tokensFile(context),
            )
        }
    }
}

/**
 * 读取 16 位 PCM WAV 并转成 SenseVoice 需要的单声道浮点采样。
 *
 * WAV 头解析复用 [WavPcmDecoder]；8 kHz 等低采样率原样返回，由 sherpa-onnx 内部重采样。
 * 多声道按帧取平均混成单声道，归一化到 [-1, 1]。
 */
internal fun readWavSamples(file: File): Pair<FloatArray, Int> {
    val wav = WavPcmDecoder.decode(file.readBytes())
        ?: throw OnlineTranscriber.TranscribeException(400, "音频格式不支持，请重试")
    return pcm16ToFloatMono(wav.pcm, wav.channelCount) to wav.sampleRate
}

/** 小端 16 位 PCM 字节流转单声道浮点采样；多声道逐帧求平均。空输入返回空数组。 */
internal fun pcm16ToFloatMono(pcm: ByteArray, channelCount: Int): FloatArray {
    val channels = channelCount.coerceAtLeast(1)
    val frames = pcm.size / (2 * channels)
    if (frames <= 0) return FloatArray(0)
    val out = FloatArray(frames)
    var pos = 0
    for (i in 0 until frames) {
        var sum = 0
        var c = 0
        while (c < channels) {
            val lo = pcm[pos++].toInt() and 0xFF
            val hi = pcm[pos++].toInt() and 0xFF
            sum += ((hi shl 8) or lo).toShort().toInt()
            c++
        }
        out[i] = (sum / channels) / 32768f
    }
    return out
}
