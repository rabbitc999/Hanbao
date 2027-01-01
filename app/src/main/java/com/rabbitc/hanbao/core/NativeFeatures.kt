package com.rabbitc.hanbao.core

import java.util.concurrent.ConcurrentHashMap

/**
 * 判断当前安装包是否带某类原生库。
 *
 * build.sh 支持裁剪打包：--no-llm 不带 llama.cpp 系列 .so，--no-onnx 不带
 * sherpa-onnx / onnxruntime 的 .so（同时也不带 llm）。裁剪包里对应的功能卡片要隐藏，
 * 运行时路径也先查这里，避免直接调 native 方法触发 UnsatisfiedLinkError。
 *
 * 用 System.loadLibrary 探测而不是查 nativeLibraryDir 文件：关闭解压安装时
 * 原生库留在 APK 里，nativeLibraryDir 下不一定有实体文件。探测结果按库名缓存，
 * 只加载一次，不会重复触发动态链接。
 */
object NativeFeatures {

    // ---- 库名与缓存 ----
    /** 本机大模型原生库（libhanbao_llm.so）。 */
    private const val LLM_LIB = "hanbao_llm"

    /** sherpa-onnx 的 JNI 库（libsherpa-onnx-jni.so），本地语音识别与合成共用。 */
    private const val ONNX_LIB = "sherpa-onnx-jni"

    private val cache = ConcurrentHashMap<String, Boolean>()

    // ---- 对外查询 ----
    /** 当前安装包是否带本机大模型原生库。 */
    fun hasLocalLlm(): Boolean = hasLibrary(LLM_LIB)

    /** 当前安装包是否带 onnx 语音原生库。 */
    fun hasOnnx(): Boolean = hasLibrary(ONNX_LIB)

    /**
     * 按库名探测原生库是否可加载。
     *
     * @param name 不带 lib 前缀与 .so 后缀的库名
     * @return 加载成功为 true，缺库或加载失败为 false
     */
    internal fun hasLibrary(name: String): Boolean = cache.getOrPut(name) {
        runCatching { System.loadLibrary(name) }.isSuccess
    }
}
