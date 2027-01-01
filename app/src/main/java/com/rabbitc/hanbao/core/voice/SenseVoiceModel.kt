package com.rabbitc.hanbao.core.voice

import android.content.Context
import java.io.File

/**
 * 本地 SenseVoice 语音识别模型的文件口径与下载地址。
 *
 * 模型不进 APK：约 239 MB 的 int8 权重按需下载到 filesDir/sensevoice/，
 * 下载完成后由 [SenseVoiceTranscriber] 直接按绝对路径加载。
 * 字节数与 SHA-256 是校验锚点，换模型版本时同步更新下面常量与卡片文案。
 */
object SenseVoiceModel {

    // ---- 文件与校验口径 ----
    /** 模型文件在 filesDir 下的子目录。 */
    const val DIR = "sensevoice"

    /** SenseVoice int8 权重文件名。 */
    const val MODEL_NAME = "model.int8.onnx"

    /** 模型词表文件名。 */
    const val TOKENS_NAME = "tokens.txt"

    /** 模型权重期望字节数。 */
    const val MODEL_BYTES = 239_233_841L

    /** 词表期望字节数。 */
    const val TOKENS_BYTES = 315_894L

    /** 模型权重 SHA-256，下载完成后整文件校验。 */
    const val MODEL_SHA256 = "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"

    /** 词表 SHA-256。 */
    const val TOKENS_SHA256 = "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"

    /** 两个文件合计字节数，用于下载进度与可用空间检查。 */
    const val TOTAL_BYTES = MODEL_BYTES + TOKENS_BYTES

    // ---- 下载地址 ----
    /** 模型权重下载地址：国内魔搭 ModelScope 镜像优先（国内 CDN，支持 Range 断点续传），失败回退 hf-mirror。 */
    val MODEL_URLS: List<String> = listOf(
        "https://www.modelscope.cn/models/pengzhendong/sherpa-onnx-sense-voice-zh-en-ja-ko-yue/resolve/master/model.int8.onnx",
        "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/model.int8.onnx",
    )

    /** 词表下载地址：与模型同镜像源，体积小每次整份重下；国内镜像不可用时回退 hf-mirror。 */
    val TOKENS_URLS: List<String> = listOf(
        "https://www.modelscope.cn/models/pengzhendong/sherpa-onnx-sense-voice-zh-en-ja-ko-yue/resolve/master/tokens.txt",
        "https://hf-mirror.com/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17/resolve/main/tokens.txt",
    )

    // ---- 路径与就绪判断 ----
    /** 模型目录。 */
    fun dir(context: Context): File = File(context.filesDir, DIR)

    /** 模型权重文件。 */
    fun modelFile(context: Context): File = File(dir(context), MODEL_NAME)

    /** 词表文件。 */
    fun tokensFile(context: Context): File = File(dir(context), TOKENS_NAME)

    /**
     * 两个文件都存在且字节数精确匹配才算就绪。
     *
     * 只看存在性会把下载中断留下的半截文件当成可用模型，加载时直接报错；
     * 正式文件只在大小与 SHA-256 都通过后才由 .part 改名，这里再用精确字节数兜底。
     */
    fun isReady(context: Context): Boolean = isReady(modelFile(context), tokensFile(context))

    /** 纯文件版就绪判断，便于不依赖 Context 的测试与调用。 */
    fun isReady(model: File, tokens: File): Boolean =
        model.isFile && model.length() == MODEL_BYTES &&
            tokens.isFile && tokens.length() == TOKENS_BYTES

    /** 删除模型目录及其中可能残留的半截下载文件。 */
    fun delete(context: Context) {
        dir(context).deleteRecursively()
    }
}
