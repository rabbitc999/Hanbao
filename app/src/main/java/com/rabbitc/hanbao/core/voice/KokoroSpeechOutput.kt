package com.rabbitc.hanbao.core.voice

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * 本地离线语音合成播放器：按句合成、单条 AudioTrack 连续流式播放，全部走本机模型，不联网、不计费。
 *
 * 一段回复先用 [KokoroTextSplitter] 切句，每句交给 [KokoroTts] 合成成单声道浮点采样，
 * 裁掉首尾静音后直接写入同一条 AudioTrack，不逐句新建播放器、不落盘；
 * 下一句在当前句播放期间预合成，句号等断句处只留极短过渡，不再叠加模型尾静音与播放器起播延迟。
 * 句间与停止时都检查取消标记，[stop] 能在合成中途打断。模型加载或合成失败通过 onUnavailable 通知上层，
 * 由上层决定提示并改用系统播报，不让用户点了声音图标却一片安静。
 *
 * 每次 [speak] 领一个递增序号，只有序号仍是当前轮的协程才能播放与回调 onDone，
 * 避免上一轮被取消后残留的 finally 把新一轮标记成已完成。
 */
class KokoroSpeechOutput(
    context: Context,
    private val voiceId: String = KokoroVoices.DEFAULT_ID,
    private val onUnavailable: (String) -> Unit = {},
) : SpeechOutput {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 以下状态全部在主线程读写（runSpeak 在 Main 调度器上恢复）。 */
    private var generation = 0L
    private var active = false
    private var notified = false
    private var speakJob: Job? = null
    private var streamPlayer: PcmStreamPlayer? = null
    private var stopCallback: (() -> Unit)? = null
    private var destroyed = false

    override val isSpeaking: Boolean get() = streamPlayer?.isPlaying == true

    // ---- 合成与播放 ----
    /**
     * 合成并朗读一段文字；无论成功、失败或中途停止，onDone 都恰好回调一次。
     * @param text 已清洗的纯文本
     * @param onDone 播放结束、失败或被打断后的回调
     */
    override suspend fun speak(text: String, onDone: () -> Unit) {
        val gen = ++generation
        stopCallback = onDone
        active = true
        notified = false
        if (destroyed || text.isBlank()) {
            complete(gen, onDone)
            return
        }
        speakJob?.cancel()
        speakJob = null
        stopStreamPlayer()
        val sentences = KokoroTextSplitter.split(KokoroTextSplitter.softenPauses(text))
        if (sentences.isEmpty()) {
            complete(gen, onDone)
            return
        }
        speakJob = scope.launch { runSpeak(gen, sentences, onDone) }
    }

    /**
     * 逐句合成并流式播放；下一句在当前句播放期间预合成。
     *
     * 每句合成完先裁掉首尾静音（阈值 0.01、各留 10 ms）再写入同一播放器，
     * 模型在句末标点后补的静音不会带进播放，也不再有逐句起播空档；
     * 任何一句失败都上报一次不可用并结束本轮朗读。
     */
    private suspend fun runSpeak(gen: Long, sentences: List<String>, onDone: () -> Unit) {
        try {
            if (gen != generation) return
            if (!KokoroModel.isReady(appContext)) {
                unavailable(gen, "本地语音合成尚未就绪，请先到 AI 服务页下载")
                return
            }
            coroutineScope {
                val chunks = Channel<FloatArray>(Channel.UNLIMITED)
                var pending: Deferred<SynthResult>? = null
                var player: PcmStreamPlayer? = null
                var writer: Deferred<Boolean>? = null
                var failure: String? = null
                try {
                    for (index in sentences.indices) {
                        currentCoroutineContext().ensureActive()
                        if (destroyed || gen != generation || !active) break
                        if (writer != null && !writer.isActive) {
                            failure = "音频播放失败"
                            break
                        }
                        val currentJob = pending ?: async { synthesizeSentence(sentences[index]) }
                        pending = if (index + 1 < sentences.size) {
                            val next = sentences[index + 1]
                            async { synthesizeSentence(next) }
                        } else {
                            null
                        }
                        val audio = when (val result = currentJob.await()) {
                            is SynthResult.Ok -> result.audio
                            is SynthResult.Error -> {
                                failure = result.message
                                break
                            }
                        }
                        if (gen != generation || destroyed || !active) break
                        if (audio.samples.isEmpty()) continue
                        val trimmed = trimSilence(audio.samples, audio.sampleRate)
                        if (trimmed.isEmpty()) continue
                        if (player == null) {
                            val created = PcmStreamPlayer(audio.sampleRate)
                            if (!runCatching { created.start() }.getOrDefault(false)) {
                                failure = "音频播放失败"
                                break
                            }
                            player = created
                            streamPlayer = created
                            writer = async(Dispatchers.IO) { runStream(created, chunks) }
                        }
                        chunks.send(trimmed)
                    }
                } finally {
                    pending?.cancel()
                    chunks.close()
                }
                val currentWriter = writer
                if (currentWriter != null) {
                    val played = currentWriter.await()
                    if (streamPlayer === player) streamPlayer = null
                    if (!played && failure == null && gen == generation && active && !destroyed) {
                        failure = "音频播放失败"
                    }
                }
                val reason = failure
                if (reason != null && gen == generation && active && !destroyed) {
                    unavailable(gen, reason)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } finally {
            complete(gen, onDone)
        }
    }

    /** 单句合成结果：错误不抛出，交给播放循环在轮到该句时统一上报。 */
    private sealed interface SynthResult {
        data class Ok(val audio: KokoroTts.KokoroAudio) : SynthResult
        data class Error(val message: String) : SynthResult
    }

    /** 合成单句并把原生异常翻译成错误结果，协程取消照常抛出。 */
    private suspend fun synthesizeSentence(sentence: String): SynthResult = try {
        SynthResult.Ok(KokoroTts.synthesize(appContext, sentence, voiceId))
    } catch (e: CancellationException) {
        throw e
    } catch (e: KokoroTtsException) {
        SynthResult.Error(e.message ?: "本地语音合成失败")
    } catch (_: Throwable) {
        SynthResult.Error("本地语音合成失败")
    }

    /**
     * 在 IO 线程把各句采样依次写入同一条 AudioTrack，全部写完后等播放头播完。
     * 返回 true 表示完整播完；写入失败或被停止返回 false。
     */
    private suspend fun runStream(player: PcmStreamPlayer, chunks: Channel<FloatArray>): Boolean {
        var ok = true
        try {
            for (chunk in chunks) {
                if (!player.write(chunk)) {
                    ok = !player.isPlaying
                    break
                }
            }
            if (ok) player.awaitDrained()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            ok = false
        } finally {
            player.close()
        }
        return ok
    }

    // ---- 停止与释放 ----
    /** 停止播放并打断尚未合成完的句子；当前轮 onDone 恰好回调一次。 */
    override fun stop() {
        val cb = stopCallback
        val wasActive = active
        generation++
        active = false
        stopCallback = null
        speakJob?.cancel()
        speakJob = null
        stopStreamPlayer()
        if (wasActive) cb?.invoke()
    }

    /** 释放播放器与常驻的合成引擎，页面销毁时调用。 */
    override fun destroy() {
        destroyed = true
        stop()
        scope.cancel()
        stopStreamPlayer()
        KokoroTts.release()
    }

    // ---- 工具 ----
    /** 停止并释放当前播放器，不触发本轮朗读的 onDone。 */
    private fun stopStreamPlayer() {
        val player = streamPlayer
        streamPlayer = null
        runCatching { player?.close() }
    }

    /** 只有仍是当前轮且尚未完成时回调 onDone，保证恰好一次。 */
    private fun complete(gen: Long, onDone: () -> Unit) {
        if (gen != generation || !active) return
        active = false
        if (stopCallback === onDone) stopCallback = null
        onDone()
    }

    /** 未销毁、仍是当前轮、尚未完成且本轮未提示过时上报不可用原因。 */
    private fun unavailable(gen: Long, message: String) {
        if (destroyed || gen != generation || !active || notified) return
        notified = true
        onUnavailable(message)
    }
}

/**
 * 去掉合成音频首尾的静音，只保留极短的过渡段。
 *
 * 模型会在句末标点后补一段静音（可能带 0.01 以下底噪），逐句播放时听起来句号处停顿特别长；
 * 这里按振幅阈值裁掉首尾静音，阈值与 sherpa-onnx 的静音判定对齐，各留 [padMs] 毫秒原始采样防止起音被切掉。
 */
internal fun trimSilence(
    samples: FloatArray,
    sampleRate: Int,
    threshold: Float = SILENCE_THRESHOLD,
    padMs: Int = SILENCE_PAD_MS,
): FloatArray {
    if (samples.isEmpty()) return samples
    var start = 0
    while (start < samples.size && abs(samples[start]) <= threshold) start++
    if (start >= samples.size) return FloatArray(0)
    var end = samples.size - 1
    while (end > start && abs(samples[end]) <= threshold) end--
    val pad = if (sampleRate > 0 && padMs > 0) sampleRate * padMs / 1000 else 0
    val from = maxOf(0, start - pad)
    val to = minOf(samples.size, end + 1 + pad)
    return samples.copyOfRange(from, to)
}

private const val SILENCE_THRESHOLD = 0.01f
private const val SILENCE_PAD_MS = 10
