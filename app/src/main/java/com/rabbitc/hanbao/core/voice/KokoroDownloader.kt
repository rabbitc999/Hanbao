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

/** 本地语音合成模型包的下载状态。 */
sealed interface LocalTtsState {
    /** 未下载或下载已取消；残留的 .part 文件保留，下次可断点续传。 */
    data object NotDownloaded : LocalTtsState

    /** 正在下载；[downloadedBytes] 与 [totalBytes] 都以全部 16 个模型文件为口径。 */
    data class Downloading(val downloadedBytes: Long, val totalBytes: Long) : LocalTtsState {
        /** 0 到 100 的整数进度，用于卡片徽标与进度条。 */
        val percent: Int
            get() = if (totalBytes > 0) {
                ((downloadedBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
            } else {
                0
            }
    }

    /** 16 个模型文件全部就绪，可以离线合成。 */
    data object Ready : LocalTtsState

    /** 下载失败，[message] 直接展示在卡片说明行。 */
    data class Failed(val message: String) : LocalTtsState
}

/**
 * 本地语音合成模型包（Kokoro 中文子集）下载器，进程内单例。
 *
 * 与 [SenseVoiceDownloader] 结构一致但状态与作用域各自独立，允许两个模型同时下载。
 * 下载协程跑在独立的 IO 作用域：离开伙伴能力页后继续，回到页面重新订阅 [state] 接上进度。
 * 逐个文件走 [ModelFileDownloader]：.part 断点续传、大小与 SHA-256 校验通过后改名；
 * 已就绪的旧文件直接跳过，小文件先下、大权重放最后。
 */
object KokoroDownloader {

    // ---- 状态与并发 ----
    private val _state = MutableStateFlow<LocalTtsState>(LocalTtsState.NotDownloaded)

    /** 当前下载状态，供伙伴能力页卡片订阅。 */
    val state: StateFlow<LocalTtsState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val session = AtomicLong(0)
    private var job: Job? = null
    private val downloader = ModelFileDownloader()

    // ---- 对外操作 ----
    /**
     * 按本机文件刷新状态。
     *
     * 页面回到前台调用；下载进行中不改写状态，保留上一次失败提示，
     * 只有文件齐全或确实未下载时才切换状态。
     *
     * @param context 任意 Context，内部只用 applicationContext 对应的文件目录
     */
    fun refresh(context: Context) {
        if (job?.isActive == true) return
        _state.value = when {
            KokoroModel.isReady(context) -> LocalTtsState.Ready
            _state.value is LocalTtsState.Failed -> _state.value
            else -> LocalTtsState.NotDownloaded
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
        if (EmbeddedModels.isLocked(app, "kokoro")) {
            // 嵌入语音包不走网络下载；文件缺失时从 APK 重新释放
            EmbeddedModelInstaller.ensureInstalled(app)
            refresh(app)
            return
        }
        if (KokoroModel.isReady(app)) {
            _state.value = LocalTtsState.Ready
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
        if (_state.value is LocalTtsState.Downloading) _state.value = LocalTtsState.NotDownloaded
    }

    /** 删除已下载的模型与残留的 .part；进行中的下载会先取消。 */
    fun delete(context: Context) {
        if (EmbeddedModels.isLocked(context.applicationContext, "kokoro")) return
        session.incrementAndGet()
        downloader.cancel()
        job?.cancel()
        job = null
        KokoroModel.delete(context.applicationContext)
        _state.value = LocalTtsState.NotDownloaded
    }

    // ---- 下载流程 ----
    /** 按清单顺序逐文件下载；只有本次会话仍是最新时才能发布状态。 */
    private suspend fun runDownload(context: Context, token: Long) {
        val dir = KokoroModel.dir(context)
        if (!dir.isDirectory && !dir.mkdirs()) {
            publish(token, LocalTtsState.Failed("无法创建本地文件目录，请检查存储空间"))
            return
        }
        val total = KokoroModel.TOTAL_BYTES
        val required = total + RESERVE_BYTES
        if (dir.usableSpace < required) {
            publish(
                token,
                LocalTtsState.Failed("存储空间不足，至少需要约 ${required / 1_000_000} MB 可用空间"),
            )
            return
        }
        try {
            var completed = 0L
            for (spec in KokoroModel.FILES) {
                val target = File(dir, spec.path)
                if (target.isFile && target.length() == spec.bytes) {
                    completed += spec.bytes
                    publish(token, LocalTtsState.Downloading(completed.coerceAtMost(total), total))
                    continue
                }
                val base = completed
                downloader.fetch(
                    urls = KokoroModel.urlsFor(spec),
                    target = target,
                    expectedBytes = spec.bytes,
                    expectedSha256 = spec.sha256,
                    resume = true,
                ) { written ->
                    publish(
                        token,
                        LocalTtsState.Downloading((base + written).coerceAtMost(total), total),
                    )
                }
                completed += spec.bytes
                publish(token, LocalTtsState.Downloading(completed.coerceAtMost(total), total))
            }
            publish(token, LocalTtsState.Ready)
        } catch (e: CancellationException) {
            publish(token, LocalTtsState.NotDownloaded)
            throw e
        } catch (e: ModelDownloadException) {
            publish(token, LocalTtsState.Failed(e.message ?: "下载失败，请稍后重试"))
        } catch (_: Throwable) {
            // 用户取消时底层读流会先抛 IOException，协程已取消就不再报失败
            if (!currentCoroutineContext().isActive) {
                publish(token, LocalTtsState.NotDownloaded)
            } else {
                publish(token, LocalTtsState.Failed("下载失败，请检查网络后重试"))
            }
        }
    }

    /** 只有当前会话仍有效才更新状态，避免取消后旧协程的回调覆盖新下载。 */
    private fun publish(token: Long, state: LocalTtsState) {
        if (session.get() == token) _state.value = state
    }

    // ---- 常量 ----
    private const val RESERVE_BYTES = 32L * 1024 * 1024
}
