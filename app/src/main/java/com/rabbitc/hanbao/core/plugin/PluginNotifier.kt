package com.rabbitc.hanbao.core.plugin

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.rabbitc.hanbao.R
import com.rabbitc.hanbao.ui.main.MainActivity
import java.util.concurrent.ConcurrentHashMap

/**
 * 插件通知通道：承接 `system:notify` 权限下的 `host_notify` 与 `notify` 动作。
 *
 * 与角色主动消息分开建 channel，用户能单独管控插件打扰；
 * 无 POST_NOTIFICATIONS 权限静默跳过，频率上限与标题/正文截断在执行层做死，
 * 防止插件借主动触发刷屏。
 */
object PluginNotifier {

    // ---- 通道与限流常量 ----
    private const val CHANNEL_ID = "plugin_notices"
    const val MAX_TITLE_CHARS = 60
    const val MAX_BODY_CHARS = 240
    /** 单个插件每 60 秒最多发几条通知。 */
    const val MAX_PER_MINUTE = 3
    private const val WINDOW_MS = 60_000L

    /** 进程级通知时间窗，key 为 pluginId。 */
    private val recent = ConcurrentHashMap<String, MutableList<Long>>()

    // ---- 频率闸门 ----
    /**
     * 频率闸门（纯 JVM 可测）：只保留最近一分钟的时间戳，超限直接拒。
     * @param pluginId 插件 id
     * @param nowMillis 当前毫秒时间戳
     * @param store 时间窗存储，单测可传普通 map
     */
    fun allow(
        pluginId: String,
        nowMillis: Long = System.currentTimeMillis(),
        store: ConcurrentHashMap<String, MutableList<Long>> = recent,
    ): Boolean {
        val times = store.computeIfAbsent(pluginId) { ArrayList() }
        times.removeAll { nowMillis - it > WINDOW_MS }
        if (times.size >= MAX_PER_MINUTE) return false
        times += nowMillis
        return true
    }

    // ---- 通知发送 ----
    /** 发一条插件通知；返回 false 表示无权限、超频或系统拒绝。 */
    fun notify(context: Context, pluginId: String, title: String, body: String): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return false
        if (!allow(pluginId)) return false
        val safeTitle = title.trim().take(MAX_TITLE_CHARS).ifBlank { "插件提醒" }
        val safeBody = body.trim().replace('\r', ' ').take(MAX_BODY_CHARS)
        if (safeBody.isEmpty()) return false
        return runCatching {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "插件提醒", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "插件的定时与条件提醒"
                },
            )
            // 点通知只回到首页，不直接跳插件画布：插件画布需要工具上下文，冷启动点开会无参失败。
            val open = android.app.PendingIntent.getActivity(
                context, pluginId.hashCode(),
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(safeTitle)
                .setContentText(safeBody)
                .setStyle(NotificationCompat.BigTextStyle().bigText(safeBody))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            manager.notify(notificationId(pluginId), notification)
            true
        }.getOrDefault(false)
    }

    // ---- 通知标识 ----
    /** 通知 id 只由插件 id 决定，同一插件的新提醒覆盖旧的，不堆一栏。 */
    internal fun notificationId(pluginId: String): Int =
        9000 + (pluginId.hashCode().toUInt() % 10_000u).toInt()
}
