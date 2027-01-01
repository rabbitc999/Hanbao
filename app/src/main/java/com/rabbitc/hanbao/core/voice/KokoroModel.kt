package com.rabbitc.hanbao.core.voice

import android.content.Context
import java.io.File

/**
 * 本地 Kokoro 语音合成模型（int8 multi-lang v1.0，中文子集）的文件口径与下载地址。
 *
 * 模型不进 APK：中文合成需要的 16 个文件（权重、音色、词表、中文词典、数字日期规则）
 * 按需下载到 filesDir/kokoro/，下载完成后由 [KokoroTts] 直接按绝对路径加载。
 * 小文件先下、大权重放最后，每个文件的字节数都是校验锚点；权重与音色向量额外校验 SHA-256。
 */
object KokoroModel {

    // ---- 文件名 ----
    /** 模型目录在 filesDir 下的子目录名。 */
    const val DIR = "kokoro"

    /** int8 权重文件名。 */
    const val MODEL_NAME = "model.int8.onnx"

    /** 音色向量文件名。 */
    const val VOICES_NAME = "voices.bin"

    /** 词表文件名。 */
    const val TOKENS_NAME = "tokens.txt"

    /** 中文词典文件名。 */
    const val LEXICON_NAME = "lexicon-zh.txt"

    /** 中文数字转写规则。 */
    const val PHONE_RULE_NAME = "phone-zh.fst"

    /** 中文数字读法规则。 */
    const val NUMBER_RULE_NAME = "number-zh.fst"

    /** 中文日期读法规则。 */
    const val DATE_RULE_NAME = "date-zh.fst"

    /** jieba 分词词典目录名。 */
    const val DICT_DIR_NAME = "dict"

    /** 权重与音色向量的 SHA-256，下载完成后整文件校验；小文件只校验字节数。 */
    const val MODEL_SHA256 = "6bd8278f9da7ef00b4efba1478b05a8d284187dc3de441685ffe23e96c13ec61"
    const val VOICES_SHA256 = "1c5a5b983d3d50d8586d437a51f3faa2da7919ce76a013c081e65671a3447c29"

    // ---- 文件清单 ----
    /** 单个模型文件的口径：相对路径、期望字节数、可选的 SHA-256。 */
    data class ModelFile(
        val path: String,
        val bytes: Long,
        val sha256: String? = null,
    )

    /**
     * 全部 16 个模型文件的下载清单，按体积从小到大排列。
     *
     * 小文件先就绪、进度按全量折算；大权重放最后，断点续传时优先补齐小文件。
     */
    val FILES: List<ModelFile> = listOf(
        ModelFile(TOKENS_NAME, 687),
        ModelFile(PHONE_RULE_NAME, 88_630),
        ModelFile(NUMBER_RULE_NAME, 64_482),
        ModelFile(DATE_RULE_NAME, 59_154),
        ModelFile("dict/stop_words.utf8", 8_974),
        ModelFile("dict/pos_dict/prob_start.utf8", 4_347),
        ModelFile("dict/pos_dict/prob_trans.utf8", 124_159),
        ModelFile("dict/pos_dict/char_state_tab.utf8", 327_139),
        ModelFile("dict/hmm_model.utf8", 519_739),
        ModelFile("dict/user.dict.utf8", 829_194),
        ModelFile("dict/pos_dict/prob_emit.utf8", 1_687_686),
        ModelFile(LEXICON_NAME, 2_367_843),
        ModelFile("dict/jieba.dict.utf8", 5_071_204),
        ModelFile("dict/idf.utf8", 5_998_717),
        ModelFile(VOICES_NAME, 28_200_960, VOICES_SHA256),
        ModelFile(MODEL_NAME, 114_260_535, MODEL_SHA256),
    )

    /** 16 个文件合计字节数，用于下载进度与可用空间检查。 */
    val TOTAL_BYTES: Long = FILES.sumOf { it.bytes }

    // ---- 下载地址 ----
    /** 仓库在 hf-mirror 的下载前缀，国内访问优先。 */
    private const val HF_MIRROR_BASE =
        "https://hf-mirror.com/csukuangfj/kokoro-int8-multi-lang-v1_0/resolve/main/"

    /** 仓库在 Hugging Face 原站的下载前缀，镜像不可用时回退。 */
    private const val HUGGING_FACE_BASE =
        "https://huggingface.co/csukuangfj/kokoro-int8-multi-lang-v1_0/resolve/main/"

    /** 单个文件的候选下载地址：hf-mirror 优先，失败回退原站。 */
    fun urlsFor(file: ModelFile): List<String> = listOf(
        HF_MIRROR_BASE + file.path,
        HUGGING_FACE_BASE + file.path,
    )

    // ---- 路径与就绪判断 ----
    /** 模型根目录。 */
    fun dir(context: Context): File = File(context.filesDir, DIR)

    /** 模型根目录下的某个文件。 */
    fun file(context: Context, path: String): File = File(dir(context), path)

    /** jieba 分词词典目录。 */
    fun dictDir(context: Context): File = File(dir(context), DICT_DIR_NAME)

    /**
     * 16 个文件全部存在且字节数精确匹配才算就绪。
     *
     * 只看存在性会把下载中断留下的半截文件当成可用模型；正式文件只在校验通过后
     * 才由 .part 改名，这里再用精确字节数兜底。
     */
    fun isReady(context: Context): Boolean = isReady(dir(context))

    /** 纯文件版就绪判断，便于不依赖 Context 的测试与调用。 */
    fun isReady(root: File, files: List<ModelFile> = FILES): Boolean =
        files.all { spec ->
            val f = File(root, spec.path)
            f.isFile && f.length() == spec.bytes
        }

    /** 删除模型目录及其中可能残留的半截下载文件。 */
    fun delete(context: Context) {
        dir(context).deleteRecursively()
    }
}
