package com.rabbitc.hanbao.platform

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.rabbitc.hanbao.R
import com.rabbitc.hanbao.core.voice.SpeechText
import com.rabbitc.hanbao.ui.avatar.AvatarLoader
import com.rabbitc.hanbao.ui.chat.ChatActivity

/**
 * 新消息系统通知。
 *
 * 主动消息 Worker 和普通聊天回复都走这里：点通知直接落到对应会话，而不是只打开主页。
 * 没有 POST_NOTIFICATIONS 权限就静默跳过，权限在设置页申请。
 */
object ConversationNotifier {

    private const val CHANNEL_ID = "chat_messages"

    // ---- 单条通知入口 ----
    // 通知 id 按角色 id 偏移，同一角色的新消息覆盖旧通知，避免通知栏堆叠。
    /** 通知单条。 */
    fun notifySingle(
        context: Context,
        companionId: Long,
        companionName: String,
        content: String,
        unread: Int = 1,
        avatarRef: String? = null,
    ) = notify(
        context = context,
        notificationId = (1000L + companionId).toInt(),
        companionId = companionId,
        avatarRef = avatarRef,
        title = companionName,
        content = content,
        unread = unread,
        intent = ChatActivity.intent(context, companionId),
    )

    // ---- 权限检查与通知构建 ----
    // 无通知权限时静默返回；正文先洗成单行预览，避免画图源码进通知栏。
    /** 发送通知。 */
    private fun notify(
        context: Context,
        notificationId: Int,
        companionId: Long,
        avatarRef: String?,
        title: String,
        content: String,
        unread: Int,
        intent: Intent,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "新消息", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "角色的新消息"
                    enableVibration(true)
                    setShowBadge(true)
                },
            )
        }
        val open = PendingIntent.getActivity(
            context,
            notificationId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // 正文里可能混着画图的 ```svg 源码，通知栏只能显示一行文字，先洗成预览
        val preview = SpeechText.preview(content, 120)
        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(preview)
            .setStyle(NotificationCompat.BigTextStyle().bigText(preview))
            .setNumber(unread)
            .setContentIntent(open)
            .setAutoCancel(true)
        // 通知栏右侧大图标用角色自己的头像（自定义上传优先，否则预设头像），替掉系统默认占位
        AvatarLoader.notificationBitmap(context, companionId, avatarRef)?.let { builder.setLargeIcon(it) }
        val notification = builder.build()
        manager.notify(notificationId, notification)
    }
}
