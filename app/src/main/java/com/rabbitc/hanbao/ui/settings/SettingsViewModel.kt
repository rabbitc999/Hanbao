package com.rabbitc.hanbao.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.ui.DbViewModelFactory
import kotlinx.coroutines.launch

/**
 * 设置页业务逻辑：聊天显示开关与清除全部数据。
 *
 * 主动消息已整体改为角色级能力（存 `personalityJson`，角色编辑页配置），
 * 这里不再持有任何全局主动消息状态；旧的全局键留在表里但无人读取。
 */
class SettingsViewModel(private val db: AppDatabase) : ViewModel() {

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
