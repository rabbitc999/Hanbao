package com.rabbitc.hanbao.core.local

import android.content.Context
import com.rabbitc.hanbao.core.voice.ModelDownloadException
import com.rabbitc.hanbao.core.voice.ModelFileDownloader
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
import java.util.concurrent.atomic.AtomicLong

/** 本机大模型档位的下载状态。 */
sealed interface LocalModelState {
    /** 没有进行中的下载；已下载与否由 [LocalModelCatalog.isReady] 按文件判断。 */
    data object Idle : LocalModelState

    /** 正在下载某个档位；[downloadedBytes] 与 [totalBytes] 都以全部文件合计为口径。 */
    data class Downloading(
        val modelId: String,
        val downloadedBytes: Long,
        val totalBytes: Long,
    ) : LocalModelState {
        /** 0 到 100 的整数进度。 */
        val percent: Int
            get() = if (totalBytes > 0) {
                ((downloadedBytes * 100) / totalBytes).toInt().coerceIn(0, 100)
            } else {
                0
            }
    }

    /** 某档位刚刚下载完成（一次性事件，页面收到后按文件复核）。 */
    data class Ready(val modelId: String) : LocalModelState

    /** 某档位下载失败，[message] 直接展示在档位卡片上。 */
    data class Failed(val modelId: String, val message: String) : LocalModelState
}

/**
 * 本机大模型档位下载器，进程内单例。
 *
 * 同一时刻只下一个档位（手机带宽与存储都有限，多任务并发只会互相拖慢）；
 * 离开本机模型页后下载继续，回到页面重新订阅 [state] 就能接上进度。
 * 每个分片先写 .part，按 Range 断点续传，字节数与 SHA-256 校验通过后才改名成正式文件。
 * 单文件下载与校验细节复用本地语音的 [ModelFileDownloader]。
 */
object LocalModelDownloader {

    // ---- 状态与并发 ----
    private val _state = MutableStateFlow<LocalModelState>(LocalModelState.Idle)

    /** 当前下载状态，供本机模型页订阅。 */
    val state: StateFlow<LocalModelState> = _state.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val session = AtomicLong(0)
    private var job: Job? = null
    private var activeId: String? = null
    private val downloader = ModelFileDownloader()

    // ---- 对外操作 ----
    /** 页面回到前台时调用：没有下载任务时把一次性事件（Ready）归位，失败提示保留。 */
    fun refresh() {
        if (job?.isActive == true) return
        when (_state.value) {
            is LocalModelState.Downloading, is LocalModelState.Failed -> Unit
            else -> _state.value = LocalModelState.Idle
        }
    }

    /**
     * 开始或继续下载某个档位。
     *
     * 重复点击不会并发下载；已在就绪状态时直接返回。下载前先校验可用空间，
     * 空间不够直接失败并说明需要多少，避免下到一半才写满存储。
     */
    fun download(context: Context, spec: LocalModelSpec) {
        if (job?.isActive == true) return
        val app = context.applicationContext
        if (EmbeddedModels.isLocked(app, spec.id)) {
            // 嵌入档位不走网络下载；文件缺失时从 APK 重新释放。
            EmbeddedModelInstaller.ensureInstalled(app)
            return
        }
        if (LocalModelCatalog.isReady(app, spec)) {
            if (_state.value !is LocalModelState.Downloading) _state.value = LocalModelState.Idle
            return
        }
        val token = session.incrementAndGet()
        activeId = spec.id
        job = scope.launch { runDownload(app, spec, token) }
    }

    /** 取消进行中的下载；已落盘的 .part 保留，下次继续断点续传。 */
    fun cancel() {
        session.incrementAndGet()
        downloader.cancel()
        job?.cancel()
        job = null
        activeId = null
        if (_state.value is LocalModelState.Downloading) _state.value = LocalModelState.Idle
    }

    /** 删除已下载的档位与残留的 .part；正在下载它时先取消；构建期嵌入的档位拒绝删除。 */
    fun delete(context: Context, spec: LocalModelSpec) {
        if (EmbeddedModels.isLocked(context.applicationContext, spec.id)) return
        if (activeId == spec.id) cancel()
        LocalModelCatalog.delete(context.applicationContext, spec)
        if (_state.value is LocalModelState.Downloading) return
        _state.value = LocalModelState.Idle
    }

    // ---- 下载流程 ----
    /** 顺序下载档位的全部分片；只有本次会话仍是最新时才能发布状态。 */
    private suspend fun runDownload(context: Context, spec: LocalModelSpec, token: Long) {
        val dir = LocalModelCatalog.dir(context, spec)
        if (!dir.isDirectory && !dir.mkdirs()) {
            finish(token, LocalModelState.Failed(spec.id, "无法创建本地文件目录，请检查存储空间"))
            return
        }
        val required = spec.totalBytes + RESERVE_BYTES
        if (dir.usableSpace < required) {
            finish(
                token,
                LocalModelState.Failed(
                    spec.id,
                    "存储空间不足，至少需要约 ${LocalModelCatalog.formatBytes(required)} 可用空间",
                ),
            )
            return
        }
        try {
            val total = spec.totalBytes
            var base = 0L
            for (file in spec.files) {
                val offset = base
                downloader.fetch(
                    urls = LocalModelCatalog.downloadUrls(spec, file),
                    target = LocalModelCatalog.file(context, spec, file),
                    expectedBytes = file.bytes,
                    expectedSha256 = file.sha256,
                    resume = true,
                ) { written ->
                    publish(
                        token,
                        LocalModelState.Downloading(
                            modelId = spec.id,
                            downloadedBytes = (offset + written).coerceAtMost(total),
                            totalBytes = total,
                        ),
                    )
                }
                base += file.bytes
            }
            finish(token, LocalModelState.Ready(spec.id))
        } catch (e: CancellationException) {
            finish(token, LocalModelState.Idle)
            throw e
        } catch (e: ModelDownloadException) {
            finish(token, LocalModelState.Failed(spec.id, e.message ?: "下载失败，请稍后重试"))
        } catch (_: Throwable) {
            // 用户取消时底层读流会先抛 IOException，协程已取消就不再报失败
            if (!currentCoroutineContext().isActive) {
                finish(token, LocalModelState.Idle)
            } else {
                finish(token, LocalModelState.Failed(spec.id, "下载失败，请检查网络后重试"))
            }
        }
    }

    /** 发布中间进度；只有当前会话仍有效才更新，避免取消后旧协程覆盖新下载。 */
    private fun publish(token: Long, state: LocalModelState) {
        if (session.get() == token) _state.value = state
    }

    /** 发布终态并释放任务占用；仅当前会话有效时才改状态。 */
    private fun finish(token: Long, state: LocalModelState) {
        if (session.get() != token) return
        activeId = null
        job = null
        _state.value = state
    }

    // ---- 常量 ----
    /** 下载后还要留一点余量给系统与后续运行，不然刚好写满存储。 */
    private const val RESERVE_BYTES = 128L * 1024 * 1024
}
