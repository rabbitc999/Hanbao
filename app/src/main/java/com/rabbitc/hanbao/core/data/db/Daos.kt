package com.rabbitc.hanbao.core.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

// ---- 角色表与首页列表行 ----
/** 角色表的读写入口。 */
@Dao
interface CompanionDao {
    /**
     * 监听全部数据的变化（角色的响应式流）。
     * @return 角色的响应式流，数据变化时自动发射
     */
    @Query("SELECT * FROM companions ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<CompanionEntity>>

    /**
     * 获取全部。
     * @return 角色列表
     */
    @Query("SELECT * FROM companions ORDER BY updatedAt DESC")
    suspend fun getAll(): List<CompanionEntity>

    /**
     * 按 id 获取角色。
     * @param id 记录 id
     */
    @Query("SELECT * FROM companions WHERE id = :id")
    suspend fun getById(id: Long): CompanionEntity?

    /**
     * 按名称查找。
     * @param name name
     */
    @Query("SELECT * FROM companions WHERE name = :name")
    suspend fun findByName(name: String): List<CompanionEntity>

    /**
     * 插入或更新（冲突时覆盖）。
     * @param companion 角色实体
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(companion: CompanionEntity): Long

    /**
     * 删除。
     * @param id 记录 id
     */
    @Query("DELETE FROM companions WHERE id = :id")
    suspend fun delete(id: Long)

    /**
     * 更新时间戳。
     * @param id 记录 id
     * @param time 时间戳
     */
    @Query("UPDATE companions SET updatedAt = :time WHERE id = :id")
    suspend fun touch(id: Long, time: Long = System.currentTimeMillis())

    /**
     * 删除本机伙伴能力时清掉角色绑定。
     * 不清的话 `AiServiceResolver` 会拿一个不存在的 id 查库，最后报尚未配置伙伴能力，
     * 用户根本不知道是刚才删模型留下的脏引用。
     */
    @Query("UPDATE companions SET boundProviderId = 0, updatedAt = :now WHERE boundProviderId IN (:ids)")
    suspend fun clearProviderBinding(ids: List<Long>, now: Long = System.currentTimeMillis())

    /**
     * 设置置顶状态。
     * @param id 记录 id
     * @param pinned 是否置顶
     */
    @Query("UPDATE companions SET pinned = :pinned WHERE id = :id")
    suspend fun setPinned(id: Long, pinned: Boolean)

    /**
     * 累加未读数。
     * @param id 记录 id
     * @param delta 增减量
     */
    @Query("UPDATE companions SET unreadCount = unreadCount + :delta WHERE id = :id")
    suspend fun addUnread(id: Long, delta: Int = 1)

    /**
     * 清空未读数。
     * @param id 记录 id
     */
    @Query("UPDATE companions SET unreadCount = 0 WHERE id = :id")
    suspend fun clearUnread(id: Long)

    /**
     * 设置隐藏状态。
     * @param id 记录 id
     * @param hidden 是否隐藏
     */
    @Query("UPDATE companions SET hidden = :hidden WHERE id = :id")
    suspend fun setHidden(id: Long, hidden: Boolean)
}

/**
 * 消息列表（首页）的一行：一个角色 + 它的最近会话。
 * 没有会话的角色也会出现在列表里，预览显示打个招呼吧。
 */
data class ChatListRow(
    val companionId: Long,
    val companionName: String,
    /** 角色自己选的头像预设下标（为空表示按 id 自动分配）。 */
    val avatarRef: String?,
    val conversationId: Long?,
    val updatedAt: Long,
    /**
     * 最后一条可展示消息的正文；纯图片 / 语音 / 文件消息的正文为空串，要看
     * [lastAttachmentMime] / [lastAttachmentPath] 兜底（[com.rabbitc.hanbao.core.chat.ChatListPreview.of]）。
     */
    val lastMessage: String?,
    val pinned: Boolean = false,
    val unreadCount: Int = 0,
    val hidden: Boolean = false,
    /** 最后一条消息首个附件的 mimeType，没有附件为 null。 */
    val lastAttachmentMime: String? = null,
    /** 最后一条消息首个附件的 localPath，没有附件为 null。 */
    val lastAttachmentPath: String? = null,
)

// ---- 会话表 ----
/** 会话表的读写入口。 */
@Dao
interface ConversationDao {
    /**
     * 对话列表页：每个角色一行，取最近一次会话与最后一条有内容的消息（正文非空或挂有附件）。
     * 左连接保证没有会话的角色也占一行，按置顶与更新时间倒序；插件使用记录（role=tool）不算消息。
     * 纯图片 / 语音 / 文件消息正文为空串，所以同时带出首个附件的 mime/path 给预览兜底，
     * 否则只按正文取预览会把有聊天的角色显示成“还没有聊天”。
     * @return 会话列表行的响应式流，数据变化时自动发射
     */
    @Query(
        """
        SELECT p.id AS companionId,
               p.name AS companionName,
               p.avatarUri AS avatarRef,
               c.id AS conversationId,
               COALESCE(c.updatedAt, p.updatedAt) AS updatedAt,
               lm.content AS lastMessage,
               p.pinned AS pinned,
               p.unreadCount AS unreadCount,
               p.hidden AS hidden,
               la.mimeType AS lastAttachmentMime,
               la.localPath AS lastAttachmentPath
        FROM companions p
        LEFT JOIN conversations c
          ON c.id = (SELECT id FROM conversations WHERE companionId = p.id ORDER BY updatedAt DESC LIMIT 1)
        LEFT JOIN messages lm
          ON lm.id = (SELECT m.id FROM messages m WHERE m.conversationId = c.id
                      AND m.role != 'tool'
                      AND (TRIM(m.content) != ''
                           OR EXISTS (SELECT 1 FROM attachments a WHERE a.messageId = m.id))
                      ORDER BY m.createdAt DESC, m.id DESC LIMIT 1)
        LEFT JOIN attachments la
          ON la.id = (SELECT a.id FROM attachments a WHERE a.messageId = lm.id ORDER BY a.id LIMIT 1)
        ORDER BY p.pinned DESC, updatedAt DESC
        """,
    )
    fun observeChatList(): Flow<List<ChatListRow>>

    /** 全部会话：给冷启动预热、会话合并等后台逻辑用。 */
    @Query("SELECT * FROM conversations ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<ConversationEntity>>

    /** 启动预热用：一次取全部会话（含 id），配合 RecentMessageCache 预载最近消息。 */
    @Query("SELECT * FROM conversations")
    suspend fun getAllForPreload(): List<ConversationEntity>

    /**
     * 获取指定角色的。
     * @param companionId 角色 id
     */
    @Query("SELECT * FROM conversations WHERE companionId = :companionId ORDER BY updatedAt DESC")
    suspend fun getByCompanion(companionId: Long): List<ConversationEntity>

    /**
     * 按 id 获取会话。
     * @param id 记录 id
     */
    @Query("SELECT * FROM conversations WHERE id = :id")
    suspend fun getById(id: Long): ConversationEntity?

    /** 摘要页用：AI 压缩落库后，页面上的摘要与信息熵要能立刻跟着变。 */
    @Query("SELECT * FROM conversations WHERE id = :id")
    fun observeById(id: Long): Flow<ConversationEntity?>

    /**
     * 获取最新一条。
     * @param companionId 角色 id
     */
    @Query("SELECT * FROM conversations WHERE companionId = :companionId ORDER BY updatedAt DESC LIMIT 1")
    suspend fun getLatest(companionId: Long): ConversationEntity?

    /**
     * 插入或更新（冲突时覆盖）。
     * @param conversation 会话实体
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(conversation: ConversationEntity): Long

    /**
     * 更新时间戳。
     * @param id 记录 id
     * @param time 时间戳
     */
    @Query("UPDATE conversations SET updatedAt = :time WHERE id = :id")
    suspend fun touch(id: Long, time: Long = System.currentTimeMillis())

    /**
     * 设置会话摘要。
     * @param id 记录 id
     * @param summary 摘要文本
     * @param cursor 摘要游标
     */
    @Query("UPDATE conversations SET summary = :summary, summaryCursor = :cursor WHERE id = :id")
    suspend fun setSummary(id: Long, summary: String, cursor: Int)

    /**
     * 删除。
     * @param id 记录 id
     */
    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun delete(id: Long)

    /** 合并会话用：一次删掉被并入的旧会话行。 */
    @Query("DELETE FROM conversations WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)
}

// ---- 消息表 ----
/** 消息表的读写入口。 */
@Dao
interface MessageDao {
    /**
     * 懒加载窗口：先倒序取最近 [limit] 条，再按时间正序返回给列表。
     *
     * 用子查询而不是 `ORDER BY ... ASC LIMIT`——后者拿到的是最早 N 条，方向正好相反。
     * 两层都带 id 做二级排序，和 [getLatest] 的口径保持一致，避免同一秒内多条消息顺序抖动。
     */
    /**
     * 懒加载窗口的响应式流：倒序取最近 [limit] 条再正序返回，列表数据变化时自动发射。
     * 排除 role 为 tool 的插件使用记录，两层排序都用 id 做二级键，避免同一秒内消息顺序抖动。
     * @param conversationId 会话 id
     * @param limit 最多返回条数
     * @return 当前消息窗口的响应式流
     */
    @Query(
        "SELECT * FROM (" +
            "SELECT * FROM messages WHERE conversationId = :conversationId " +
            "AND role != 'tool' " +
            "ORDER BY createdAt DESC, id DESC LIMIT :limit" +
            ") ORDER BY createdAt ASC, id ASC",
    )
    fun observeWindow(conversationId: Long, limit: Int): Flow<List<MessageEntity>>

    /** 会话总条数：界面用它判断上面还有没有更早消息，到头就不再触发加载；插件使用记录不算。 */
    @Query("SELECT COUNT(*) FROM messages WHERE conversationId = :conversationId AND role != 'tool'")
    fun observeCount(conversationId: Long): Flow<Int>

    /**
     * 获取指定会话的。
     * @param conversationId 会话 id
     */
    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY createdAt ASC")
    suspend fun getByConversation(conversationId: Long): List<MessageEntity>

    /**
     * 最近 N 条（倒序取，调用方需要正序时 `.asReversed()`）；上下文 / 缓存 / 重试必须用它。
     * 插件使用记录（role=tool）不参与上下文与首屏缓存，这里直接排除。
     */
    @Query(
        "SELECT * FROM messages WHERE conversationId = :conversationId AND role != 'tool' " +
            "ORDER BY createdAt DESC, id DESC LIMIT :limit",
    )
    suspend fun getLatest(conversationId: Long, limit: Int): List<MessageEntity>

    /**
     * 按 id 获取消息。
     * @param id 记录 id
     */
    @Query("SELECT * FROM messages WHERE id = :id")
    suspend fun getById(id: Long): MessageEntity?

    /**
     * 按 id 删除消息。
     * @param id 记录 id
     */
    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun deleteById(id: Long)

    /** 多选批量删除：一次删掉勾选的消息，避免逐条回调把列表刷花。 */
    @Query("DELETE FROM messages WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    /**
     * 插入或更新（冲突时覆盖）。
     * @param message 消息实体
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(message: MessageEntity): Long

    /**
     * update。
     * @param message 消息实体
     */
    @Update
    suspend fun update(message: MessageEntity)

    /**
     * 删除指定会话的全部消息。
     * @param conversationId 会话 id
     */
    @Query("DELETE FROM messages WHERE conversationId = :conversationId")
    suspend fun deleteByConversation(conversationId: Long)

    /** 合并会话用：把旧会话的消息一次性改挂到保留的会话上。 */
    @Query("UPDATE messages SET conversationId = :to WHERE conversationId IN (:from)")
    suspend fun reassignConversation(from: List<Long>, to: Long)

    /** 摘要判据用：数一下这个会话里人类发言过几轮。 */
    @Query("SELECT COUNT(*) FROM messages WHERE conversationId = :conversationId AND role = 'user'")
    suspend fun countUserMessages(conversationId: Long): Int

    /**
     * 获取最后一条消息时间。
     * @param companionId 角色 id
     */
    @Query("SELECT MAX(createdAt) FROM messages WHERE conversationId IN (SELECT id FROM conversations WHERE companionId = :companionId)")
    suspend fun lastMessageTime(companionId: Long): Long?

    /** 全库最近一次用户输入时间，供插件 idle 触发判断空闲时长；无记录返回 null。 */
    @Query("SELECT MAX(createdAt) FROM messages WHERE role = 'user'")
    suspend fun lastUserInputAt(): Long?
}

// ---- 收藏与画像版本历史 ----
/** 收藏（消息快照）表的读写入口。 */
@Dao
interface FavoriteDao {
    /**
     * 监听全部数据的变化（收藏的响应式流）。
     * @return 收藏的响应式流，数据变化时自动发射
     */
    @Query("SELECT * FROM favorites ORDER BY savedAt DESC")
    fun observeAll(): Flow<List<FavoriteEntity>>

    /**
     * 获取全部。
     * @return 收藏列表
     */
    @Query("SELECT * FROM favorites ORDER BY savedAt DESC")
    suspend fun getAll(): List<FavoriteEntity>

    /** 按 id 取一条收藏：发送收藏时用（选择页只回传 id，正文现查现取）。 */
    @Query("SELECT * FROM favorites WHERE id = :id")
    suspend fun getById(id: Long): FavoriteEntity?

    /** 收藏时的去重依据：同一条消息只收一次。 */
    @Query("SELECT COUNT(*) FROM favorites WHERE messageId = :messageId AND messageId > 0")
    suspend fun countByMessage(messageId: Long): Int

    /**
     * 插入一条记录。
     * @param favorite 是否收藏
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(favorite: FavoriteEntity): Long

    /**
     * 删除。
     * @param id 记录 id
     */
    @Query("DELETE FROM favorites WHERE id = :id")
    suspend fun delete(id: Long)

    /** 收藏夹管理模式的批量删除。 */
    @Query("DELETE FROM favorites WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    /** 删除全部。 */
    @Query("DELETE FROM favorites")
    suspend fun deleteAll()
}

/** 画像版本历史表的读写入口。 */
@Dao
interface InsightHistoryDao {
    /**
     * 获取指定画像的历史。
     * @param insightId 画像 id
     */
    @Query("SELECT * FROM insight_history WHERE insightId = :insightId ORDER BY version DESC")
    suspend fun getByInsight(insightId: Long): List<InsightHistoryEntity>

    /**
     * 插入一条记录。
     * @param history 历史记录
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(history: InsightHistoryEntity): Long

    /**
     * 删除指定画像的历史。
     * @param insightId 画像 id
     */
    @Query("DELETE FROM insight_history WHERE insightId = :insightId")
    suspend fun deleteByInsight(insightId: Long)
}

// ---- 应用设置与便捷扩展 ----
/** 应用键值设置表的读写入口。 */
@Dao
interface AppSettingsDao {
    /**
     * 读取键值设置项。
     * @param key 键名
     */
    @Query("SELECT * FROM app_settings WHERE `key` = :key")
    suspend fun get(key: String): AppSettingsEntity?

    /**
     * 监听全部数据的变化（设置项的响应式流）。
     * @return 设置项的响应式流，数据变化时自动发射
     */
    @Query("SELECT * FROM app_settings")
    fun observeAll(): Flow<List<AppSettingsEntity>>

    /** 全量导出备份用。 */
    @Query("SELECT * FROM app_settings")
    suspend fun getAll(): List<AppSettingsEntity>

    /**
     * 写入键值。
     * @param entry 设置项
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(entry: AppSettingsEntity)
}

/** 便捷读写扩展（Room 不支持 DAO 接口默认实现）。 */
suspend fun AppSettingsDao.getBool(key: String, default: Boolean): Boolean =
    get(key)?.value?.toBooleanStrictOrNull() ?: default

/**
 * 设置Bool。
 * @param key 键名
 * @param value 值
 */
suspend fun AppSettingsDao.setBool(key: String, value: Boolean) =
    put(AppSettingsEntity(key, value.toString()))

/**
 * 获取Int。
 * @param key 键名
 * @param default 默认值
 */
suspend fun AppSettingsDao.getInt(key: String, default: Int): Int =
    get(key)?.value?.toIntOrNull() ?: default

/**
 * 设置Int。
 * @param key 键名
 * @param value 值
 */
suspend fun AppSettingsDao.setInt(key: String, value: Int) =
    put(AppSettingsEntity(key, value.toString()))

/**
 * 设置String。
 * @param key 键名
 * @param value 值
 */
suspend fun AppSettingsDao.setString(key: String, value: String) =
    put(AppSettingsEntity(key, value))

/**
 * 获取Long。
 * @param key 键名
 * @param default 默认值
 */
suspend fun AppSettingsDao.getLong(key: String, default: Long): Long =
    get(key)?.value?.toLongOrNull() ?: default

/**
 * 获取String。
 * @param key 键名
 * @param default 默认值
 */
suspend fun AppSettingsDao.getString(key: String, default: String = ""): String =
    get(key)?.value ?: default

// ---- 长期记忆与灵魂画像 ----
/** 长期记忆表的读写入口。 */
@Dao
interface MemoryDao {
    /**
     * 按 id 获取记忆。
     * @param id 记录 id
     */
    @Query("SELECT * FROM memories WHERE id = :id")
    suspend fun getById(id: Long): MemoryEntity?

    /**
     * 获取指定角色的。
     * @param companionId 角色 id
     */
    @Query("SELECT * FROM memories WHERE companionId = :companionId ORDER BY createdAt DESC")
    suspend fun getByCompanion(companionId: Long): List<MemoryEntity>

    /**
     * 插入或更新（冲突时覆盖）。
     * @param memory 记忆实体
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(memory: MemoryEntity): Long

    /**
     * 删除。
     * @param id 记录 id
     */
    @Query("DELETE FROM memories WHERE id = :id")
    suspend fun delete(id: Long)

    /** 批量删除：一次删掉勾选的记忆。 */
    @Query("DELETE FROM memories WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)

    /**
     * 删除指定角色的全部记录。
     * @param companionId 角色 id
     */
    @Query("DELETE FROM memories WHERE companionId = :companionId")
    suspend fun deleteByCompanion(companionId: Long)
}

/** 灵魂画像表的读写入口。 */
@Dao
interface SoulInsightDao {
    /**
     * 按 id 获取画像。
     * @param id 记录 id
     */
    @Query("SELECT * FROM soul_insights WHERE id = :id")
    suspend fun getById(id: Long): SoulInsightEntity?

    /**
     * 获取指定角色的。
     * @param companionId 角色 id
     */
    @Query("SELECT * FROM soul_insights WHERE companionId = :companionId ORDER BY updatedAt DESC")
    suspend fun getByCompanion(companionId: Long): List<SoulInsightEntity>

    /**
     * 插入或更新（冲突时覆盖）。
     * @param insight 画像实体
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(insight: SoulInsightEntity): Long

    /**
     * 删除。
     * @param id 记录 id
     */
    @Query("DELETE FROM soul_insights WHERE id = :id")
    suspend fun delete(id: Long)
}

// ---- 附件表 ----
/** 附件元数据表的读写入口。 */
@Dao
interface AttachmentDao {
    /** 聊天页要用它把消息里的 attachmentIds 还原成本地文件路径。 */
    @Query("SELECT * FROM attachments")
    fun observeAll(): Flow<List<AttachmentEntity>>

    /**
     * 按 id 获取附件。
     * @param id 记录 id
     */
    @Query("SELECT * FROM attachments WHERE id = :id")
    suspend fun getById(id: Long): AttachmentEntity?

    /** 批量取，给历史里这些附件该显示 [图片] 还是 [文件]用。 */
    @Query("SELECT * FROM attachments WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<Long>): List<AttachmentEntity>

    /** 查找聊天记录：一次取全，按消息里的附件 id 还原图片 / 文件分类。 */
    @Query("SELECT * FROM attachments")
    suspend fun getAll(): List<AttachmentEntity>

    /**
     * 插入或更新（冲突时覆盖）。
     * @param attachment 附件实体
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(attachment: AttachmentEntity): Long

    /**
     * 删除。
     * @param id 记录 id
     */
    @Query("DELETE FROM attachments WHERE id = :id")
    suspend fun delete(id: Long)
}

// ---- 语音波形缓存 ----
/** 语音气泡波形缓存表的读写入口（纯派生缓存，不进备份）。 */
@Dao
interface VoiceWaveformDao {
    /**
     * 按语音文件路径取缓存。
     * @param path 语音文件 localPath
     */
    @Query("SELECT * FROM voice_waveforms WHERE path = :path")
    suspend fun get(path: String): VoiceWaveformEntity?

    /**
     * 写入或覆盖缓存。
     * @param entity 波形缓存实体
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun put(entity: VoiceWaveformEntity)

    /**
     * 删除缓存。
     * @param path 语音文件 localPath
     */
    @Query("DELETE FROM voice_waveforms WHERE path = :path")
    suspend fun delete(path: String)
}

// ----伙伴能力与情绪事件 ----
/**伙伴能力配置表的读写入口。 */
@Dao
interface AiProviderDao {
    /**
     * 监听全部数据的变化（伙伴能力的响应式流）。
     * @return伙伴能力的响应式流，数据变化时自动发射
     */
    @Query("SELECT * FROM ai_providers ORDER BY createdAt ASC")
    fun observeAll(): Flow<List<AiProviderEntity>>

    /**
     * 获取全部。
     * @return伙伴能力列表
     */
    @Query("SELECT * FROM ai_providers ORDER BY createdAt ASC")
    suspend fun getAll(): List<AiProviderEntity>

    /**
     * 按 id 获取伙伴能力。
     * @param id 记录 id
     */
    @Query("SELECT * FROM ai_providers WHERE id = :id")
    suspend fun getById(id: Long): AiProviderEntity?

    /**
     * 获取默认服务。
     * @return伙伴能力，找不到时为 null
     */
    @Query("SELECT * FROM ai_providers WHERE isDefault = 1 LIMIT 1")
    suspend fun getDefault(): AiProviderEntity?

    /**
     * 插入或更新（冲突时覆盖）。
     * @param provider 服务实体
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(provider: AiProviderEntity): Long

    /**
     * 设为默认服务。
     * @param id 记录 id
     */
    @Query("UPDATE ai_providers SET isDefault = (id = :id)")
    suspend fun setDefault(id: Long)

    /**
     * 删除。
     * @param id 记录 id
     */
    @Query("DELETE FROM ai_providers WHERE id = :id")
    suspend fun delete(id: Long)

    /** 一次删掉多条服务；无效的本机服务在冷启动时用它清掉。 */
    @Query("DELETE FROM ai_providers WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Long>)
}

/** 情绪事件：追加写、按时间读；衰减不是数据库的事。 */
@Dao
interface MoodEventDao {

    /**
     * 插入一条记录。
     * @param event 情绪事件
     */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(event: MoodEventEntity): Long

    /** 某角色的完整历史，正序（画 24 小时曲线直接能用）。 */
    @Query("SELECT * FROM mood_events WHERE companionId = :companionId ORDER BY at ASC")
    suspend fun getByCompanion(companionId: Long): List<MoodEventEntity>

    /**
     * 清空指定角色的记录。
     * @param companionId 角色 id
     */
    @Query("DELETE FROM mood_events WHERE companionId = :companionId")
    suspend fun clearFor(companionId: Long)
}
