package com.rabbitc.hanbao.core.local

/**
 * llama.cpp JNI 方法声明（实现在 android-llm/hanbao_llm.cpp）。
 *
 * 库只在真机首次推理时才加载：object 的 init 会触发 System.loadLibrary，
 * 所以 JVM 单测不要实例化或引用这个对象，否则会抛 UnsatisfiedLinkError。
 * 方法命名与包名、类名、参数类型一一对应，改 Kotlin 侧签名时记得同步 C++ 侧。
 */
internal object LocalLlmNative {

    // ---- 库加载与后端信息 ----
    /** 原生库是否加载成功；--no-llm / --no-onnx 裁剪包不带 libhanbao_llm.so，这里为 false。 */
    val available: Boolean = runCatching { System.loadLibrary("hanbao_llm") }.isSuccess

    /** 初始化 llama 后端并从 [libDir]（applicationInfo.nativeLibraryDir）加载 CPU 后端变体。 */
    external fun nativeInit(libDir: String): Boolean

    /** 当前 llama.cpp 的构建与后端信息，排查性能问题时打日志用。 */
    external fun nativeSystemInfo(): String

    // ---- 模型加载与释放 ----
    /** 加载模型并建上下文，返回句柄；0 表示失败。 */
    external fun nativeLoad(path: String, nCtx: Int, nThreads: Int): Long

    /** 释放模型与上下文。 */
    external fun nativeFree(handle: Long)

    // ---- 生成、中止与错误 ----
    /**
     * 用完整提示词生成一段回复，返回 UTF-8 字节；null 表示失败或被取消且无产出。
     */
    external fun nativeComplete(
        handle: Long,
        prompt: ByteArray,
        maxTokens: Int,
        temperature: Float,
        topP: Float,
        topK: Int,
        repeatPenalty: Float,
        seed: Int,
    ): ByteArray?

    /** 请求中止当前生成（会等当前 token 算完，不会立即返回）。 */
    external fun nativeStop(handle: Long)

    /** 最近一次失败原因（空串表示无错误）。 */
    external fun nativeLastError(): String
}
