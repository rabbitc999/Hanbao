package com.rabbitc.hanbao.core.data.db

import androidx.room.Entity
import kotlinx.serialization.Serializable
import androidx.room.Index
import androidx.room.PrimaryKey

// ---- 角色与情绪事件 ----
/** 亲爱的Ta（伴侣角色）。 */
@Serializable
@Entity(tableName = "companions")
data class CompanionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val avatarUri: String? = null,
    /** 人格设定 JSON：互动风格/关系动态/情绪特征/对话表达标签 + 强度滑块 + 关系类型 + 扮演资料。 */
    val personalityJson: String = "{}",
    /** 绑定的伙伴能力配置 id，0 表示使用默认服务。 */
    val boundProviderId: Long = 0,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    /** 消息页置顶：只影响列表排序，不改角色本身。 */
    val pinned: Boolean = false,
    /** 未读 AI 消息数；打开会话后清零。 */
    val unreadCount: Int = 0,
    /** 隐藏会话：角色保留，只是从消息主列表收进隐藏会话。 */
    val hidden: Boolean = false,
    /**
     * 历史 AI 属性覆盖总开关；已停用并保留列以维持 Room schema 稳定，保存时恒为 false。
     * 温度与深度思考现在是角色自己的单一属性，不再按服务单独配置或跟随覆盖。
     */
    val aiOverrideEnabled: Boolean = false,
    /** 角色的感情温度；有效区间 0.0..2.0（与 OpenAiCompatibleClient.MAX_TEMPERATURE 一致）。 */
    val aiTemperature: Double = 0.8,
    /** 角色的深度思考：0 = 关，2 = 开。 */
    val aiThinkingMode: Int = 0,
    /** 历史文件解析覆盖列；已停用并由 [handProviderId] 接管，解析时恒按 -1 处理。 */
    val aiFileParsingOverride: Int = -1,
    /**
     * 角色耳朵（ASR 服务）：0 = 默认与大脑一致，-1 = 不使用，>0 = 指定伙伴能力 id。
     */
    val earProviderId: Long = 0L,
    /**
     * 角色眼睛（图片识别服务）：0 = 默认与大脑一致，-1 = 不使用，>0 = 指定伙伴能力 id。
     */
    val eyeProviderId: Long = 0L,
    /**
     * 角色手掌（文件解析服务）：0 = 默认与大脑一致，-1 = 不使用，>0 = 指定伙伴能力 id。
     */
    val handProviderId: Long = 0L,
    /**
     * 角色嘴巴（语音合成服务）：0 = 默认与大脑一致，-1 = 不使用，>0 = 指定伙伴能力 id。
     */
    val mouthProviderId: Long = 0L,
)

/** 情绪事件类型：只写评价；表是纯 append，状态变化也靠新事件表达。 */
object MoodEventKind {
    const val APPRAISAL = "appraisal"
}

/**
 * 情绪事件（schema 7）。
 *
 * 只存**变化**，不存每轮快照；衰减在读取时惰性算，不写回。二维坐标是 v / a，
 * [tension] 是井间跃迁用的隐变量，平时只增不减，只有真正被安抚才清零。
 * [why] 存的是评价而不是事件原文（我觉得她根本不在乎我而不是她没回消息），
 * 这也是隐式第三维——掌控感从文字里补算，不加列。
 */
@Serializable
@Entity(
    tableName = "mood_events",
    indices = [Index("companionId"), Index("at")],
)
data class MoodEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val companionId: Long,
    val at: Long = System.currentTimeMillis(),
    /** 愉悦度 −1..1。 */
    val v: Double,
    /** 唤醒度 0..1。 */
    val a: Double,
    /** 张力 0..1。 */
    val tension: Double,
    /** 评价理由，不写事件原文。 */
    val why: String = "",
    /** 责任归属：对方 / 自己 / 无主体。 */
    val cause: String = "",
    val kind: String = MoodEventKind.APPRAISAL,
    /** 保留列以维持 Room schema 稳定，不写入。 */
    val durationMin: Int = 0,
    /** 保留列以维持 Room schema 稳定，不写入。 */
    val sootheCount: Int = 0,
)

// ---- 会话与消息 ----
/**
 * 会话。一个角色只有一段会话，[companionId] 指向角色。
 *
 * [summaryCursor] 记的是滚动摘要已经消化到第几条用户发言，复制角色时必须连它一起带走，
 * 否则清零会把旧对话的摘要重新捞回来盖掉新记忆。
 */
@Serializable
@Entity(
    tableName = "conversations",
    indices = [Index("companionId")],
)
data class ConversationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val companionId: Long,
    val title: String = "新会话",
    val summary: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val summaryCursor: Int = 0,
)

/** 聊天消息。 */
@Serializable
@Entity(
    tableName = "messages",
    indices = [Index("conversationId"), Index("createdAt")],
)
data class MessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val conversationId: Long,
    /** user / assistant / system / tool（tool = 插件使用记录，仅落库与导出，不进 prompt / 摘要） */
    val role: String,
    val content: String,
    val attachmentIds: String = "",
    /** 是否已被记忆提取流程分析。 */
    val analyzed: Boolean = false,
    /** 保留列以维持 Room schema 稳定，不写入、不展示。 */
    val favorite: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    /** 发送者名字快照：转发 / 导出 / 查找时显示当时的叫法，改名不回填历史。 */
    val senderName: String = "",
    /** 本轮情绪变化提示；空 = 没有明显变化。 */
    val moodHint: String = "",
    /** 引用消息 id；0 = 没有引用。原消息删了也不影响气泡里的引用块。 */
    val quoteId: Long = 0,
    /** 引用快照：发送时原消息的发送者名字。 */
    val quoteSender: String = "",
    /** 引用快照：原消息时间。 */
    val quoteTime: Long = 0,
    /** 引用快照：原消息正文（已剥掉关系 / 情绪哨兵）。 */
    val quoteContent: String = "",
) {
    companion object {
        /** 插件使用记录的消息 role：落库供聊天提示、导出与备份排查，不进模型上下文和摘要。 */
        const val ROLE_TOOL = "tool"
    }
}

// ---- 引用快照与收藏 ----
/**
 * 发送引用时带上的快照。
 *
 * 只用于气泡里画引用块 + 落库，不参与 prompt：被引用的消息本来就还在历史里，
 * 没必要再把同一段文字塞给模型一遍。
 */
data class QuoteSnapshot(
    val messageId: Long,
    val sender: String,
    val time: Long,
    val content: String,
)

/**
 * 收藏消息（schema 13）。
 *
 * 存的是**快照**而不是消息 id 的引用：消息被删、聊天记录被清、甚至角色被删之后，
 * 收藏夹里的内容仍然在。这也是爱心文件夹能当独立目录用的前提。
 */
@Serializable
@Entity(
    tableName = "favorites",
    indices = [Index("savedAt"), Index("messageId")],
)
data class FavoriteEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** 来源消息 id；仅用于去重，消息删了也不影响这一条。 */
    val messageId: Long = 0,
    val conversationId: Long = 0,
    /** user / assistant（system 收藏不了）。 */
    val role: String = "user",
    /** 发送者名字快照。 */
    val senderName: String = "",
    /** 正文快照（已剥掉关系 / 情绪哨兵）。 */
    val content: String = "",
    /** 原消息时间。 */
    val createdAt: Long = 0,
    /** 收藏时间：收藏夹按它倒序。 */
    val savedAt: Long = System.currentTimeMillis(),
)

// ---- 长期记忆与灵魂画像 ----
/** 长期记忆。 */
@Serializable
@Entity(
    tableName = "memories",
    indices = [Index("companionId")],
)
data class MemoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val companionId: Long,
    val content: String,
    /** 分类：基本信息 / 偏好 / 事件 / 关系 / 其他。 */
    val category: String = "其他",
    val confidence: Double = 0.0,
    val sourceMessageId: Long = 0,
    /** 用户确认后才启用。 */
    val confirmed: Boolean = false,
    val enabled: Boolean = false,
    /**
     * 取代意图：>0 表示这条新记忆会取代 id 等于该值的旧记忆（抽取时由模型判断）。
     *
     * 落库时先存着，等用户确认/启用这条新记忆时才真正执行取代，避免待确认阶段就
     * 让旧事实提前失效。0 = 不取代任何条目。
     */
    val supersedesId: Long = 0,
    /**
     * 被取代标记：>0 表示这条记忆已被 id 等于该值的新记忆取代，不再是当前事实。
     *
     * 查询当前事实时按它过滤，但仍保留记录供追溯。0 = 未被取代。
     */
    val supersededBy: Long = 0,
    val createdAt: Long = System.currentTimeMillis(),
)

/** 灵魂画像洞察：仅用于备份与复制搬运。 */
@Serializable
@Entity(
    tableName = "soul_insights",
    indices = [Index("companionId")],
)
data class SoulInsightEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val companionId: Long,
    /** 维度：沟通方式 / 情绪表达 / 兴趣主题 / 压力应对 / 关系需求 / 决策倾向 / 近期状态。 */
    val dimension: String,
    val description: String,
    /** 证据消息 id 的 JSON 数组。 */
    val evidenceMessageIds: String = "[]",
    val evidenceCount: Int = 0,
    val confidence: Double = 0.0,
    val version: Int = 1,
    val enabled: Boolean = true,
    val updatedAt: Long = System.currentTimeMillis(),
)

// ---- 附件与画像版本历史 ----
/** 附件元数据。 */
@Serializable
@Entity(tableName = "attachments")
data class AttachmentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val messageId: Long = 0,
    val localPath: String,
    val mimeType: String = "",
    val sizeBytes: Long = 0,
    /** 服务商 Files API 返回的 file_id；空 = 走本地解析或纯图片。 */
    val remoteFileId: String = "",
    /** 加密文件引用（预留）。 */
    val encryptedRef: String = "",
    /** 长图切片的落盘路径 JSON 数组；空 = 读 localPath。 */
    val slicePaths: String = "",
    /** EXIF 校正后的图片宽度（0 = 非图片或未记录）。 */
    val width: Int = 0,
    /** EXIF 校正后的图片高度（0 = 非图片或未记录）。 */
    val height: Int = 0,
    val createdAt: Long = System.currentTimeMillis(),
)

/**
 * 语音气泡波形缓存：整段 FFT 包络柱按语音文件路径落库，下次打开聊天直接读库，不再解码 m4a。
 *
 * 纯派生缓存，不进备份；`bars` 是生成时的柱数（柱数口径变了自动失效重算），
 * `data` 是 [com.rabbitc.hanbao.core.voice.VoiceWaveformCodec] 编码的逗号分隔柱值。
 */
@Entity(tableName = "voice_waveforms")
data class VoiceWaveformEntity(
    @PrimaryKey val path: String,
    val bars: Int,
    val data: String,
    val updatedAt: Long = System.currentTimeMillis(),
)

/** 画像版本历史。 */
@Serializable
@Entity(
    tableName = "insight_history",
    indices = [Index("insightId")],
)
data class InsightHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val insightId: Long,
    val version: Int,
    val description: String,
    val confidence: Double,
    val updatedAt: Long = System.currentTimeMillis(),
)

// ---- 应用设置与伙伴能力 ----
/** 简单键值设置。 */
@Serializable
@Entity(tableName = "app_settings")
data class AppSettingsEntity(
    @PrimaryKey val key: String,
    val value: String,
)

/**伙伴能力配置。API Key 以加密引用形式保存在 apiKeyRef，不落明文。 */
@Serializable
@Entity(tableName = "ai_providers")
data class AiProviderEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    /** OPENAI_COMPATIBLE / ANTHROPIC / CUSTOM / RELAY（中转站模式） */
    val protocol: String = "OPENAI_COMPATIBLE",
    val baseUrl: String,
    val model: String,
    val maxOutputTokens: Int = 2048,
    /** 保留列以维持 Room schema 稳定，保存时恒为 false。 */
    val streaming: Boolean = true,
    val supportsVision: Boolean = false,
    /** 是否声明服务端联网搜索工具（DeepSeek 的 deepseek_web_search / read_url）。 */
    val supportsWebSearch: Boolean = false,
    /** 是否把文件交给服务商解析。关闭 = 走本地抽取（默认，行为不变）。 */
    val supportsFileParsing: Boolean = false,
    /** 是否声明服务商非流式语音识别能力；上传音频前须用户明确开启。 */
    val supportsSpeechRecognition: Boolean = false,
    /** 是否声明服务商非流式语音合成能力；上传朗读文本前须用户明确开启。 */
    val supportsSpeechSynthesis: Boolean = false,
    /** 语音合成音色标识；空 = 跟随服务商目录的默认音色。 */
    val ttsVoice: String = "",
    /** 密钥安全存储引用：ks:<alias>:<ivB64>:<ctB64> */
    val apiKeyRef: String = "",
    val isDefault: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
)
