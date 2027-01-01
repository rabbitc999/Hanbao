package com.rabbitc.hanbao.core.local

import android.content.Context
import android.util.Log
import com.rabbitc.hanbao.core.ai.AiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 本机大模型的进程级运行时：持有 llama.cpp 句柄，串行化加载、生成与释放。
 *
 * 单例一把互斥锁：同一时刻只允许一个生成任务（手机 CPU 本来就跑不满并发，
 * 并发只会互相抢核），换模型时先释放旧句柄再加载新模型。
 * 调用方（[LocalLlmClient]）从 IO 线程进来，底下的 JNI 调用是阻塞的；
 * 协程被取消时通过 [LocalLlmNative.nativeStop] 让生成循环尽快退出。
 */
object LocalLlmRuntime {

    // ---- 日志与采样口径 ----
    private const val TAG = "LocalLlm"
    /** 采样参数：温度用角色自己的设置，其余取 Qwen 官方推荐的温和值。 */
    private const val TOP_P = 0.95f
    private const val TOP_K = 40
    private const val REPEAT_PENALTY = 1.1f

    // ---- 进程级状态 ----
    /** Application Context；由 CompanionApp 启动时注入，用于取 nativeLibraryDir。 */
    @Volatile
    private var appContext: Context? = null

    private val mutex = Mutex()

    /** llama.cpp 模型句柄（0 表示未加载）；@Volatile 让取消回调能读到。 */
    @Volatile
    private var handle: Long = 0L
    private var loadedPath: String = ""
    private var loadedCtx: Int = 0
    private var backendReady: Boolean = false

    // ---- 初始化 ----
    /** 应用启动时注入 Context；幂等。 */
    fun install(context: Context) {
        appContext = context.applicationContext
    }

    /** 当前安装包是否带本机大模型运行库；裁剪包（--no-llm / --no-onnx）为 false。 */
    fun isAvailable(): Boolean = LocalLlmNative.available

    /** 底层库目录：APK 解压原生库的位置，CPU 后端各指令集变体都在这里。 */
    private fun libDir(): String = appContext?.applicationInfo?.nativeLibraryDir.orEmpty()

    /**
     * 初始化 llama 后端（只做一次）。
     *
     * 必须在持有 [mutex] 时调用；首次调用顺带打一条系统信息日志，便于排查
     * 某个机型跑得慢是加载了哪个指令集变体。
     */
    private fun ensureBackendLocked() {
        if (backendReady) return
        // 裁剪包不带 llama.cpp 原生库，直接给明确原因，不让 UnsatisfiedLinkError 漏到上层
        if (!LocalLlmNative.available) {
            throw AiException.BadRequest("当前安装包不含本机大模型运行库，请改用完整版安装包")
        }
        LocalLlmNative.nativeInit(libDir())
        backendReady = true
        runCatching { Log.i(TAG, "llama ${LocalLlmNative.nativeSystemInfo()}") }
    }

    // ---- 加载与释放 ----
    /** 释放当前句柄；必须在持有 [mutex] 时调用。 */
    private fun releaseLocked() {
        if (handle != 0L) {
            runCatching { LocalLlmNative.nativeFree(handle) }
            handle = 0L
        }
        loadedPath = ""
        loadedCtx = 0
    }

    /**
     * 确保 [path] 指向的模型已按 [nCtx] 加载；必须在持有 [mutex] 时调用。
     *
     * 同一路径同一上下文长度直接复用；换了路径或长度则释放旧模型重建上下文。
     * 失败返回 false，具体原因在 [LocalLlmNative.nativeLastError]。
     */
    private fun loadLocked(path: String, nCtx: Int): Boolean {
        if (handle != 0L && loadedPath == path && loadedCtx == nCtx) return true
        ensureBackendLocked()
        releaseLocked()
        val threads = defaultThreads()
        val h = LocalLlmNative.nativeLoad(path, nCtx, threads)
        if (h == 0L) return false
        handle = h
        loadedPath = path
        loadedCtx = nCtx
        return true
    }

    /** 生成线程数：取一半核心数（留出小核与系统），夹在 2 到 6 之间。 */
    private fun defaultThreads(): Int {
        val cores = Runtime.getRuntime().availableProcessors()
        return (cores / 2).coerceIn(2, 6)
    }

    // ---- 对外操作 ----
    /**
     * 预加载模型（启用档位后调用），让第一条消息不用等模型加载。
     * 失败只记日志，不抛异常。
     */
    suspend fun preload(path: String, nCtx: Int = LocalModelCatalog.DEFAULT_CONTEXT) {
        if (!LocalLlmNative.available) return
        withContext(Dispatchers.IO) {
            mutex.withLock {
                if (appContext == null) return@withLock
                if (!runCatching { loadLocked(path, nCtx) }.getOrDefault(false)) {
                    Log.w(TAG, "preload failed: ${runCatching { LocalLlmNative.nativeLastError() }.getOrDefault("")}")
                }
            }
        }
    }

    /** 主动释放模型占用的内存（例如用户在模型页删除或切换档位时）。 */
    suspend fun release() {
        withContext(Dispatchers.IO) { mutex.withLock { releaseLocked() } }
    }

    /**
     * 用完整提示词生成一次回复，返回模型原始输出（可能带思考块，清洗交给调用方）。
     *
     * 参数：
     *   - [path] 模型主文件绝对路径；
     *   - [nCtx] 上下文长度；
     *   - [prompt] 已拼好的 ChatML 提示词；
     *   - [maxTokens] 最多生成的 token 数；
     *   - [temperature] 采样温度（角色设置里的感情温度）；
     *   - [seed] 随机种子，调用方每次换一个。
     *
     * 异常口径：加载失败或推理失败抛 [AiException.BadRequest]（不可重试，直接给用户看原因）；
     * 用户取消抛 [AiException.Cancelled]。
     */
    suspend fun generate(
        path: String,
        nCtx: Int,
        prompt: String,
        maxTokens: Int,
        temperature: Double,
        seed: Int,
    ): String = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!LocalLlmNative.available) {
                throw AiException.BadRequest("当前安装包不含本机大模型运行库，请改用完整版安装包")
            }
            if (appContext == null) {
                throw AiException.BadRequest("本机模型尚未初始化，请重启应用后重试")
            }
            if (!loadLocked(path, nCtx)) {
                val reason = LocalLlmNative.nativeLastError().ifBlank { "请确认模型文件完整且内存充足" }
                throw AiException.BadRequest("本机模型加载失败：$reason")
            }
            // 协程被取消时通知 native 生成循环退出（阻塞中的 JNI 调用不会自己响应取消）
            val job = currentCoroutineContext()[Job]
            val disposable = job?.invokeOnCompletion { cause ->
                if (cause != null) runCatching { LocalLlmNative.nativeStop(handle) }
            }
            try {
                val bytes = LocalLlmNative.nativeComplete(
                    handle,
                    prompt.toByteArray(Charsets.UTF_8),
                    maxTokens,
                    temperature.toFloat().coerceIn(0f, 2f),
                    TOP_P,
                    TOP_K,
                    REPEAT_PENALTY,
                    seed,
                )
                if (bytes == null) {
                    val err = LocalLlmNative.nativeLastError()
                    if (err.isNotBlank()) throw AiException.BadRequest("本机模型生成失败：$err")
                    throw AiException.Cancelled
                }
                if (!currentCoroutineContext().isActive) throw CancellationException("本机模型生成已取消")
                String(bytes, Charsets.UTF_8)
            } finally {
                disposable?.dispose()
            }
        }
    }
}
