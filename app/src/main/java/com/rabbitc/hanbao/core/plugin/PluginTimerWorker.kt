package com.rabbitc.hanbao.core.plugin

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.rabbitc.hanbao.CompanionApp
import com.rabbitc.hanbao.core.data.db.AppDatabase
import java.time.LocalTime

/**
 * 插件后台到点回调：既处理 manifest.timers 的 `on_timer(id)`，也承担 `daily` / `idle` 主动触发评估。
 *
 * 后台只做受控动作（当前只有带 `system:notify` 的通知），绝不自动发消息 / 跳外部应用；
 * 无 POST_NOTIFICATIONS 权限或冷却期内由 [PluginNotifier] / [PluginTriggerEvaluator] 静默收敛。
 */
class PluginTimerWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {

    /**
     * 执行后台任务。
     * @return Result
     */
    override suspend fun doWork(): Result {
        val manager = (applicationContext as? CompanionApp)?.pluginManager ?: return Result.success()
        val pluginId = inputData.getString(KEY_PLUGIN_ID)
        val timerId = inputData.getString(KEY_TIMER_ID)
        val now = System.currentTimeMillis()
        runCatching {
            // ---- 定时器回调：on_timer → 受控动作 ----
            if (pluginId != null && timerId != null) {
                val action = manager.onTimer(timerId) ?: return@runCatching
                manager.deliverAction(pluginId, action)
            }
            // ---- 主动触发：daily / idle 由宿主统一评估，每 15 分钟一次 ----
            val clock = LocalTime.now()
            manager.evaluateTriggers(
                PluginTriggerEvaluator.Request(
                    kind = "daily", hour = clock.hour, minute = clock.minute, nowMillis = now,
                ),
            )
            val lastInput = AppDatabase.get(applicationContext).messageDao().lastUserInputAt()
                ?: now
            val idleMinutes = ((now - lastInput) / 60_000L).coerceAtLeast(0).toInt()
            manager.evaluateTriggers(
                PluginTriggerEvaluator.Request(
                    kind = "idle", idleMinutes = idleMinutes, nowMillis = now,
                ),
            )
        }.onFailure {
            android.util.Log.w("PluginTimer", "plugin background trigger failed", it)
        }
        return Result.success()
    }

    companion object {
        const val KEY_PLUGIN_ID = "plugin_id"
        const val KEY_TIMER_ID = "timer_id"
    }
}
