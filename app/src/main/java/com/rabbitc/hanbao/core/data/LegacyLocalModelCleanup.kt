package com.rabbitc.hanbao.core.data

import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.core.data.db.AiProviderEntity
import java.io.File

/**
 * 无效本机模型服务的自动清理。
 *
 * 清掉 `files/models/` 下的 gguf 文件，以及 `ai_providers` 表里协议为
 * `LOCAL_LLAMA` 的服务行与角色绑定：否则既白占空间，也会留下点不动的服务卡片。
 *
 * 清理放在冷启动时跑，和 [ConversationConsolidator] 一样放在 Application 的
 * IO 作用域里：不依赖页面被打开，且幂等，可以每次启动都跑一遍。
 */
object LegacyLocalModelCleanup {

    /** 仅用于识别待清理服务行的协议值，不是可用协议。 */
    internal const val LEGACY_PROTOCOL = "LOCAL_LLAMA"

    /** 老模型目录名，在 filesDir 下。 */
    internal const val MODELS_DIR = "models"

    // ---- 清理范围与目标判定 ----
    /**
     * 挑出要删的服务行。只认协议值，按 id 精确匹配；
     * 云端服务即使名字叫本机模型也不动。
     */
    internal fun targets(providers: List<AiProviderEntity>): List<AiProviderEntity> =
        providers.filter { it.protocol == LEGACY_PROTOCOL }

    /**
     * 删掉本机服务后应该把默认服务指向谁。
     *
     * 返回 null 表示默认没被删、保持原样；否则返回一个 id（0 = 表里已经没有服务，
     * 把默认清零，让 `AiServiceResolver` 报尚未配置 AI 服务而不是查到幽灵 id）。
     */
    internal fun nextDefault(
        providers: List<AiProviderEntity>,
        removedIds: Set<Long>,
    ): Long? {
        val removedDefault = providers.any { it.id in removedIds && it.isDefault }
        if (!removedDefault && providers.any { it.isDefault && it.id !in removedIds }) return null
        return providers.firstOrNull { it.id !in removedIds }?.id ?: 0L
    }

    // ---- 清理执行入口 ----
    /**
     * 清掉无效的本机服务和角色绑定。返回是否真的删到服务。
     *
     * 先解除角色绑定再删服务，避免中途留下脏 id。
     */
    suspend fun purgeProviders(db: AppDatabase): Boolean {
        val providers = db.aiProviderDao().getAll()
        val removed = targets(providers)
        if (removed.isEmpty()) return false

        val ids = removed.map { it.id }
        db.companionDao().clearProviderBinding(ids)
        db.aiProviderDao().deleteByIds(ids)
        nextDefault(providers, ids.toSet())?.let { db.aiProviderDao().setDefault(it) }
        return true
    }

    /**
     * 删掉 `files/models/` 整个目录（含没下完的 `.part` 文件）。
     *
     * 模型文件动辄几百 MB，删目录比逐个文件删简单；目录不存在就什么都不做，
     * 因此每次冷启动调用都是安全的。
     */
    fun purgeModelFiles(filesDir: File): Boolean {
        val dir = File(filesDir, MODELS_DIR)
        if (!dir.exists()) return false
        return dir.deleteRecursively()
    }
}
