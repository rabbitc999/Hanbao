package com.rabbitc.hanbao.core.voice

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 把 App 录下的 m4a 语音转成在线识别服务要求的 16 位 PCM WAV。
 *
 * 录音是 44.1 kHz AAC，DeepSeek ASR 只收 16 位 PCM WAV 或 Ogg Opus；
 * 先解码成单声道 PCM，再线性插值降到 16 kHz，60 秒音频约 1.92 MB，
 * 稳在单次上传 8 MiB 上限内。纯 WAV 头与重采样逻辑可直接在 JVM 单测覆盖。
 */
object WavConverter {

    private const val TIMEOUT_US = 100_000L

    /**
     * 解码 m4a 并输出 16 kHz / 16 bit / 单声道 PCM WAV。
     *
     * 调用方负责在识别结束后删除返回的临时 WAV；超 8 MiB 时直接失败不上传。
     *
     * @param source 聊天页录下的 m4a 文件
     * @return 同目录下的临时 WAV 文件
     */
    fun m4aToPcmWav(source: File): File {
        val mono = decodeMonoPcm(source)
        val pcm16 = resampleMono(mono.first, mono.second, OnlineAsrRules.WAV_SAMPLE_RATE)
        val pcmBytes = pcm16.size * 2
        if (44L + pcmBytes > OnlineAsrRules.MAX_WAV_BYTES) {
            throw OnlineTranscriber.TranscribeException(413, "语音太长了，请缩短后再试")
        }
        val out = File(source.parentFile, "asr_${source.nameWithoutExtension}.wav")
        FileOutputStream(out).use { fos ->
            fos.write(wavHeader(pcmBytes, OnlineAsrRules.WAV_SAMPLE_RATE))
            val buf = ByteBuffer.allocate(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
            for (s in pcm16) buf.putShort(s)
            fos.write(buf.array())
        }
        return out
    }

    /** 构造 44 字节标准 RIFF/WAVE PCM 头。 */
    fun wavHeader(
        pcmBytes: Int,
        sampleRate: Int = OnlineAsrRules.WAV_SAMPLE_RATE,
        channels: Int = 1,
        bitsPerSample: Int = 16,
    ): ByteArray {
        require(pcmBytes >= 0) { "PCM 字节数不能为负" }
        val byteRate = sampleRate * channels * (bitsPerSample / 8)
        val blockAlign = channels * (bitsPerSample / 8)
        val buf = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray(Charsets.US_ASCII))
        buf.putInt(36 + pcmBytes)
        buf.put("WAVE".toByteArray(Charsets.US_ASCII))
        buf.put("fmt ".toByteArray(Charsets.US_ASCII))
        buf.putInt(16)
        buf.putShort(1) // PCM
        buf.putShort(channels.toShort())
        buf.putInt(sampleRate)
        buf.putInt(byteRate)
        buf.putShort(blockAlign.toShort())
        buf.putShort(bitsPerSample.toShort())
        buf.put("data".toByteArray(Charsets.US_ASCII))
        buf.putInt(pcmBytes)
        return buf.array()
    }

    /**
     * 单声道线性插值重采样。
     *
     * @param src 源单声道采样
     * @param srcRate 源采样率
     * @param dstRate 目标采样率
     * @return 目标采样率的单声道采样
     */
    fun resampleMono(
        src: ShortArray,
        srcRate: Int,
        dstRate: Int = OnlineAsrRules.WAV_SAMPLE_RATE,
    ): ShortArray {
        require(srcRate > 0 && dstRate > 0) { "采样率必须为正" }
        if (src.isEmpty() || srcRate == dstRate) return src.copyOf()
        val dstSize = (src.size.toLong() * dstRate / srcRate).toInt()
        val out = ShortArray(dstSize)
        val last = src.size - 1
        var i = 0
        while (i < dstSize) {
            val pos = i.toDouble() * srcRate / dstRate
            val idx = min(pos.toInt(), last)
            val frac = pos - idx
            val a = src[idx].toDouble()
            val b = src[min(idx + 1, last)].toDouble()
            out[i] = (a + (b - a) * frac).roundToInt().coerceIn(-32768, 32767).toShort()
            i++
        }
        return out
    }

    // ---- 解码实现 ----
    /**
     * 用 MediaExtractor + MediaCodec 解 AAC，混合多声道得到单声道 PCM 与源采样率。
     *
     * 语音识别转 WAV 与语音气泡波形（[VoiceWaveLoader]）共用这一条解码路径。
     */
    fun decodeMonoPcm(source: File): Pair<ShortArray, Int> {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            extractor.setDataSource(source.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull { i ->
                extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                    .startsWith("audio/")
            } ?: throw OnlineTranscriber.TranscribeException(400, "音频格式不支持，请重试")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            val srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            val floatPcm = format.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT

            val dec = MediaCodec.createDecoderByType(mime)
            codec = dec
            // AAC 解码器输出标准 PCM，configure 传 null surface
            dec.configure(format, null, null, 0)
            dec.start()

            val pcm = ShortBufferBuilder()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val inIndex = dec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIndex >= 0) {
                        val buf = dec.getInputBuffer(inIndex) ?: break
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            dec.queueInputBuffer(
                                inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputDone = true
                        } else {
                            dec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIndex = dec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ||
                    outIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED
                ) {
                    continue
                }
                if (outIndex < 0) continue
                if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    val buf = dec.getOutputBuffer(outIndex)
                    if (buf != null) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        buf.order(ByteOrder.LITTLE_ENDIAN)
                        if (floatPcm) {
                            val fb = buf.asFloatBuffer()
                            val frames = fb.remaining() / channels
                            for (f in 0 until frames) {
                                var sum = 0.0
                                var c = 0
                                while (c < channels) {
                                    sum += fb.get(f * channels + c).toDouble()
                                    c++
                                }
                                val avg = (sum / channels * 32767.0)
                                    .roundToInt().coerceIn(-32768, 32767).toShort()
                                pcm.add(avg)
                            }
                        } else {
                            val sb = buf.asShortBuffer()
                            val frames = sb.remaining() / channels
                            for (f in 0 until frames) {
                                var sum = 0
                                var c = 0
                                while (c < channels) {
                                    sum += sb.get(f * channels + c).toInt()
                                    c++
                                }
                                pcm.add((sum / channels).coerceIn(-32768, 32767).toShort())
                            }
                        }
                    }
                }
                dec.releaseOutputBuffer(outIndex, false)
                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    outputDone = true
                }
            }
            if (pcm.size == 0) {
                throw OnlineTranscriber.TranscribeException(400, "没听到声音，按住再试一次")
            }
            pcm.toArray() to srcRate
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    /** 解码过程的单声道采样缓冲，按倍增扩容，避免装箱 Short 列表占内存。 */
    private class ShortBufferBuilder {
        private var data = ShortArray(4096)
        private var count = 0

        /** 追加一个采样，容量不足时倍增扩容。 */
        fun add(value: Short) {
            if (count == data.size) data = data.copyOf(data.size * 2)
            data[count++] = value
        }

        val size: Int get() = count

        /** 导出为紧凑数组；空缓冲返回长度为 1 的空数组，避免调用方除零。 */
        fun toArray(): ShortArray = data.copyOf(max(count, 1))
    }
}
