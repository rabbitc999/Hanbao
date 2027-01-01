package com.rabbitc.hanbao.core.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.File

/**
 * 应用数据库：单实例，集中登记全部实体。
 *
 * 当前发布版本从 schema v1 起算，不注册历史迁移；实体变更时提升 version 并补充对应迁移。
 * 用应用上下文构建，进程内只保留一份；实体清单与 [CURRENT_VERSION] 必须与导出的 schema 一致，
 * 否则启动时 Room 的 schema 校验会失败。
 */
@Database(
    entities = [
        CompanionEntity::class,
        ConversationEntity::class,
        MessageEntity::class,
        MemoryEntity::class,
        SoulInsightEntity::class,
        InsightHistoryEntity::class,
        AttachmentEntity::class,
        VoiceWaveformEntity::class,
        AiProviderEntity::class,
        AppSettingsEntity::class,
        MoodEventEntity::class,
        FavoriteEntity::class,
        com.rabbitc.hanbao.core.plugin.PluginSettingEntity::class,
        com.rabbitc.hanbao.core.plugin.PluginStateEntity::class,
        com.rabbitc.hanbao.core.plugin.PluginLogEntity::class,
    ],
    version = 2,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    // ---- DAO 入口 ----
    /** 获取角色 DAO。 */
    abstract fun companionDao(): CompanionDao

    /**
     * 获取情绪事件 DAO。
     * @return MoodEventDao
     */
    abstract fun moodEventDao(): MoodEventDao
    /**
     * 获取会话 DAO。
     * @return ConversationDao
     */
    abstract fun conversationDao(): ConversationDao
    /**
     * 获取消息 DAO。
     * @return MessageDao
     */
    abstract fun messageDao(): MessageDao
    /**
     * 获取收藏 DAO。
     * @return FavoriteDao
     */
    abstract fun favoriteDao(): FavoriteDao
    /**
     * 获取记忆 DAO。
     * @return MemoryDao
     */
    abstract fun memoryDao(): MemoryDao
    /**
     * 获取画像 DAO。
     * @return SoulInsightDao
     */
    abstract fun soulInsightDao(): SoulInsightDao
    /**
     * 获取画像历史 DAO。
     * @return InsightHistoryDao
     */
    abstract fun insightHistoryDao(): InsightHistoryDao
    /**
     * 获取附件 DAO。
     * @return AttachmentDao
     */
    abstract fun attachmentDao(): AttachmentDao
    /**
     * 获取语音波形缓存 DAO。
     * @return VoiceWaveformDao
     */
    abstract fun voiceWaveformDao(): VoiceWaveformDao
    /**
     * 获取 AI 服务 DAO。
     * @return AiProviderDao
     */
    abstract fun aiProviderDao(): AiProviderDao
    /**
     * 获取设置 DAO。
     * @return AppSettingsDao
     */
    abstract fun appSettingsDao(): AppSettingsDao
    /**
     * 获取插件设置 DAO。
     * @return com.rabbitc.hanbao.core.plugin.PluginSettingDao
     */
    abstract fun pluginSettingDao(): com.rabbitc.hanbao.core.plugin.PluginSettingDao
    /**
     * 获取插件状态 DAO。
     * @return com.rabbitc.hanbao.core.plugin.PluginStateDao
     */
    abstract fun pluginStateDao(): com.rabbitc.hanbao.core.plugin.PluginStateDao

    /**
     * 获取插件日志 DAO。
     * @return com.rabbitc.hanbao.core.plugin.PluginLogDao
     */
    abstract fun pluginLogDao(): com.rabbitc.hanbao.core.plugin.PluginLogDao

    // ---- 单例与版本元信息 ----
    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        private const val DB_NAME = "ai_companion.db"

        /** 当前 schema 版本；从 v1 起算，改实体时与 @Database 的 version 同步提升。 */
        const val CURRENT_VERSION = 2

        // ---- 迁移与旧库处置 ----
        /** v1 → v2：新增语音气泡波形缓存表 voice_waveforms（纯派生缓存，不改旧表）。 */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            /**
             * 只创建派生缓存表，不修改既有表结构，重复执行也不会破坏旧数据。
             *
             * @param db 迁移期可写的 SQLite 数据库
             */
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `voice_waveforms` (" +
                        "`path` TEXT NOT NULL, " +
                        "`bars` INTEGER NOT NULL, " +
                        "`data` TEXT NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`path`))",
                )
            }
        }

        /**
         * 在 Room 打开之前读取数据库 user_version。
         *
         * 0 = 库文件不存在（新装）；-1 = 库存在但读不出版本，按旧库处理；
         * 其余为实际版本号。只读打开，不会触发 Room 建表或迁移。
         */
        fun readUserVersion(context: Context): Int {
            val file = context.getDatabasePath(DB_NAME)
            if (!file.exists()) return 0
            return runCatching {
                SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
                    .use { it.version }
            }.getOrDefault(-1)
        }

        /** 版本高于当前（旧编号数据库）或无法判定时，需要用户确认舍弃。 */
        fun needsLegacyReset(version: Int): Boolean = version < 0 || version > CURRENT_VERSION

        /** 删除数据库主文件与 WAL / SHM / journal 附属文件。 */
        fun deleteDatabaseFiles(context: Context) {
            val base = context.getDatabasePath(DB_NAME)
            listOf(base, File(base.path + "-wal"), File(base.path + "-shm"), File(base.path + "-journal"))
                .forEach { runCatching { if (it.exists()) it.delete() } }
        }

        // ---- 单实例构建 ----
        /**
         * 获取数据库单实例。
         * @param context 上下文
         */
        fun get(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    DB_NAME,
                )
                    .addMigrations(MIGRATION_1_2)
                    .fallbackToDestructiveMigrationOnDowngrade()
                    .build()
                    .also { instance = it }
            }
    }
}
