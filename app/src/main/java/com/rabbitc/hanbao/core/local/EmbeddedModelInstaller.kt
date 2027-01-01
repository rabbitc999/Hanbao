package com.rabbitc.hanbao.core.local

import android.content.Context
import android.util.Log
import com.rabbitc.hanbao.core.data.db.AiProviderEntity
import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.core.security.AndroidApiKeyVault
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 构建期嵌入模型的安装与默认配置激活。
 *
 * APK assets 里的清单是只读的，首次启动把声明的模型文件释放到 filesDir，
 * 并把预置伙伴能力落库为锁定项；文件已存在且字节数 / 摘要一致时跳过，
 * 因此每次冷启动都是幂等的，也不会覆盖用户下载的同名权重。
 *
 * 默认模型只在用户当前没有默认伙伴能力时启用：已有默认就保留用户选择，
 * 但嵌入模型与预置服务配置仍会保存且不可删除。
 */
object EmbeddedModelInstaller {

    // ---- 安装状态 ----
    private val _installed = MutableStateFlow(false)

    /** 嵌入文件释放是否已结束；页面订阅它来刷新就绪状态。 */
    val installed: StateFlow<Boolean> = _installed.asStateFlow()

    /** 进程内一次性执行锁，避免多处同时触发重复拷贝。 */
    private val running = AtomicBoolean(false)

    /** 同步释放所有嵌入文件；应在后台 IO 协程中调用。 */
    fun ensureInstalled(context: Context) {
        if (!running.compareAndSet(false, true)) return
        try {
            val app = context.applicationContext
            val manifest = EmbeddedModels.manifest(app)
            if (manifest.models.isEmpty()) {
                _installed.value = true
                return
            }
            for (spec in manifest.models) {
                for (file in spec.files) {
                    installFile(app, file)
                }
            }
            _installed.value = true
        } finally {
            running.set(false)
        }
    }

    // ---- 文件释放与校验 ----
    /** 释放单个文件：先写 .embedded 临时文件，校验通过再原子改名，失败直接清理不留半成品。 */
    private fun installFile(context: Context, spec: EmbeddedFileSpec) {
        val target = EmbeddedModels.targetFile(context, spec.target) ?: return
        if (target.isFile && target.length() == spec.bytes && shaMatches(target, spec.sha256)) return
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, target.name + ".embedded")
        runCatching {
            context.assets.open(spec.asset).use { input ->
                tmp.outputStream().use { output -> input.copyTo(output, 256 * 1024) }
            }
            if (tmp.length() != spec.bytes || !shaMatches(tmp, spec.sha256)) {
                error("嵌入文件校验失败：${spec.target}")
            }
            if (target.exists() && !target.delete()) error("无法覆盖已存在文件：${spec.target}")
            if (!tmp.renameTo(target)) error("无法释放嵌入文件：${spec.target}")
        }.onFailure {
            tmp.delete()
            Log.w("EmbeddedModels", "install ${spec.target} failed", it)
        }
    }

    /** 校验 SHA-256；清单未给摘要时只按字节数判断。 */
    private fun shaMatches(file: File, expected: String): Boolean {
        if (expected.isBlank()) return true
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        return actual.equals(expected, ignoreCase = true)
    }

    // ---- 预置伙伴能力与默认激活 ----
    /**
     * 落库预置伙伴能力并按需启用默认，应在数据库就绪后调用。
     *
     * 已经落库的锁定行只同步记住 id，不覆盖用户后来调整的能力开关；
     * 密钥在落库时经 [AndroidApiKeyVault] 加密，明文只短暂存在于内存。
     */
    suspend fun activateDefaults(context: Context, db: AppDatabase) {
        val app = context.applicationContext
        val manifest = EmbeddedModels.manifest(app)
        val vault = AndroidApiKeyVault()
        val lockedIds = EmbeddedModels.lockedProviderIds(app).toMutableSet()
        val all = db.aiProviderDao().getAll()
        var embeddedDefaultId: Long? = null

        for (spec in manifest.providers) {
            val existing = all.firstOrNull { candidate ->
                candidate.id in lockedIds && candidate.baseUrl == spec.baseUrl && candidate.model == spec.model
            } ?: all.firstOrNull { candidate ->
                candidate.id in lockedIds && candidate.name == spec.name && candidate.protocol == spec.protocol
            }
            if (existing != null) {
                if (spec.isDefault) embeddedDefaultId = existing.id
                continue
            }
            val entity = AiProviderEntity(
                id = 0L,
                name = spec.name,
                protocol = spec.protocol,
                baseUrl = spec.baseUrl,
                model = spec.model,
                maxOutputTokens = spec.maxOutputTokens,
                streaming = false,
                supportsVision = spec.capabilities.vision,
                supportsWebSearch = spec.capabilities.webSearch,
                supportsFileParsing = spec.capabilities.fileParsing,
                supportsSpeechRecognition = spec.capabilities.speechRecognition,
                supportsSpeechSynthesis = spec.capabilities.speechSynthesis,
                ttsVoice = "",
                apiKeyRef = if (spec.apiKey.isNotBlank()) vault.encrypt(spec.apiKey) else "",
                isDefault = false,
                createdAt = System.currentTimeMillis(),
            )
            val id = db.aiProviderDao().upsert(entity)
            lockedIds.add(id)
            if (spec.isDefault) embeddedDefaultId = id
        }
        EmbeddedModels.rememberLockedProviders(app, lockedIds)

        // 已有默认伙伴能力就不覆盖；没有时才按构建配置启用预置服务或本机模型。
        if (db.aiProviderDao().getDefault() != null) return
        if (embeddedDefaultId != null) {
            db.aiProviderDao().setDefault(embeddedDefaultId)
            return
        }
        val defaultId = EmbeddedModels.defaultModelId(app) ?: return
        val spec = EmbeddedModels.llmSpec(app, defaultId) ?: return
        if (LocalModelCatalog.isReady(app, spec)) {
            runCatching { LocalModelActivation.activate(db, app, spec) }
        }
    }
}
