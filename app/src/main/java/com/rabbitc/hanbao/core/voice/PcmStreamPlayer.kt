package com.rabbitc.hanbao.core.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * 单条 AudioTrack 连续播放多段浮点采样。
 *
 * 本地合成按句产出音频，逐句新建播放器会在每句开头重新起播并留下可感知的空档；
 * 这里只在首句建一条 AudioTrack，后续句子裁掉首尾静音后直接续写，句间由调用方
 * 用极短的过渡段衔接。播完用播放头位置收尾，不按缓冲区大小固定多等。
 */
internal class PcmStreamPlayer(private val sampleRate: Int) {

    // ---- 播放状态 ----
    private val playing = AtomicBoolean(false)
    private val released = AtomicBoolean(false)
    private var track: AudioTrack? = null
    private var startedAt = 0L
    private var totalFrames = 0L

    val isPlaying: Boolean get() = playing.get()

    // ---- 播放生命周期 ----
    /** 创建并启动 AudioTrack；失败返回 false。 */
    fun start(): Boolean {
        if (released.get()) return false
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) return false
        val bufferSize = maxOf(minBuffer * 4, 16_384)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val at = runCatching {
            AudioTrack(attrs, format, bufferSize, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE)
        }.getOrNull() ?: return false
        if (at.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { at.release() }
            return false
        }
        track = at
        playing.set(true)
        val started = runCatching {
            at.play()
            true
        }.getOrDefault(false)
        if (!started) {
            playing.set(false)
            close()
            return false
        }
        startedAt = SystemClock.elapsedRealtime()
        return true
    }

    /** 写入一段浮点采样并等待缓冲腾出空间；被停止或写入失败返回 false。 */
    fun write(samples: FloatArray): Boolean {
        if (samples.isEmpty()) return playing.get()
        if (!playing.get()) return false
        val at = track ?: return false
        val bytes = floatToPcm16(samples)
        var offset = 0
        while (offset < bytes.size) {
            if (!playing.get()) return false
            val written = runCatching { at.write(bytes, offset, bytes.size - offset) }.getOrDefault(-1)
            if (written <= 0) return false
            offset += written
        }
        totalFrames += samples.size
        return true
    }

    /** 等播放头把已写入的帧播完；带安全超时，避免个别设备播放头不前进时卡死收尾。 */
    suspend fun awaitDrained() {
        val at = track ?: return
        if (totalFrames <= 0) return
        val deadline = startedAt + totalFrames * 1000L / sampleRate + 800L
        while (playing.get()) {
            val head = runCatching { at.playbackHeadPosition }.getOrDefault(0)
            if (head >= totalFrames) break
            if (SystemClock.elapsedRealtime() >= deadline) break
            delay(10L)
        }
    }

    /** 立即停止并释放；可重复调用。 */
    fun close() {
        playing.set(false)
        if (!released.compareAndSet(false, true)) return
        val at = track
        track = null
        runCatching { at?.stop() }
        runCatching { at?.release() }
    }
}

// ---- 浮点采样转换 ----
/** 浮点采样转小端序 PCM16 字节；先夹到 [-1, 1] 再取整，避免爆音。 */
internal fun floatToPcm16(samples: FloatArray): ByteArray {
    val bytes = ByteArray(samples.size * 2)
    var index = 0
    for (sample in samples) {
        val value = (sample.coerceIn(-1f, 1f) * 32767f).roundToInt()
        bytes[index++] = (value and 0xFF).toByte()
        bytes[index++] = ((value shr 8) and 0xFF).toByte()
    }
    return bytes
}
