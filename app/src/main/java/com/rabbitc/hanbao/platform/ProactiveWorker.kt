package com.rabbitc.hanbao.platform

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.rabbitc.hanbao.core.ai.AiServiceResolver
import com.rabbitc.hanbao.core.ai.ChatMessage
import com.rabbitc.hanbao.core.ai.AiClient
import com.rabbitc.hanbao.core.companion.PersonaSettings
import com.rabbitc.hanbao.core.data.db.AppSettingsDao
import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.core.data.db.CompanionEntity
import com.rabbitc.hanbao.core.data.db.ConversationEntity
import com.rabbitc.hanbao.core.data.db.MessageEntity
import com.rabbitc.hanbao.core.data.db.getInt
import com.rabbitc.hanbao.core.data.db.getString
import com.rabbitc.hanbao.core.data.db.setInt
import com.rabbitc.hanbao.core.data.db.setString
import com.rabbitc.hanbao.core.prompt.PromptAssembler
import com.rabbitc.hanbao.ui.chat.ConversationPresence
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * 主动消息：角色级能力，定期检查开启该能力的角色是否安静得够久，
 * 满足条件且不在免打扰时段时，让角色主动发一条很短的消息（写进最新会话）并弹出通知。
 *
 * 发送时机随机化：每个角色配置"最短 / 最长安静分钟数"形成一个窗口，
 * 每轮检查在窗口内随机抽一个延迟，安静时间超过抽中的延迟才可能发送，
 * 所以不再是固定阈值触发的"定时发送"。未配置窗口时回落 60～180 分钟。
 *
 * 硬边界（在角色筛选处早退，连模型请求、插消息与通知都不会发生）：
 * 军师角色、关闭关系系统的角色、未开启主动消息开关的角色（默认关）都不参与。
 * 多角色同时满足时每轮最多发一条，选安静得最久的那个，控制 Token 消耗。
 */
class ProactiveWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    /**
     * 执行后台任务。
     * @return Result
     */
    override suspend fun doWork(): Result {
        val db = AppDatabase.get(applicationContext)
        val settings = db.appSettingsDao()

        // ---- 角色级筛选：开关 + 非军师 + 关系开启，三者缺一不可 ----
        val candidates = db.companionDao().getAll().filter { c ->
            val p = c.personalityJson
            PersonaSettings.proactiveEnabledOf(p) &&
                !PersonaSettings.isAdvisor(p) &&
                PersonaSettings.relationEnabledOf(p)
        }
        if (candidates.isEmpty()) return Result.success()

        val nowMs = System.currentTimeMillis()
        // 每轮最多选一个角色：在窗口内随机抽延迟，安静够久才算候选，最后取安静最久的
        var chosen: CompanionEntity? = null
        var chosenIdleMinutes = -1
        for (companion in candidates) {
            val p = companion.personalityJson
            // ---- 角色级免打扰时段：默认开（夜间静默），支持跨零点区间 ----
            if (PersonaSettings.quietEnabledOf(p)) {
                val now = LocalTime.now()
                if (inQuietHours(
                        PersonaSettings.quietStartMinuteOf(p),
                        PersonaSettings.quietEndMinuteOf(p),
                        now.hour * 60 + now.minute,
                    )
                ) {
                    continue
                }
            }
            // ---- 角色级每日上限：0 不限，按角色计数，跨天自动重置 ----
            val dailyLimit = PersonaSettings.proactiveDailyLimitOf(p)
            if (dailyLimit > 0 && sentCountOf(settings, companion.id) >= dailyLimit) continue

            val lastMessageTime = db.messageDao().lastMessageTime(companion.id) ?: continue
            val idleMinutes = ((nowMs - lastMessageTime) / 60000).toInt()
            // ---- 随机发送窗口：[最短，最长]，未配置回落 60～180 ----
            val lower = PersonaSettings.proactiveMinMinutesOf(p)
                .takeIf { it > 0 } ?: PersonaSettings.DEFAULT_PROACTIVE_MIN_MINUTES
            val upper = maxOf(
                PersonaSettings.proactiveMaxMinutesOf(p)
                    .takeIf { it > 0 } ?: PersonaSettings.DEFAULT_PROACTIVE_MAX_MINUTES,
                lower,
            )
            val delayMinutes = lower + Random.nextInt(upper - lower + 1)
            if (idleMinutes >= delayMinutes && idleMinutes > chosenIdleMinutes) {
                chosen = companion
                chosenIdleMinutes = idleMinutes
            }
        }
        val companion = chosen ?: return Result.success()

        val text = withContext(Dispatchers.IO) { composeMessage(db, companion, chosenIdleMinutes * 60L) }
        val content = text.ifBlank { "想你了，回来聊聊天吧" }
        if (text.isNotBlank()) {
            appendMessage(db, companion, text)
            // 发送成功才计数，失败（模型报错走兜底不发）不占每日额度
            if (PersonaSettings.proactiveDailyLimitOf(companion.personalityJson) > 0) {
                incrementDailyCount(settings, companion.id)
            }
        }

        if (!ConversationPresence.isShowingSingle(companion.id)) {
            db.companionDao().addUnread(companion.id)
            ConversationNotifier.notifySingle(
                context = applicationContext,
                companionId = companion.id,
                companionName = companion.name,
                content = content,
                avatarRef = companion.avatarUri,
            )
        }
        return Result.success()
    }

    /**
     * 是否处于免打扰时段；纯函数便于单测。
     *
     * 支持跨零点：起始大于结束（如 23:00 到次日 8:00）时，当前时间
     * 晚于起始或早于结束都算在时段内；起始等于结束视为零长度区间，
     * 即不免打扰（想完全关闭请用免打扰开关，不要把两个滑杆拉到同一时间）。
     *
     * @param quietStartMinute 起始分钟数（当天 0 点起算）
     * @param quietEndMinute 结束分钟数（当天 0 点起算）
     * @param nowMinute 当前分钟数（当天 0 点起算）
     */
    private fun inQuietHours(quietStartMinute: Int, quietEndMinute: Int, nowMinute: Int): Boolean {
        if (quietStartMinute == quietEndMinute) return false
        return if (quietStartMinute < quietEndMinute) {
            nowMinute in quietStartMinute until quietEndMinute
        } else {
            nowMinute >= quietStartMinute || nowMinute < quietEndMinute
        }
    }

    /**
     * 让模型写一句自然的开场白；失败就返回空串，用兜底文案。
     *
     * 只会在非军师且关系开启的角色上调用；情绪开关按角色传入，
     * 避免关掉情绪的陪伴角色仍在主动消息里带情绪 prompt。
     * 陪伴模式生效时，系统提示不注入空闲时长，也不允许催问或责怪。
     */
    private suspend fun composeMessage(db: AppDatabase, companion: CompanionEntity, idleSeconds: Long): String {
        return runCatching {
            val endpoint = AiServiceResolver(db).resolve(companion)
            val system = PromptAssembler.buildSystemPrompt(
                companion,
                // 主动消息也要叫对：我的信息里的昵称只进可变区
                userNickname = com.rabbitc.hanbao.core.user.UserPrefs.nickname(applicationContext),
                moodEnabled = PersonaSettings.moodEnabledOf(companion.personalityJson),
            )
            // 陪伴模式开启时不把多久没说话喂给模型，避免主动消息变成催促或责怪；
            // 未开陪伴模式才保留空闲时长描述。
            val nudge = if (PersonaSettings.companionModeAppliesOf(companion.personalityJson)) {
                ChatMessage(
                    "user",
                    "（系统提示：请主动发一条很短的消息，1～2 句，像平时发微信那样自然，" +
                        "可以带一点语气或小动作；不要提到隔了多久，也不要催问或责怪对方，" +
                        "不要提到这是系统提醒。）",
                )
            } else {
                ChatMessage(
                    "user",
                    "（系统提示：对方已经有 ${describeIdle(idleSeconds)} 没有说话了。请主动发一条很短的消息，1～2 句，" +
                        "像平时发微信那样自然，可以带一点语气或小动作，不要提到这是系统提醒。）",
                )
            }
            AiClient()
                .completeChat(
                    endpoint.copy(
                        maxOutputTokens = minOf(endpoint.maxOutputTokens, 160),
                    ),
                    listOf(ChatMessage("system", system), nudge),
                )
                .trim()
        }.getOrDefault("")
    }

    /**
     * 生成空闲状态描述。
     * @param seconds 输入参数 seconds
     */
    private fun describeIdle(seconds: Long): String = when {
        seconds < 60 -> "${seconds} 秒"
        seconds < 3600 -> "${seconds / 60} 分钟"
        else -> "${seconds / 3600} 小时"
    }

    /**
     * 指定角色今日已发送的主动消息条数；日期键不是今天时视为 0。
     *
     * 计数键带角色 id：每日上限改为角色级后，各角色独立计算额度。
     *
     * @param settings 应用设置表
     * @param companionId 角色标识
     */
    private suspend fun sentCountOf(settings: AppSettingsDao, companionId: Long): Int {
        val today = LocalDate.now().toString()
        if (settings.getString(sentDayKey(companionId), "") != today) return 0
        return settings.getInt(sentCountKey(companionId), 0)
    }

    /**
     * 指定角色今日主动消息计数加一。
     *
     * 只在发送成功后调用；跨天时旧计数连同旧日期一起被覆盖，天然完成重置。
     *
     * @param settings 应用设置表
     * @param companionId 角色标识
     */
    private suspend fun incrementDailyCount(settings: AppSettingsDao, companionId: Long) {
        settings.setString(sentDayKey(companionId), LocalDate.now().toString())
        settings.setInt(sentCountKey(companionId), sentCountOf(settings, companionId) + 1)
    }

    /** 角色级"今日已发送日期"存储键。 */
    private fun sentDayKey(companionId: Long) = "proactive_sent_day_$companionId"

    /** 角色级"今日已发送条数"存储键。 */
    private fun sentCountKey(companionId: Long) = "proactive_sent_count_$companionId"

    /** 把主动消息写进最新会话（没有会话就建一个），回到聊天页就能看到。 */
    private suspend fun appendMessage(db: AppDatabase, companion: CompanionEntity, text: String) {
        val conversation = db.conversationDao().getLatest(companion.id)
            ?: run {
                val created = ConversationEntity(companionId = companion.id, title = "与${companion.name}的对话")
                val id = db.conversationDao().upsert(created)
                db.conversationDao().getById(id) ?: created.copy(id = id)
            }
        db.messageDao().upsert(
            MessageEntity(conversationId = conversation.id, role = "assistant", content = text),
        )
        db.conversationDao().touch(conversation.id)
    }

    companion object {
        const val CHANNEL_ID = "proactive_messages"
        const val NOTIFICATION_ID = 1001
        const val WORK_NAME = "proactive_check"

        /**
         * 启用/停用定期检查（每 15 分钟检查一次条件）。
         *
         * 角色级化之后不再有全局开关：worker 常驻排队，没有角色开启能力时
         * 会在角色筛选处立即退出，开销可以忽略。
         */
        fun schedule(context: Context, enabled: Boolean = true) {
            val wm = WorkManager.getInstance(context)
            if (enabled) {
                wm.enqueueUniquePeriodicWork(
                    WORK_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    PeriodicWorkRequestBuilder<ProactiveWorker>(15, TimeUnit.MINUTES).build(),
                )
            } else {
                wm.cancelUniqueWork(WORK_NAME)
            }
        }
    }
}
