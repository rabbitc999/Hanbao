package com.rabbitc.hanbao.core.plugin

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.rabbitc.hanbao.CompanionApp
import java.util.concurrent.TimeUnit

/**
 * 把 manifest 声明的 `timers` 注册成 WorkManager 周期任务。
 *
 * 最小周期 15 分钟（Android 系统下限，也防止插件刷屏）；work name 带插件 id 哈希，
 * 避免 id 太长触发 WorkManager 的名字限制。插件禁用时对应任务一并取消。
 */
object PluginTimerScheduler {

    private const val PREFIX = "plugin_timer_"
    private const val KEY_PLUGIN_ID = "plugin_id"
    private const val KEY_TIMER_ID = "timer_id"

    /**
     * 同步数据。
     * @param context 上下文
     * @param manifests 输入参数 manifests
     */
    fun sync(context: Context, manifests: List<PluginManifest>) {
        val work = WorkManager.getInstance(context.applicationContext)
        val desired = mutableSetOf<String>()
        manifests.filter { it.timers.isNotEmpty() }.forEach { manifest ->
            val enabled = (context.applicationContext as? CompanionApp)
                ?.pluginManager?.isEnabled(manifest.id) == true
            manifest.timers.forEach { timer ->
                val name = workName(manifest.id, timer.id)
                if (!enabled) {
                    work.cancelUniqueWork(name)
                    return@forEach
                }
                desired += name
                val minutes = timer.intervalMinutes.coerceAtLeast(15)
                val request = PeriodicWorkRequestBuilder<PluginTimerWorker>(
                    minutes.toLong(), TimeUnit.MINUTES
                ).setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                    .addTag(TAG)
                    .setInputData(
                        androidx.work.Data.Builder()
                            .putString(KEY_PLUGIN_ID, manifest.id)
                            .putString(KEY_TIMER_ID, timer.id)
                            .build()
                    ).build()
                work.enqueueUniquePeriodicWork(
                    name, ExistingPeriodicWorkPolicy.UPDATE, request
                )
            }
        }
        // ---- 主动触发检查：有启用的 daily / idle 触发器时挂一个 15 分钟周期任务 ----
        // WorkManager 周期下限就是 15 分钟，触发器评估器对 daily 给 ±8 分钟宽容窗口，
        // 冷却表负责去重；没有这类声明时立刻取消，不空跑。
        val needsTriggerCheck = manifests.any { manifest ->
            val enabled = (context.applicationContext as? CompanionApp)
                ?.pluginManager?.isEnabled(manifest.id) == true
            enabled && manifest.triggers.any { it.isValid && it.type in setOf("daily", "idle") }
        }
        if (needsTriggerCheck) {
            val request = PeriodicWorkRequestBuilder<PluginTimerWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                .addTag(TAG)
                .build()
            work.enqueueUniquePeriodicWork(
                TRIGGER_CHECK_WORK, ExistingPeriodicWorkPolicy.UPDATE, request,
            )
        } else {
            work.cancelUniqueWork(TRIGGER_CHECK_WORK)
        }
        // 清掉 manifest 里已经删掉的定时器（只处理带本前缀的 tag）
        runCatching {
            work.getWorkInfosByTag(TAG).get()?.forEach { info ->
                val name = info.tags.firstOrNull { it.startsWith(PREFIX) }
                if (name != null && name !in desired) work.cancelWorkById(info.id)
            }
        }
    }

    /**
     * 生成后台任务名。
     * @param pluginId 输入参数 pluginId
     * @param timerId 输入参数 timerId
     */
    private fun workName(pluginId: String, timerId: String): String =
        PREFIX + (pluginId + "_" + timerId).hashCode().toUInt().toString(36)

    private const val TAG = "plugin_timer"
    private const val TRIGGER_CHECK_WORK = "plugin_trigger_check"
}
