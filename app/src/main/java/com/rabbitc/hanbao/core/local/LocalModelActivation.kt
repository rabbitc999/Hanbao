package com.rabbitc.hanbao.core.local

import android.content.Context
import com.rabbitc.hanbao.core.data.db.AiProviderEntity
import com.rabbitc.hanbao.core.data.db.AppDatabase

/**
 * 本机模型档位与 AI 服务行的衔接。
 *
 * 启用的档位落成一条协议为 [LocalLlmProtocol.PROTOCOL] 的 AI 服务行：
 * baseUrl 存模型主文件绝对路径，model 存档位 id。角色绑定、默认服务、
 * 聊天解析全部复用现有 AI 服务链路，不做第二套状态。
 */
object LocalModelActivation {

    // ---- 启用与落库 ----
    /**
     * 启用某个档位：写入或更新本机服务行，并设为默认服务。
     *
     * 本机服务全局只保留一条（换档位就是改这一条），重复调用幂等。
     *
     * @param db 数据库
     * @param context 任意 Context（只用 filesDir）
     * @param spec 已下载就绪的档位
     * @return 落库后的服务行（带 id）
     */
    suspend fun activate(db: AppDatabase, context: Context, spec: LocalModelSpec): AiProviderEntity {
        val mainFile = LocalModelCatalog.mainFile(context.applicationContext, spec)
        val existing = active(db)
        val entity = AiProviderEntity(
            id = existing?.id ?: 0L,
            name = "${spec.title}",
            protocol = LocalLlmProtocol.PROTOCOL,
            // 本机端点把模型主文件路径放在 baseUrl；AI 服务页展示时换成"本机模型文件"
            baseUrl = mainFile.absolutePath,
            model = spec.id,
            maxOutputTokens = LocalModelCatalog.DEFAULT_MAX_OUTPUT_TOKENS,
            // 保留列以维持 Room schema 稳定，本机模型恒为 false
            streaming = false,
            supportsVision = false,
            supportsWebSearch = false,
            supportsFileParsing = false,
            supportsSpeechRecognition = false,
            supportsSpeechSynthesis = false,
            ttsVoice = "",
            apiKeyRef = "",
            isDefault = true,
            createdAt = existing?.createdAt ?: System.currentTimeMillis(),
        )
        val id = db.aiProviderDao().upsert(entity)
        db.aiProviderDao().setDefault(id)
        return entity.copy(id = id)
    }

    // ---- 当前状态查询 ----
    /** 当前启用的本机服务行（协议匹配）；没有返回 null。 */
    suspend fun active(db: AppDatabase): AiProviderEntity? =
        db.aiProviderDao().getAll().firstOrNull { it.protocol == LocalLlmProtocol.PROTOCOL }

    /** 当前启用的档位；服务行指向的档位 id 已不在目录里时返回 null。 */
    suspend fun activeSpec(db: AppDatabase): LocalModelSpec? =
        active(db)?.model?.let { LocalModelCatalog.byId(it) }
}
