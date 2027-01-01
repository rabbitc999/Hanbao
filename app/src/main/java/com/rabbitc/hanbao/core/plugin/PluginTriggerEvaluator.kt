package com.rabbitc.hanbao.core.plugin

import java.time.LocalTime
import java.util.concurrent.ConcurrentMap

/**
 * 插件主动触发评估器（纯 JVM，可单测）。
 *
 * 为什么由宿主统一评估而不是让插件自己轮询：
 * 1. 沙箱里没有 `os.execute` / 后台 Service，插件无法也不该高频自唤醒；
 * 2. 冷却、去重、每轮投递上限集中在宿主，一个坏插件刷不出通知风暴；
 * 3. 与 [PluginTimerScheduler] 的 WorkManager 周期任务共用安全点，任何触发都先入
 *    Manager 的串行流程，绝不在 Lua 调用栈里重入。
 *
 * 支持三类条件（见 [PluginTrigger]）：`keyword`（用户发送文本命中）、
 * `daily`（本地时刻到达）、`idle`（距上次输入空闲超过阈值）。
 */
object PluginTriggerEvaluator {

    // ---- 评估上限与时间窗 ----
    /** 单次评估最多放行几条命中，防止一条消息唤起过多插件。 */
    const val MAX_HITS_PER_EVAL = 4
    /** 关键词匹配前对输入文本截断，避免超长文本拖慢扫描。 */
    const val MAX_TEXT_CHARS = 2_000
    /** daily 触发的宽容窗口（分钟）：WorkManager 周期最小 15 分钟，不能卡死在某一分钟。 */
    const val DAILY_WINDOW_MINUTES = 8

    // ---- 输入与声明模型 ----
    /** 一次评估的输入快照；无对应维度的字段给负值 / 空串即表示本次不检这类条件。 */
    data class Request(
        val kind: String,
        val text: String = "",
        val hour: Int = -1,
        val minute: Int = -1,
        val idleMinutes: Int = -1,
        val nowMillis: Long = System.currentTimeMillis(),
    )

    /** 参与评估的一条声明：插件 id + manifest 里的触发条件。 */
    data class Candidate(val pluginId: String, val trigger: PluginTrigger)

    /** 命中的一条触发，给 Manager 调 `on_trigger` 用。 */
    data class Hit(
        val pluginId: String,
        val triggerId: String,
        val type: String,
        val reason: String,
    )

    // ---- 冷却键与单条匹配 ----
    /** 冷却表 key：`pluginId:triggerId`，同一触发器的冷却互不干扰。 */
    fun cooldownKey(pluginId: String, triggerId: String): String = "$pluginId:$triggerId"

    // keyword 忽略大小写且先截断输入；daily 用分钟差落在宽容窗口内判定，不跨日取模；idle 的阈值解析失败视为永不满足。
    /**
     * 判断单条声明是否命中本次输入；不检查冷却，冷却由 [evaluate] 统一维护。
     */
    fun matches(trigger: PluginTrigger, req: Request): Boolean {
        if (!trigger.isValid || trigger.type != req.kind) return false
        return when (trigger.type) {
            "keyword" -> req.text.take(MAX_TEXT_CHARS).contains(trigger.value.trim(), ignoreCase = true)
            "daily" -> {
                if (req.hour !in 0..23 || req.minute !in 0..59) return false
                val parts = trigger.value.split(':')
                val target = parts.getOrNull(0)?.toIntOrNull()?.times(60)
                    ?.plus(parts.getOrNull(1)?.toIntOrNull() ?: -1) ?: return false
                val now = req.hour * 60 + req.minute
                kotlin.math.abs(now - target) <= DAILY_WINDOW_MINUTES
            }
            "idle" -> req.idleMinutes >= (trigger.value.toIntOrNull() ?: Int.MAX_VALUE)
            else -> false
        }
    }

    // ---- 批量评估 ----
    /**
     * 评估全部声明并执行冷却去重：命中后立刻写 [lastFired]，避免同一轮重复投递。
     *
     * @param candidates 已启用且声明了 `on_trigger` 的插件触发器快照
     * @param req 本次评估输入
     * @param lastFired 进程级冷却表（调用方持久化在 Manager 里）
     * @param maxHits 本次最多放行条数
     */
    fun evaluate(
        candidates: List<Candidate>,
        req: Request,
        lastFired: ConcurrentMap<String, Long>,
        maxHits: Int = MAX_HITS_PER_EVAL,
    ): List<Hit> {
        val hits = ArrayList<Hit>(maxHits)
        for (candidate in candidates) {
            if (hits.size >= maxHits) break
            val trigger = candidate.trigger
            if (!matches(trigger, req)) continue
            val key = cooldownKey(candidate.pluginId, trigger.id)
            val previous = lastFired[key]
            val cooldownMs = trigger.cooldownMinutes * 60_000L
            if (previous != null && req.nowMillis - previous < cooldownMs) continue
            lastFired[key] = req.nowMillis
            hits += Hit(
                pluginId = candidate.pluginId,
                triggerId = trigger.id,
                type = trigger.type,
                reason = when (trigger.type) {
                    "keyword" -> "关键词命中"
                    "daily" -> "到达每日时刻 ${trigger.value}"
                    else -> "空闲超过 ${trigger.value} 分钟"
                },
            )
        }
        return hits
    }

    // ---- 本地时刻 ----
    /** 当前本地时刻的小时 / 分钟，纯函数包装便于复用。 */
    fun localTime(now: LocalTime = LocalTime.now()): Pair<Int, Int> = now.hour to now.minute
}
