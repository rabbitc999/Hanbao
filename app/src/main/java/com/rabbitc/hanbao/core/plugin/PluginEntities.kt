package com.rabbitc.hanbao.core.plugin

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.serialization.Serializable

// ---- 设置与状态实体 ----
/**
 * 插件设置项。
 *
 * 主键 (pluginId, key) 天然隔离插件命名空间。`value` 对普通类型是字符串化结果，
 * 对 `secret` 类型是 `ApiKeyVault` 的 `ks:` 引用（明文永不落库）。
 * `type` 冗余 manifest 声明，读回时不必再解析 manifest。
 */
@Serializable
@Entity(tableName = "plugin_settings", primaryKeys = ["pluginId", "key"])
data class PluginSettingEntity(
    val pluginId: String,
    val key: String,
    val value: String,
    val type: String,
    val updatedAt: Long = System.currentTimeMillis(),
)

/** 插件运行时状态：开关、已装版本、连续失败数。 */
@Serializable
@Entity(tableName = "plugin_state")
data class PluginStateEntity(
    @PrimaryKey val pluginId: String,
    val enabled: Boolean = false,
    val version: String = "",
    val failedCount: Int = 0,
    val installedAt: Long = System.currentTimeMillis(),
)

// ---- 设置与状态 DAO ----
/** 插件设置表的读写入口。 */
@Dao
interface PluginSettingDao {
    /**
     * 读取全部。
     * @param pluginId 输入参数 pluginId
     */
    @Query("SELECT * FROM plugin_settings WHERE pluginId = :pluginId")
    suspend fun allFor(pluginId: String): List<PluginSettingEntity>

    /**
     * 读取指定项。
     * @param pluginId 输入参数 pluginId
     * @param key 键名
     */
    @Query("SELECT * FROM plugin_settings WHERE pluginId = :pluginId AND `key` = :key")
    suspend fun get(pluginId: String, key: String): PluginSettingEntity?

    /**
     * 写入指定项。
     * @param entry 设置项
     */
    @Upsert
    suspend fun put(entry: PluginSettingEntity)

    /**
     * 删除全部。
     * @param pluginId 输入参数 pluginId
     */
    @Query("DELETE FROM plugin_settings WHERE pluginId = :pluginId")
    suspend fun deleteAllFor(pluginId: String)
}

/** 插件运行时状态表的读写入口。 */
@Dao
interface PluginStateDao {
    /**
     * 读取全部。
     * @return 插件状态列表
     */
    @Query("SELECT * FROM plugin_state")
    suspend fun all(): List<PluginStateEntity>

    /**
     * 读取指定项。
     * @param pluginId 输入参数 pluginId
     */
    @Query("SELECT * FROM plugin_state WHERE pluginId = :pluginId")
    suspend fun get(pluginId: String): PluginStateEntity?

    /**
     * 写入指定项。
     * @param entry 设置项
     */
    @Upsert
    suspend fun put(entry: PluginStateEntity)

    /**
     * 删除。
     * @param pluginId 输入参数 pluginId
     */
    @Query("DELETE FROM plugin_state WHERE pluginId = :pluginId")
    suspend fun delete(pluginId: String)
}

// ---- 日志实体 ----
/**
 * 插件结构化运行日志：`host_log(...)`、宿主侧加载/启停/网络与工具调用统一按行落库。
 *
 * [category] 区分 plugin（Lua 日志）/ tool（工具协议审计）/ host（宿主能力调用）/ system（启停）；
 * 工具行额外带 [toolName] / [durationMs] / [ok]，便于在插件设置页按类别筛选排查。
 * 敏感值由 [PluginLogSanitizer] 在写入前脱敏，页面只读最近有限条。
 */
@Serializable
@Entity(tableName = "plugin_logs")
data class PluginLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** 已格式化的单行日志，最多 [PluginAudit.MAX_LINE_CHARS] 字。 */
    val line: String,
    val createdAt: Long = System.currentTimeMillis(),
    val pluginId: String = "",
    val category: String = "plugin",
    val level: String = "INFO",
    val toolName: String = "",
    val durationMs: Long = 0L,
    val ok: Boolean = true,
)

// ---- 日志 DAO ----
/** 插件日志表的读写入口。 */
@Dao
interface PluginLogDao {
    /**
     * 追加一条日志。
     * @param entry 日志行
     */
    @Insert
    suspend fun insert(entry: PluginLogEntity)

    /**
     * 只保留最近 [keep] 条，避免日志表无限增长。
     * @param keep 保留条数
     */
    @Query(
        "DELETE FROM plugin_logs WHERE id NOT IN " +
            "(SELECT id FROM plugin_logs ORDER BY id DESC LIMIT :keep)"
    )
    suspend fun trim(keep: Int)

    /**
     * 删除 [cutoff] 之前的过期日志：数据库只保留最近 30 天（见 PluginAudit.RETENTION_DAYS）。
     * @param cutoff 截止时间（毫秒时间戳，含）
     */
    @Query("DELETE FROM plugin_logs WHERE createdAt < :cutoff")
    suspend fun deleteBefore(cutoff: Long)

    /** 按新→旧取最近 [limit] 条，供插件设置页日志面板使用。 */
    @Query("SELECT * FROM plugin_logs ORDER BY id DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<PluginLogEntity>

    /** 按类别筛选（tool / host / plugin / system）。 */
    @Query("SELECT * FROM plugin_logs WHERE category = :category ORDER BY id DESC LIMIT :limit")
    suspend fun recentByCategory(category: String, limit: Int): List<PluginLogEntity>

    /** 按插件筛选。 */
    @Query("SELECT * FROM plugin_logs WHERE pluginId = :pluginId ORDER BY id DESC LIMIT :limit")
    suspend fun recentForPlugin(pluginId: String, limit: Int): List<PluginLogEntity>

    /** 清空全部日志；界面入口必须二次确认。 */
    @Query("DELETE FROM plugin_logs")
    suspend fun clear()
}
