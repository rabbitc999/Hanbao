package com.rabbitc.hanbao.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.core.data.db.getBool
import com.rabbitc.hanbao.core.data.db.getInt
import com.rabbitc.hanbao.core.data.db.setBool
import com.rabbitc.hanbao.core.data.db.setInt
import com.rabbitc.hanbao.ui.DbViewModelFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** 设置页业务逻辑：主动消息开关 / 空闲时长 / 免打扰时段 / 清除全部数据。 */
class SettingsViewModel(private val db: AppDatabase) : ViewModel() {

    // ---- 设置状态与异步加载 ----
    /** 主动消息总开关；从设置表异步读取，关闭时不安排主动触发。 */
    val proactiveEnabled = MutableStateFlow(false)

    /** 安静多久后主动发消息（分钟，最短 15，步进 15）。 */
    val idleMinutes = MutableStateFlow(8 * 60)
    /** 免打扰起始小时，取本地时区的 0 到 23。 */
    val quietStart = MutableStateFlow(22)
    /** 免打扰结束小时，取本地时区的 0 到 23；可以跨零点，如从夜间到次日清晨。 */
    val quietEnd = MutableStateFlow(8)

    init {
        viewModelScope.launch {
            proactiveEnabled.value = db.appSettingsDao().getBool("proactive_enabled", false)
            // 读不到分钟值时按小时换算一次
            val minutes = db.appSettingsDao().getInt("proactive_idle_minutes", 0)
            idleMinutes.value = if (minutes > 0) {
                minutes
            } else {
                db.appSettingsDao().getInt("proactive_idle_hours", 8) * 60
            }
            quietStart.value = db.appSettingsDao().getInt("quiet_start_hour", 22)
            quietEnd.value = db.appSettingsDao().getInt("quiet_end_hour", 8)
        }
    }

    // ---- 设置项写入 ----
    /**
     * 设置主动。
     *
     * @param enabled 是否启用
     */
    fun setProactive(enabled: Boolean) {
        proactiveEnabled.value = enabled
        viewModelScope.launch { db.appSettingsDao().setBool("proactive_enabled", enabled) }
    }

    /**
     * 设置IdleMinutes。
     *
     * @param minutes minutes
     */
    fun setIdleMinutes(minutes: Int) {
        idleMinutes.value = minutes
        viewModelScope.launch {
            db.appSettingsDao().setInt("proactive_idle_minutes", minutes)
            // 同步写一份小时数
            db.appSettingsDao().setInt("proactive_idle_hours", (minutes / 60).coerceAtLeast(1))
        }
    }

    /**
     * 设置QuietStart。
     *
     * @param h 高度
     */
    fun setQuietStart(h: Int) {
        quietStart.value = h
        viewModelScope.launch { db.appSettingsDao().setInt("quiet_start_hour", h) }
    }

    /**
     * 设置QuietEnd。
     *
     * @param h 高度
     */
    fun setQuietEnd(h: Int) {
        quietEnd.value = h
        viewModelScope.launch { db.appSettingsDao().setInt("quiet_end_hour", h) }
    }

    // ---- 数据清除与工厂入口 ----
    /** 彻底清除全部本地数据，完成后回调。 */
    fun clearAll(onDone: () -> Unit) {
        viewModelScope.launch {
            db.clearAllTables()
            onDone()
        }
    }

    companion object {
        /**
         * 构造 ViewModelProvider.Factory。
         * 统一封装依赖注入入口。
         *
         * @param context 上下文
         */
        fun factory(context: Context) = DbViewModelFactory(context) { SettingsViewModel(it) }
    }
}
