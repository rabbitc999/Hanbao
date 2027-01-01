package com.rabbitc.hanbao.core.voice

import android.os.Handler
import android.os.Looper
import android.util.LruCache
import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.core.data.db.VoiceWaveformEntity
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.Executors

/**
 * 历史语音气泡的 FFT 波形加载器。
 *
 * 气泡绑定发生在主线程，解码 m4a → PCM → 分段 FFT 不能放在主线程：
 * 这里按路径 + 柱数做内存缓存，首次在单线程后台解码，结果回主线程回调。
 * 算好的柱值同时写入数据库 `voice_waveforms`（传了 [AppDatabase] 时），
 * 下次打开聊天/重进页面直接读库出波形，不再重复解码 m4a。
 * 解码失败（文件被清理 / 坏文件）回调空数组，气泡退回占位波形。
 */
object VoiceWaveLoader {

    // ---- 缓存与后台线程 ----
    /** 缓存条目上限：一条语音一条柱数组，滚动来回翻也不会重复解码。 */
    private const val CACHE_ENTRIES = 64

    private val cache = object : LruCache<String, FloatArray>(CACHE_ENTRIES) {}

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "voice-wave-loader").apply { isDaemon = true }
    }

    private val main = Handler(Looper.getMainLooper())

    // ---- 波形读取入口 ----
    /**
     * 取一条语音的波形柱。
     *
     * @param path 语音文件路径
     * @param bars 柱数（与 [VoiceSpectrum.BAR_COUNT] 对齐）
     * @param db 数据库，用于读写 `voice_waveforms` 波形缓存；null 时退回纯内存 + 现算
     * @param onReady 主线程回调；读取失败时为空数组
     */
    fun request(
        path: String,
        bars: Int,
        db: AppDatabase? = null,
        onReady: (FloatArray) -> Unit,
    ) {
        val key = "$path|$bars"
        cache.get(key)?.let {
            onReady(it)
            return
        }
        executor.execute {
            // 先查库：命中直接回主线程，省掉一次解码 + 分段 FFT
            val stored = db?.let { d ->
                runBlocking { runCatching { d.voiceWaveformDao().get(path) }.getOrNull() }
            }?.takeIf { it.bars == bars }?.let { VoiceWaveformCodec.decode(it.data, bars) }
            if (stored != null) {
                cache.put(key, stored)
                main.post { onReady(stored) }
                return@execute
            }
            val result = runCatching {
                val (pcm, rate) = WavConverter.decodeMonoPcm(File(path))
                VoiceSpectrum.envelopeBars(pcm, rate, bars)
            }.getOrNull()
            if (result != null) {
                cache.put(key, result)
                db?.let { d ->
                    runBlocking {
                        runCatching {
                            d.voiceWaveformDao().put(
                                VoiceWaveformEntity(
                                    path = path,
                                    bars = bars,
                                    data = VoiceWaveformCodec.encode(result),
                                ),
                            )
                        }
                    }
                }
            }
            main.post { onReady(result ?: FloatArray(0)) }
        }
    }
}
