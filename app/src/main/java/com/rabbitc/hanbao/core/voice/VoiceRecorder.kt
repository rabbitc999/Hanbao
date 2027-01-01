package com.rabbitc.hanbao.core.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import java.io.File
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min

/**
 * 按住说话的音频录制器：把声音存成私有目录下的 m4a 附件，并实时回调频谱。
 *
 * 用 AudioRecord 采集 16 位单声道 PCM，同时干两件事：
 * 1. 喂给 MediaCodec 的 AAC 编码器，由 MediaMuxer 写成 MPEG-4（m4a）文件；
 * 2. 每约 46ms（一帧 2048 采样）算一次 FFT，把 0..1 的频谱柱交给 [start] 的回调，
 *    录音弹窗据此画实时频谱（说话大声柱高，小声柱低）。
 *
 * 与旧的 MediaRecorder 方案相比，输出格式、文件名口径与后续 m4a→WAV 识别流程都不变，
 * 区别是拿到了 PCM，能真正计算 FFT 而不是只能轮询振幅。
 */
class VoiceRecorder(private val context: Context) {

    // ---- 音频参数（与旧 MediaRecorder 口径一致：44.1kHz 单声道 AAC 32kbps） ----
    private companion object {
        const val SAMPLE_RATE = 44_100
        const val CHANNELS = 1
        const val BIT_RATE = 32_000
        /** 每帧采样数：2048 @44.1kHz ≈ 46ms，同时是 FFT 窗口长度。 */
        const val FRAME_SIZE = 2048
        const val INPUT_TIMEOUT_US = 10_000L
        const val JOIN_TIMEOUT_MS = 2_000L
        const val TAG = "VoiceRecorder"
    }

    // ---- 录制状态 ----
    private var record: AudioRecord? = null
    private var thread: Thread? = null
    private var pendingFile: File? = null
    private var startedAt = 0L

    @Volatile
    private var running = false

    @Volatile
    private var workerError: Throwable? = null

    @Volatile
    private var producedSample = false

    @Volatile
    private var onSpectrum: ((FloatArray) -> Unit)? = null

    /** 是否正在录音。 */
    val isRecording: Boolean get() = record != null

    /**
     * 开始录音。
     *
     * 先写时长为 0 的临时文件名，[stop] 时再按真实时长改名；
     * 这样即使录制中途被系统打断，也不会落一个名字不合法的语音附件。
     *
     * @param onSpectrum 每帧实时频谱柱（约 46ms 一次，录音线程回调，调用方自行切主线程）
     * @return 本次录制的临时文件
     */
    @SuppressLint("MissingPermission") // 调用方（ChatActivity）已检查并申请 RECORD_AUDIO
    fun start(onSpectrum: ((FloatArray) -> Unit)? = null): File {
        release()
        val dir = File(context.filesDir, VoiceMessages.DIR).apply { mkdirs() }
        val file = File(dir, VoiceMessages.fileName(0L))
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) throw IllegalStateException("麦克风不支持当前录音参数")
        val bufferBytes = max(minBuf * 2, FRAME_SIZE * 2 * 4)
        val ar = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferBytes,
        )
        if (ar.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { ar.release() }
            throw IllegalStateException("麦克风初始化失败")
        }
        this.onSpectrum = onSpectrum
        pendingFile = file
        startedAt = System.currentTimeMillis()
        workerError = null
        producedSample = false
        running = true
        record = ar
        thread = Thread({ recordLoop(ar, file) }, "voice-recorder").apply { start() }
        return file
    }

    /**
     * 正常结束录音并按真实时长重命名。
     *
     * 太短的录音编码器还没产出有效帧，这时删掉空文件并返回 null，
     * 让上层提示重说一次。
     */
    fun stop(): VoiceRecording? {
        val ar = record ?: return null
        val file = pendingFile ?: return null
        record = null
        pendingFile = null
        running = false
        val worker = thread
        thread = null
        runCatching { worker?.join(JOIN_TIMEOUT_MS) }
        onSpectrum = null
        val elapsed = (System.currentTimeMillis() - startedAt)
            .coerceIn(0, VoiceMessages.MAX_DURATION_MS)
        val err = workerError
        workerError = null
        val produced = producedSample
        producedSample = false
        if (err != null || !produced || file.length() <= 0) {
            file.delete()
            return null
        }
        val dest = File(file.parentFile, VoiceMessages.fileName(elapsed))
        val finalFile = if (file.renameTo(dest)) dest else file
        return VoiceRecording(finalFile.absolutePath, elapsed, VoiceMessages.MIME)
    }

    /** 取消录制并删掉临时文件，返回被删路径便于上层兜底清理。 */
    fun cancel(): String? {
        val file = pendingFile
        pendingFile = null
        record = null
        running = false
        val worker = thread
        thread = null
        runCatching { worker?.join(JOIN_TIMEOUT_MS) }
        onSpectrum = null
        file?.delete()
        return file?.absolutePath
    }

    /** 异常兜底释放；与 [cancel] 的差别是不保留任何产出。 */
    fun release() {
        val file = pendingFile
        pendingFile = null
        record = null
        running = false
        val worker = thread
        thread = null
        runCatching { worker?.join(JOIN_TIMEOUT_MS) }
        onSpectrum = null
        file?.delete()
    }

    // ---- 录音线程：AudioRecord → AAC 编码 → m4a，同时回调 FFT 频谱 ----

    /** 录音 + 编码主循环；任何异常都记进 [workerError]，由 [stop] 判定失败。 */
    private fun recordLoop(ar: AudioRecord, file: File) {
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder = enc
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS,
            ).apply {
                setInteger(
                    MediaFormat.KEY_AAC_PROFILE,
                    MediaCodecInfo.CodecProfileLevel.AACObjectLC,
                )
                setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME_SIZE * 2)
            }
            enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            ar.startRecording()
            if (ar.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                throw IllegalStateException("录音启动失败")
            }

            val pcm = ShortArray(FRAME_SIZE)
            val info = MediaCodec.BufferInfo()
            val windowSamples = SAMPLE_RATE * VoiceSpectrum.REALTIME_WINDOW_MS / 1000
            var totalSamples = 0L
            var samplesWritten = 0L
            var inputDone = false
            var outputDone = false
            var track = -1
            while (!outputDone) {
                // ---- 输入：录音 → 编码器 ----
                if (!inputDone) {
                    if (!running) {
                        queueEos(enc, samplesWritten)
                        inputDone = true
                    } else {
                        val read = ar.read(pcm, 0, pcm.size)
                        if (read <= 0) {
                            queueEos(enc, samplesWritten)
                            inputDone = true
                        } else {
                            var off = 0
                            while (off < read) {
                                val idx = enc.dequeueInputBuffer(INPUT_TIMEOUT_US)
                                if (idx < 0) continue
                                val buf = enc.getInputBuffer(idx) ?: break
                                buf.clear()
                                val capacity = buf.capacity() / 2
                                if (capacity <= 0) break
                                val chunk = min(capacity, read - off)
                                buf.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                                    .put(pcm, off, chunk)
                                enc.queueInputBuffer(
                                    idx, 0, chunk * 2,
                                    samplesWritten * 1_000_000L / SAMPLE_RATE, 0,
                                )
                                samplesWritten += chunk
                                off += chunk
                            }
                            // 实时频谱：启动窗未满先回全 0（界面显示平的），攒满后 64 点 FFT
                            val cb = onSpectrum
                            if (cb != null) {
                                totalSamples += read
                                val bars = if (totalSamples < windowSamples) {
                                    FloatArray(VoiceSpectrum.BAR_COUNT)
                                } else {
                                    val frame = if (read == pcm.size) pcm else pcm.copyOf(read)
                                    VoiceSpectrum.realtimeBars(frame, SAMPLE_RATE)
                                }
                                cb(bars)
                            }
                        }
                    }
                }
                // ---- 输出：编码器 → muxer ----
                while (true) {
                    val outIndex = enc.dequeueOutputBuffer(info, 0)
                    if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (!muxerStarted) {
                            val m = MediaMuxer(
                                file.absolutePath,
                                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
                            )
                            muxer = m
                            track = m.addTrack(enc.outputFormat)
                            m.start()
                            muxerStarted = true
                        }
                        continue
                    }
                    if (outIndex < 0) continue
                    val outBuf = enc.getOutputBuffer(outIndex)
                    if (outBuf != null && info.size > 0 && muxerStarted &&
                        (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    ) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        muxer?.writeSampleData(track, outBuf, info)
                        producedSample = true
                    }
                    val eosOut = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    enc.releaseOutputBuffer(outIndex, false)
                    if (eosOut) {
                        outputDone = true
                        break
                    }
                }
            }
        } catch (t: Throwable) {
            workerError = t
        } finally {
            runCatching { ar.stop() }
            runCatching { ar.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            if (muxerStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
        }
    }

    /** 给编码器排一个 EOS 输入缓冲；拿不到输入槽时最多重试约 1 秒。 */
    private fun queueEos(enc: MediaCodec, samples: Long) {
        var attempts = 0
        while (attempts < 100) {
            val idx = enc.dequeueInputBuffer(INPUT_TIMEOUT_US)
            if (idx >= 0) {
                enc.queueInputBuffer(
                    idx, 0, 0,
                    samples * 1_000_000L / SAMPLE_RATE,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                )
                return
            }
            attempts++
        }
    }
}

/** 一段录好的语音：落盘路径、时长与 MIME。 */
data class VoiceRecording(
    val path: String,
    val durationMs: Long,
    val mimeType: String = VoiceMessages.MIME,
)
