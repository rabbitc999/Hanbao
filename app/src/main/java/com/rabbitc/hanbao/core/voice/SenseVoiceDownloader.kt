package com.rabbitc.hanbao.core.voice

import android.content.Context
import com.rabbitc.hanbao.core.local.EmbeddedModelInstaller
import com.rabbitc.hanbao.core.local.EmbeddedModels
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/** 本地语音识别模型包的下载状态。 */
sealed interface LocalAsrState {
    /** 未下载或下载已取消；残留的 .part 文件保留，下次可断点续传。 */
    data object NotDownloaded : LocalAsrState

    /** 正在下载；[downloadedBytes] 与 [totalBytes] 都以模型加词表的全量为口径。 */
    data class Downloading(val downloadedBytes: Long, val totalBytes: Long) : LocalAsrState {
        /** 0 到 100 的整数进度，用于卡片徽标与进度条。 */
        val percent: Int
            get() = if (totalBytes > 0) {
                ((downloadedBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
            } else {
                0
            }
    }

    /** 模型与词表都已就绪，可以离线识别。 */
    data object Ready : LocalAsrState

    /** 下载失败，[message] 直接展示在卡片说明行。 */
    data class Failed(val message: String) : LocalAsrState
}

/**
 * 本地语音识别模型包下载器，进程内单例。
 *
 * 下载协程跑在独立的 IO 作用域：用户离开伙伴能力页后下载继续，回到页面重新订阅
 * [state] 就能接上进度。模型权重支持 Range 断点续传，词表体积小每次整份重下；
 * 落盘前先写 .part，校验大小与 SHA-256 通过后才改名成正式文件，避免半截模型被当成可用。
 * 单文件下载与校验细节由 [ModelFileDownloader] 提供。
 */
object SenseVoiceDownloader {

    // ---- 状态与并发 ----
    private val _state = MutableStateFlow<LocalAsrState>(LocalAsrState.NotDownloaded)

    /** 当前下载状态，供伙伴能力页卡片订阅。 */
    val state: StateFlow<LocalAsrState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val session = AtomicLong(0)
    private var job: Job? = null
    private val downloader = ModelFileDownloader()

    // ---- 对外操作 ----
    /**
     * 按本机文件刷新状态。
     *
     * 页面每次回到前台调用；下载进行中不改写状态，保留上一次的失败提示，
     * 只有文件齐全或确实未下载时才切换状态。
     *
     * @param context 任意 Context，内部只用 applicationContext 对应的文件目录
     */
    fun refresh(context: Context) {
        if (job?.isActive == true) return
        _state.value = when {
            SenseVoiceModel.isReady(context) -> LocalAsrState.Ready
            _state.value is LocalAsrState.Failed -> _state.value
            else -> LocalAsrState.NotDownloaded
        }
    }

    /**
     * 开始或继续下载模型包。
     *
     * 重复点击不会并发下载；已在就绪状态时直接返回。
     *
     * @param context 任意 Context，下载过程只持有 applicationContext
     */
    fun download(context: Context) {
        if (job?.isActive == true) return
        val app = context.applicationContext
        if (EmbeddedModels.isLocked(app, "sensevoice")) {
            // 嵌入语音包不走网络下载；文件缺失时从 APK 重新释放
            EmbeddedModelInstaller.ensureInstalled(app)
            refresh(app)
            return
        }
        if (SenseVoiceModel.isReady(app)) {
            _state.value = LocalAsrState.Ready
            return
        }
        val token = session.incrementAndGet()
        job = scope.launch { runDownload(app, token) }
    }

    /** 取消进行中的下载；已落盘的 .part 保留，下次继续断点续传。 */
    fun cancel() {
        session.incrementAndGet()
        downloader.cancel()
        job?.cancel()
        job = null
        if (_state.value is LocalAsrState.Downloading) _state.value = LocalAsrState.NotDownloaded
    }

    /** 删除已下载的模型与残留的 .part；进行中的下载会先取消。 */
    fun delete(context: Context) {
        if (EmbeddedModels.isLocked(context.applicationContext, "sensevoice")) return
        session.incrementAndGet()
        downloader.cancel()
        job?.cancel()
        job = null
        SenseVoiceModel.delete(context.applicationContext)
        _state.value = LocalAsrState.NotDownloaded
    }

    // ---- 下载流程 ----
    /** 顺序下载词表与模型；只有本次会话仍是最新时才能发布状态。 */
    private suspend fun runDownload(context: Context, token: Long) {
        val dir = SenseVoiceModel.dir(context)
        if (!dir.isDirectory && !dir.mkdirs()) {
            publish(token, LocalAsrState.Failed("无法创建本地文件目录，请检查存储空间"))
            return
        }
        val required = SenseVoiceModel.TOTAL_BYTES + RESERVE_BYTES
        if (dir.usableSpace < required) {
            publish(
                token,
                LocalAsrState.Failed("存储空间不足，至少需要约 ${required / 1_000_000} MB 可用空间"),
            )
            return
        }
        try {
            val total = SenseVoiceModel.TOTAL_BYTES
            // 词表体积很小，每次整份重下；模型走 Range 续传
            downloader.fetch(
                urls = SenseVoiceModel.TOKENS_URLS,
                target = File(dir, SenseVoiceModel.TOKENS_NAME),
                expectedBytes = SenseVoiceModel.TOKENS_BYTES,
                expectedSha256 = SenseVoiceModel.TOKENS_SHA256,
                resume = false,
            ) { written ->
                publish(
                    token,
                    LocalAsrState.Downloading(
                        downloadedBytes = written.coerceAtMost(SenseVoiceModel.TOKENS_BYTES),
                        totalBytes = total,
                    ),
                )
            }
            downloader.fetch(
                urls = SenseVoiceModel.MODEL_URLS,
                target = File(dir, SenseVoiceModel.MODEL_NAME),
                expectedBytes = SenseVoiceModel.MODEL_BYTES,
                expectedSha256 = SenseVoiceModel.MODEL_SHA256,
                resume = true,
            ) { written ->
                publish(
                    token,
                    LocalAsrState.Downloading(
                        downloadedBytes = (SenseVoiceModel.TOKENS_BYTES + written).coerceAtMost(total),
                        totalBytes = total,
                    ),
                )
            }
            publish(token, LocalAsrState.Ready)
        } catch (e: CancellationException) {
            publish(token, LocalAsrState.NotDownloaded)
            throw e
        } catch (e: ModelDownloadException) {
            publish(token, LocalAsrState.Failed(e.message ?: "下载失败，请稍后重试"))
        } catch (_: Throwable) {
            // 用户取消时底层读流会先抛 IOException，协程已取消就不再报失败
            if (!currentCoroutineContext().isActive) {
                publish(token, LocalAsrState.NotDownloaded)
            } else {
                publish(token, LocalAsrState.Failed("下载失败，请检查网络后重试"))
            }
        }
    }

    /** 只有当前会话仍有效才更新状态，避免取消后旧协程的回调覆盖新下载。 */
    private fun publish(token: Long, state: LocalAsrState) {
        if (session.get() == token) _state.value = state
    }

    // ---- 常量 ----
    private const val RESERVE_BYTES = 32L * 1024 * 1024
}
