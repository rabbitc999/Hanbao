package com.rabbitc.hanbao.core.local

import android.content.Context
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** 构建期嵌入清单里的单个文件释放项。 */
@Serializable
data class EmbeddedFileSpec(
    /** APK assets 内的相对路径，不含 assets/ 前缀。 */
    val asset: String,
    /** 相对应用 filesDir 的目标路径，必须与各模型目录口径一致。 */
    val target: String,
    /** 期望字节数，用于释放后校验。 */
    val bytes: Long,
    /** 可选的 SHA-256 摘要；为空时只按字节数校验。 */
    val sha256: String = "",
)

/** 构建期嵌入清单里的一项模型配置。 */
@Serializable
data class EmbeddedModelSpec(
    /** 模型 id；本机大模型用 LocalModelCatalog 档位 id，语音固定 sensevoice / kokoro。 */
    val id: String,
    /** 模型类别，取值 llm / asr / tts。 */
    val kind: String,
    /** 展示标题，仅本机大模型使用。 */
    val title: String = "",
    /** 需要释放到 filesDir 的文件列表。 */
    val files: List<EmbeddedFileSpec> = emptyList(),
)

/** 构建期预置伙伴能力的五项能力开关。 */
@Serializable
data class EmbeddedCapabilities(
    val vision: Boolean = false,
    @SerialName("web_search") val webSearch: Boolean = false,
    @SerialName("file_parsing") val fileParsing: Boolean = false,
    @SerialName("speech_recognition") val speechRecognition: Boolean = false,
    @SerialName("speech_synthesis") val speechSynthesis: Boolean = false,
)

/** 构建期预置伙伴能力条目；apiKey 来自构建配置，可能为空。 */
@Serializable
data class EmbeddedProviderSpec(
    val id: String,
    val name: String,
    val protocol: String = "OPENAI_COMPATIBLE",
    val baseUrl: String,
    val model: String,
    val apiKey: String = "",
    val maxOutputTokens: Int = 2048,
    val isDefault: Boolean = false,
    val capabilities: EmbeddedCapabilities = EmbeddedCapabilities(),
)

/** APK 内嵌模型清单，由 tools/build_embedded_models.py 按根目录 build-config.toml 生成。 */
@Serializable
data class EmbeddedManifest(
    val version: Int = 1,
    /** 可选默认启用的本机大模型 id，仅当用户尚无默认伙伴能力时生效。 */
    @SerialName("defaultModel") val defaultModel: String = "",
    val models: List<EmbeddedModelSpec> = emptyList(),
    val providers: List<EmbeddedProviderSpec> = emptyList(),
)

/**
 * 构建期嵌入模型配置的只读读取入口。
 *
 * 清单随 APK 打在 assets/embedded_models/manifest.json，应用运行时不能改写，
 * 因此凡是在清单里的 id 一律视为内置锁定项，禁止在界面与下载器里删除。
 * 清单缺失或解析失败时返回空清单，普通构建不受影响。
 */
object EmbeddedModels {

    // ---- 清单读取 ----
    /** assets 内清单路径。 */
    private const val MANIFEST_PATH = "embedded_models/manifest.json"

    /** 已落库锁定伙伴能力 id 的私有存储。 */
    private const val PREFS = "embedded_models"
    private const val KEY_LOCKED_PROVIDERS = "locked_provider_ids"

    /** 宽松 JSON 解析：构建脚本以后新增字段时旧包仍能安全读取。 */
    private val json = Json { ignoreUnknownKeys = true }

    /** 缓存刚读到的清单；APK 资产在运行期不变，没必要每次重复解析。 */
    private var cached: EmbeddedManifest? = null

    /** 解析清单 JSON；格式错误或字段缺失时返回空清单，供单测与运行时共用。 */
    fun parse(raw: String): EmbeddedManifest =
        runCatching { json.decodeFromString<EmbeddedManifest>(raw) }
            .getOrElse { EmbeddedManifest() }

    /** 读取当前 APK 的嵌入清单；没有嵌入或读取失败时返回空清单。 */
    fun manifest(context: Context): EmbeddedManifest = cached ?: runCatching {
        val raw = context.assets.open(MANIFEST_PATH).use { it.readBytes().toString(Charsets.UTF_8) }
        parse(raw)
    }.getOrElse { EmbeddedManifest() }.also { cached = it }

    /** 构建配置声明的默认本机大模型 id；未声明或为空返回 null。 */
    fun defaultModelId(context: Context): String? =
        manifest(context).defaultModel.takeIf { it.isNotBlank() }

    /** 某个 id 是否为构建期嵌入的内置配置（内置配置不可删除）。 */
    fun isLocked(context: Context, id: String): Boolean =
        manifest(context).models.any { it.id == id }

    /** 当前 APK 嵌入的所有类别集合，便于页面快速隐藏对应下载 / 删除按钮。 */
    fun lockedKinds(context: Context): Set<String> =
        manifest(context).models.map { it.kind }.toSet()

    /** 构建期预置的伙伴能力清单；应用侧只把它落库一次，之后以库里的 id 为准。 */
    fun providers(context: Context): List<EmbeddedProviderSpec> =
        manifest(context).providers

    /** 读取已落库的锁定伙伴能力 id；页面用它禁用编辑与删除，只保留能力开关。 */
    fun lockedProviderIds(context: Context): Set<Long> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_LOCKED_PROVIDERS, emptySet())
            .orEmpty()
            .mapNotNull { it.toLongOrNull() }
            .toSet()

    /** 某个伙伴能力行是否为构建期预置的锁定配置。 */
    fun isLockedProvider(context: Context, id: Long): Boolean = id in lockedProviderIds(context)

    /** 记录已落库的锁定伙伴能力 id；只由安装器调用，重复调用幂等。 */
    fun rememberLockedProviders(context: Context, ids: Collection<Long>) {
        if (ids.isEmpty()) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val merged = lockedProviderIds(context) + ids
        prefs.edit()
            .putStringSet(KEY_LOCKED_PROVIDERS, merged.map { it.toString() }.toSet())
            .apply()
    }

    // ---- 路径与档位映射 ----
    /**
     * 把清单里的相对目标路径解析成 filesDir 下的文件。
     *
     * 拒绝绝对路径与向上穿越，避免构建配置写错时把文件写出应用私有目录。
     */
    fun targetFile(context: Context, target: String): File? {
        val safe = safeTargetPath(target) ?: return null
        return File(context.filesDir, safe.replace('/', File.separatorChar))
    }

    /** 校验目标路径并返回安全相对路径（统一斜杠），非法时返回 null，供单测覆盖。 */
    fun safeTargetPath(target: String): String? {
        if (target.isBlank() || target.startsWith("/") || target.contains('\\')) return null
        val parts = target.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        return parts.joinToString("/")
    }

    /**
     * 当前 APK 的本机大模型档位表：以固定目录为主，追加目录里没有的自定义嵌入档位。
     *
     * 同名 id 以 [LocalModelCatalog] 为准，保证内置档位的下载 URL、体积与校验锚点
     * 只有一处真相源；自定义嵌入档位则完全按清单里的文件清单构造。
     */
    fun catalogSpecs(context: Context): List<LocalModelSpec> {
        val base = LocalModelCatalog.SPECS
        val known = base.map { it.id }.toSet()
        val extras = manifest(context).models
            .filter { it.kind == "llm" && it.id !in known && it.files.isNotEmpty() }
            .map { spec ->
                LocalModelSpec(
                    id = spec.id,
                    repo = "",
                    title = spec.title.ifBlank { spec.id },
                    quant = "",
                    files = spec.files.map { file ->
                        LocalModelFile(file.target.substringAfterLast('/'), file.bytes, file.sha256)
                    },
                    minRamMb = LocalModelCatalog.DEFAULT_CONTEXT,
                )
            }
        return base + extras
    }

    /** 按 id 查本机大模型档位（含自定义嵌入档位）。 */
    fun llmSpec(context: Context, id: String): LocalModelSpec? =
        catalogSpecs(context).firstOrNull { it.id == id }
}
