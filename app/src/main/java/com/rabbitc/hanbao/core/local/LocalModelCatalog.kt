package com.rabbitc.hanbao.core.local

import android.content.Context
import java.io.File
import java.util.Locale

/**
 * 本机大模型的服务协议标识。
 *
 * 与遗留清理里的 `LOCAL_LLAMA` 不同：那是旧版本机推理通道，冷启动会被
 * [com.rabbitc.hanbao.core.data.LegacyLocalModelCleanup] 清掉；这里是 llama.cpp
 * 本机推理的现行协议，服务行由本机模型页维护，不从添加服务入口创建。
 */
object LocalLlmProtocol {
    /** ai_providers.protocol 的取值：协议为它时不走 HTTP，直接本机推理。 */
    const val PROTOCOL = "LOCAL_LLM"
}

/**
 * 一个模型分片（普通档位只有一个文件，超大 MoE 档位是多分片）。
 *
 * [path] 是仓库内的相对路径（多分片档位带 Q4_K_M/ 之类的前缀目录），
 * 落到手机上统一平铺到档位目录里，只取文件名。
 */
data class LocalModelFile(
    val path: String,
    val bytes: Long,
    val sha256: String,
) {
    /** 手机本地目录里的文件名（去掉仓库内子目录）。 */
    val fileName: String get() = path.substringAfterLast('/')
}

/**
 * 一个可选的本机模型档位。
 *
 * [minRamMb] 是整机内存门槛（不是可用内存），由档位权重体积加上上下文开销估算；
 * 低于门槛不禁止下载，但界面会明确提示可能加载失败或非常慢。
 */
data class LocalModelSpec(
    val id: String,
    val repo: String,
    val title: String,
    val quant: String,
    val files: List<LocalModelFile>,
    val minRamMb: Int,
    /** 手机端主推档位（0.8B / 2B / 4B），其余档位给大内存设备（如 RK3588 盒子）预留。 */
    val phoneRecommended: Boolean = false,
) {
    /** 全部文件合计字节数。 */
    val totalBytes: Long get() = files.sumOf { it.bytes }

    /** 主文件（分片档位的第一片），加载时传它。 */
    val mainFile: LocalModelFile get() = files.first()

    /** 是否多分片（超大 MoE 档位）。 */
    val split: Boolean get() = files.size > 1
}

/**
 * 本机大模型档位目录：Qwen3.5 全系列 Q4_K_M，按体积从小到大排列。
 *
 * 模型不进 APK：按需下载到 filesDir/local_llm/<档位 id>/，下载完成后由 llama.cpp
 * 直接按绝对路径加载。字节数与 SHA-256 是校验锚点，换量化或换仓库时同步改这里。
 * 下载地址优先 hf-mirror（国内 CDN，支持 Range 断点续传），失败回退 huggingface 官方。
 */
object LocalModelCatalog {

    // ---- 文件与路径口径 ----
    /** 模型根目录，放在 filesDir 下的子目录名；刻意不用 models，避开遗留清理删的旧目录。 */
    const val DIR = "local_llm"

    /** 默认上下文长度：手机端按 4096 起步，够常见角色设定加十几轮对话。 */
    const val DEFAULT_CONTEXT = 4096

    /** 本机模型单次回复的输出上限默认值（手机 CPU 生成慢，给太大要等几分钟）。 */
    const val DEFAULT_MAX_OUTPUT_TOKENS = 1024

    /** 官方下载源。 */
    private const val HF_OFFICIAL = "https://huggingface.co"

    /** 国内镜像下载源。 */
    private const val HF_MIRROR = "https://hf-mirror.com"

    // ---- 全档位清单 ----
    /** Qwen3.5 全档位（0.8B 到 397B），全部 Q4_K_M 量化。 */
    val SPECS: List<LocalModelSpec> = listOf(
        LocalModelSpec(
            id = "qwen35-0.8b",
            repo = "unsloth/Qwen3.5-0.8B-GGUF",
            title = "Qwen3.5-0.8B",
            quant = "Q4_K_M",
            files = listOf(
                LocalModelFile(
                    path = "Qwen3.5-0.8B-Q4_K_M.gguf",
                    bytes = 532_517_120L,
                    sha256 = "bd258782e35f7f458f8aced1adc053e6e92e89bc735ba3be89d38a06121dc517",
                ),
            ),
            minRamMb = 2048,
            phoneRecommended = true,
        ),
        LocalModelSpec(
            id = "qwen35-2b",
            repo = "unsloth/Qwen3.5-2B-GGUF",
            title = "Qwen3.5-2B",
            quant = "Q4_K_M",
            files = listOf(
                LocalModelFile(
                    path = "Qwen3.5-2B-Q4_K_M.gguf",
                    bytes = 1_280_835_840L,
                    sha256 = "aaf42c8b7c3cab2bf3d69c355048d4a0ee9973d48f16c731c0520ee914699223",
                ),
            ),
            minRamMb = 3072,
            phoneRecommended = true,
        ),
        LocalModelSpec(
            id = "qwen35-4b",
            repo = "unsloth/Qwen3.5-4B-GGUF",
            title = "Qwen3.5-4B",
            quant = "Q4_K_M",
            files = listOf(
                LocalModelFile(
                    path = "Qwen3.5-4B-Q4_K_M.gguf",
                    bytes = 2_740_937_888L,
                    sha256 = "00fe7986ff5f6b463e62455821146049db6f9313603938a70800d1fb69ef11a4",
                ),
            ),
            minRamMb = 6144,
            phoneRecommended = true,
        ),
        LocalModelSpec(
            id = "qwen35-9b",
            repo = "unsloth/Qwen3.5-9B-GGUF",
            title = "Qwen3.5-9B",
            quant = "Q4_K_M",
            files = listOf(
                LocalModelFile(
                    path = "Qwen3.5-9B-Q4_K_M.gguf",
                    bytes = 5_680_522_464L,
                    sha256 = "03b74727a860a56338e042c4420bb3f04b2fec5734175f4cb9fa853daf52b7e8",
                ),
            ),
            minRamMb = 12288,
        ),
        LocalModelSpec(
            id = "qwen35-27b",
            repo = "unsloth/Qwen3.5-27B-GGUF",
            title = "Qwen3.5-27B",
            quant = "Q4_K_M",
            files = listOf(
                LocalModelFile(
                    path = "Qwen3.5-27B-Q4_K_M.gguf",
                    bytes = 16_740_812_704L,
                    sha256 = "84b5f7f112156d63836a01a69dc3f11a6ba63b10a23b8ca7a7efaf52d5a2d806",
                ),
            ),
            minRamMb = 32768,
        ),
        LocalModelSpec(
            id = "qwen35-35b-a3b",
            repo = "unsloth/Qwen3.5-35B-A3B-GGUF",
            title = "Qwen3.5-35B-A3B",
            quant = "Q4_K_M",
            files = listOf(
                LocalModelFile(
                    path = "Qwen3.5-35B-A3B-Q4_K_M.gguf",
                    bytes = 22_016_023_168L,
                    sha256 = "3b46d1066bc91cc2d613e3bc22ce691dd77e6f0d33c9060690d24ce6de494375",
                ),
            ),
            minRamMb = 49152,
        ),
        LocalModelSpec(
            id = "qwen35-122b-a10b",
            repo = "unsloth/Qwen3.5-122B-A10B-GGUF",
            title = "Qwen3.5-122B-A10B",
            quant = "Q4_K_M",
            files = listOf(
                LocalModelFile(
                    path = "Q4_K_M/Qwen3.5-122B-A10B-Q4_K_M-00001-of-00003.gguf",
                    bytes = 10_943_552L,
                    sha256 = "467c9bd92ea518539cf75bf5a5fbfbd35e9a0b40d766ccaa67bf120e12041df3",
                ),
                LocalModelFile(
                    path = "Q4_K_M/Qwen3.5-122B-A10B-Q4_K_M-00002-of-00003.gguf",
                    bytes = 49_968_146_912L,
                    sha256 = "90db14846413aebdac365b57206441437cac5f7e5037d94b325f0167f902e6e7",
                ),
                LocalModelFile(
                    path = "Q4_K_M/Qwen3.5-122B-A10B-Q4_K_M-00003-of-00003.gguf",
                    bytes = 26_557_874_144L,
                    sha256 = "e3c24b8ebec070bb4f69ea0aca25a16531da7440cd515529953e046882901f97",
                ),
            ),
            minRamMb = 131072,
        ),
        LocalModelSpec(
            id = "qwen35-397b-a17b",
            repo = "unsloth/Qwen3.5-397B-A17B-GGUF",
            title = "Qwen3.5-397B-A17B",
            quant = "Q4_K_M",
            files = listOf(
                LocalModelFile(
                    path = "Q4_K_M/Qwen3.5-397B-A17B-Q4_K_M-00001-of-00006.gguf",
                    bytes = 10_943_552L,
                    sha256 = "63c290c9be83e1b4dd41833d81bd933afd535d65657579b9f92f5c3f76e0218d",
                ),
                LocalModelFile(
                    path = "Q4_K_M/Qwen3.5-397B-A17B-Q4_K_M-00002-of-00006.gguf",
                    bytes = 49_136_153_056L,
                    sha256 = "dc94995a3605f3130700e96df51ee56cf93bd9340fe891918403450556453ed7",
                ),
                LocalModelFile(
                    path = "Q4_K_M/Qwen3.5-397B-A17B-Q4_K_M-00003-of-00006.gguf",
                    bytes = 49_735_103_552L,
                    sha256 = "2952dadb60137f413d5f70f6ca3c06007e24198e712c882a094432f58f76c230",
                ),
                LocalModelFile(
                    path = "Q4_K_M/Qwen3.5-397B-A17B-Q4_K_M-00004-of-00006.gguf",
                    bytes = 49_914_377_024L,
                    sha256 = "c7b99959e8fb78c8cfc9b71f3da07a2b4a6d39bf377dfa226f0a7b730c8cf3ba",
                ),
                LocalModelFile(
                    path = "Q4_K_M/Qwen3.5-397B-A17B-Q4_K_M-00005-of-00006.gguf",
                    bytes = 49_654_346_688L,
                    sha256 = "eeea4540f7289ab3baad2b3f2b4b6798e70a1802b9b4b269799a1f04d75b0af0",
                ),
                LocalModelFile(
                    path = "Q4_K_M/Qwen3.5-397B-A17B-Q4_K_M-00006-of-00006.gguf",
                    bytes = 45_642_707_040L,
                    sha256 = "d3bf93bb9fe007910ae9c0fd130d7776d7c6149635c9e7f158312308beb9b754",
                ),
            ),
            minRamMb = 393216,
        ),
    )

    // ---- 查询 ----
    /** 按 id 找档位；找不到返回 null（例如旧备份里残留的档位 id）。 */
    fun byId(id: String): LocalModelSpec? = SPECS.firstOrNull { it.id == id }

    // ---- 下载地址 ----
    /** 某个分片的候选下载地址：镜像优先，官方兜底。 */
    fun downloadUrls(spec: LocalModelSpec, file: LocalModelFile): List<String> = listOf(
        "$HF_MIRROR/${spec.repo}/resolve/main/${file.path}",
        "$HF_OFFICIAL/${spec.repo}/resolve/main/${file.path}",
    )

    /** 给人复制的模型页面地址（仓库主页）。 */
    fun pageUrl(spec: LocalModelSpec): String = "$HF_OFFICIAL/${spec.repo}"

    // ---- 本地文件 ----
    /** 档位目录。 */
    fun dir(context: Context, spec: LocalModelSpec): File = File(File(context.filesDir, DIR), spec.id)

    /** 某个分片在手机上的落盘文件。 */
    fun file(context: Context, spec: LocalModelSpec, file: LocalModelFile): File =
        File(dir(context, spec), file.fileName)

    /** 主文件路径，下载全部完成后才有意义。 */
    fun mainFile(context: Context, spec: LocalModelSpec): File =
        file(context, spec, spec.mainFile)

    /** 全部分片都存在且字节数精确匹配才算就绪。 */
    fun isReady(context: Context, spec: LocalModelSpec): Boolean = spec.files.all { f ->
        val target = file(context, spec, f)
        target.isFile && target.length() == f.bytes
    }

    /** 已就绪且可用的档位列表（用于卡片摘要）。 */
    fun readySpecs(context: Context): List<LocalModelSpec> = SPECS.filter { isReady(context, it) }

    /** 删除档位目录（含未下完的 .part）。 */
    fun delete(context: Context, spec: LocalModelSpec): Boolean {
        val d = dir(context, spec)
        return if (d.exists()) d.deleteRecursively() else false
    }

    /** 清理所有档位目录；仅用于测试或彻底重置。 */
    fun deleteAll(context: Context): Boolean {
        val root = File(context.filesDir, DIR)
        return if (root.exists()) root.deleteRecursively() else false
    }

    // ---- 设备内存与适配判断 ----
    /** 整机内存（MB）。 */
    fun totalRamMb(context: Context): Int = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val info = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        (info.totalMem / (1024L * 1024L)).toInt()
    }.getOrDefault(0)

    /**
     * 按整机内存给档位定适配等级。
     *
     * 门槛的 3/4 以下算超出（多半加载失败），3/4 到门槛算偏紧（能试但容易被杀），
     * 达到门槛后手机主推档位标推荐，其余标可运行（大内存设备如 RK3588 盒子）。
     */
    fun fitFor(spec: LocalModelSpec, totalRamMb: Int): LocalModelFit = when {
        totalRamMb <= 0 -> LocalModelFit.UNKNOWN
        totalRamMb < spec.minRamMb * 3 / 4 -> LocalModelFit.UNSUPPORTED
        totalRamMb < spec.minRamMb -> LocalModelFit.HEAVY
        spec.phoneRecommended -> LocalModelFit.RECOMMENDED
        else -> LocalModelFit.RUNNABLE
    }

    // ---- 文案 ----
    /** 把字节数格式化成 GB / MB，保留一位小数（不足 1GB 用 MB）。 */
    fun formatBytes(bytes: Long): String =
        if (bytes >= 1024L * 1024L * 1024L) {
            String.format(Locale.ROOT, "%.1f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        } else {
            String.format(Locale.ROOT, "%d MB", (bytes / (1024L * 1024L)).coerceAtLeast(1L))
        }

    /** 档位一行小字的规格说明：标题 + 量化 + 体积 + 分片数。 */
    fun summary(spec: LocalModelSpec): String = buildString {
        append(spec.title)
        append(" · ")
        append(spec.quant)
        append(" · ")
        append(formatBytes(spec.totalBytes))
        if (spec.split) append(" · ${spec.files.size} 个分片")
    }
}

/** 档位与当前设备内存的适配等级。 */
enum class LocalModelFit {
    /** 读不到内存信息（理论上不会出现，兜底）。 */
    UNKNOWN,

    /** 本机主推档位（0.8B / 2B / 4B），内存足够。 */
    RECOMMENDED,

    /** 内存足够，但属于较大档位（多为 16GB 以上的大内存设备）。 */
    RUNNABLE,

    /** 内存偏紧，可以试但可能很慢或被系统杀掉。 */
    HEAVY,

    /** 明显超出本机内存，不建议下载（下载本身也会占满存储）。 */
    UNSUPPORTED,
}
