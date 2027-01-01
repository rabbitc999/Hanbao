package com.rabbitc.hanbao.core.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

// ---- PCM 数据模型与 WAV 头解析 ----
/** 从 WAV 里解析出的裸 PCM16 数据。 */
data class WavPcm(
    val sampleRate: Int,
    val channelCount: Int,
    val pcm: ByteArray,
)

/**
 * WAV 头解析：自己遍历 RIFF chunk，不信任头里声明的 data 长度。
 *
 * 部分在线合成服务边合成边返回音频，RIFF / data 长度是占位值或与实际字节数不符，
 * Android MediaPlayer 的 NuPlayer 会直接报 unsupported；这里按文件实际可用字节读取 PCM，
 * 再交给 [PcmWavPlayer] 用 AudioTrack 播放。只接受 16 位线性 PCM，其余格式返回 null 交回 MediaPlayer。
 */
object WavPcmDecoder {

    /** 解析成功返回 PCM；不是 16 位 PCM 或头损坏返回 null。 */
    fun decode(bytes: ByteArray): WavPcm? {
        if (!TtsProtocolCodec.isWav(bytes) || bytes.size < 44) return null
        var pos = 12
        var audioFormat = -1
        var channels = -1
        var sampleRate = -1
        var bits = -1
        var dataStart = -1
        var declaredSize = -1
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val size = bytes.leInt(pos + 4)
            val body = pos + 8
            when (id) {
                "fmt " -> {
                    if (body + 16 > bytes.size) return null
                    audioFormat = bytes.leShort(body)
                    channels = bytes.leShort(body + 2)
                    sampleRate = bytes.leInt(body + 4)
                    bits = bytes.leShort(body + 14)
                }

                "data" -> {
                    dataStart = body
                    declaredSize = size
                }
            }
            if (dataStart >= 0) break
            val next = body + size + (size and 1)
            if (next <= pos) return null
            pos = next
        }
        if (audioFormat != 1 || channels !in 1..2 || sampleRate !in 8_000..48_000 || bits != 16) {
            return null
        }
        if (dataStart < 0 || dataStart >= bytes.size) return null
        val available = bytes.size - dataStart
        val length = if (declaredSize > 0 && declaredSize <= available) declaredSize else available
        if (length < 4) return null
        return WavPcm(sampleRate, channels, bytes.copyOfRange(dataStart, dataStart + length))
    }

    /** 按小端序读取 16 位无符号整数。 */
    private fun ByteArray.leShort(index: Int): Int =
        (this[index].toInt() and 0xFF) or ((this[index + 1].toInt() and 0xFF) shl 8)

    /** 按小端序读取 32 位整数。 */
    private fun ByteArray.leInt(index: Int): Int =
        leShort(index) or (leShort(index + 2) shl 16)
}

/** 用 AudioTrack 直接播 PCM16，播完或 stop 时恰好回调一次 onDone。 */
class PcmWavPlayer {

    // ---- 播放状态 ----
    private val scope = MainScope()
    private val doneOnce = AtomicBoolean(false)
    private var track: AudioTrack? = null
    private var playing = false
    private var pendingDone: (() -> Unit)? = null

    /** 当前是否处于播放中；停止或播放结束后为 false。 */
    val isPlaying: Boolean get() = playing

    // ---- 播放入口 ----
    /**
     * 播放 WAV 文件里的 PCM；文件不是可直播的 PCM16 时返回 false，由调用方回退 MediaPlayer。
     * @param file 缓存的 WAV 文件
     * @param onDone 播放结束或中断后的回调
     */
    fun play(file: File, onDone: () -> Unit): Boolean {
        val decoded = runCatching { WavPcmDecoder.decode(file.readBytes()) }.getOrNull() ?: return false
        Log.i("TtsAudio", "pcm rate=${decoded.sampleRate} ch=${decoded.channelCount} bytes=${decoded.pcm.size}")
        doneOnce.set(false)
        pendingDone = onDone
        val channelConfig = if (decoded.channelCount == 1) {
            AudioFormat.CHANNEL_OUT_MONO
        } else {
            AudioFormat.CHANNEL_OUT_STEREO
        }
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(decoded.sampleRate)
            .setChannelMask(channelConfig)
            .build()
        val minBuffer = AudioTrack.getMinBufferSize(
            decoded.sampleRate,
            channelConfig,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) return false
        val bufferSize = maxOf(minBuffer, 8_192)
        val at = runCatching {
            AudioTrack(attrs, format, bufferSize, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE)
        }.getOrNull() ?: return false
        track = at
        playing = true
        at.play()
        val playStartedAt = SystemClock.elapsedRealtime()
        scope.launch(Dispatchers.IO) {
            val bytesPerFrame = decoded.channelCount * 2
            val totalFrames = decoded.pcm.size / bytesPerFrame
            runCatching {
                var offset = 0
                val chunk = ByteArray(bufferSize)
                while (offset < decoded.pcm.size && playing) {
                    val size = minOf(chunk.size, decoded.pcm.size - offset)
                    System.arraycopy(decoded.pcm, offset, chunk, 0, size)
                    val written = at.write(chunk, 0, size)
                    if (written <= 0) break
                    offset += written
                }
                // 以播放头位置判断是否播完：缓冲区写完后真正剩下的音频通常远小于缓冲区，
                // 按缓冲区大小固定多等会在每段句末凭空添出两百多毫秒空白。
                if (offset >= decoded.pcm.size && playing) {
                    val deadline = playStartedAt + totalFrames * 1000L / decoded.sampleRate + 600L
                    while (playing) {
                        val head = runCatching { at.playbackHeadPosition }.getOrDefault(0)
                        if (head >= totalFrames) break
                        if (SystemClock.elapsedRealtime() >= deadline) break
                        delay(10L)
                    }
                }
            }
            withContext(Dispatchers.Main) {
                playing = false
                release()
                complete()
            }
        }
        return true
    }

    // ---- 停止与销毁 ----
    /** 立即停止并释放；onDone 恰好回调一次。 */
    fun stop() {
        playing = false
        release()
        complete()
    }

    /** 页面销毁时调用，取消后台写入协程。 */
    fun destroy() {
        stop()
        scope.cancel()
    }

    // ---- 回调与资源释放 ----
    /** 保证播放结束回调恰好触发一次。 */
    private fun complete() {
        val cb = pendingDone
        pendingDone = null
        if (doneOnce.compareAndSet(false, true)) cb?.invoke()
    }

    /** 释放 AudioTrack，吞掉重复释放的异常。 */
    private fun release() {
        runCatching { track?.stop() }
        runCatching { track?.release() }
        track = null
    }
}
