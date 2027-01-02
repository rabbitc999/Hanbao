package com.rabbitc.hanbao.ui.companion

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.rabbitc.hanbao.core.companion.PersonaSettings
import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.core.data.db.CompanionEntity
import com.rabbitc.hanbao.core.theme.ThemeStyle
import com.rabbitc.hanbao.databinding.ActivityProactiveRoleSettingsBinding
import com.rabbitc.hanbao.ui.MetroInsets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/**
 * 主动消息设置页（角色级，独立成页）：从角色编辑页进入，按角色 id 配置。
 *
 * 页面职责：
 * - 开关本角色是否参与主动消息（默认关；军师与关闭关系系统的角色只显示提示）；
 * - 随机发送窗口：最短 / 最长安静分钟数，最终发送时机在窗口内随机决定，不是固定阈值；
 * - 免打扰时段（30 分钟步进、可跨零点）与每日条数上限。
 *
 * 落库方式为外科手术式改键：只替换 personalityJson 里主动消息相关键，
 * 其余字段（关系档案、提示词增强、性格标签等）原样保留，
 * 避免本页重编整份 JSON 时把没读到的配置抹掉。
 * 改动即时落库，没有保存按钮；返回角色编辑页后由其 onResume 重读同步。
 */
class ProactiveRoleSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityProactiveRoleSettingsBinding
    private val db by lazy { AppDatabase.get(this) }

    private var companionId = 0L
    private var entity: CompanionEntity? = null

    // ---- 角色级主动消息当前值：与 PersonaSettings 键一一对应 ----
    private var proactiveEnabled = PersonaSettings.DEFAULT_PROACTIVE_ENABLED
    private var proactiveMinMinutes = 0
    private var proactiveMaxMinutes = 0
    private var quietEnabled = PersonaSettings.DEFAULT_QUIET_ENABLED
    private var quietStartMinute = PersonaSettings.DEFAULT_QUIET_START_MINUTE
    private var quietEndMinute = PersonaSettings.DEFAULT_QUIET_END_MINUTE
    private var dailyLimit = 0

    /** 回填控件期间屏蔽监听，避免半填状态触发落库。 */
    private var loading = true

    /**
     * 初始化页面：设置主题、加载布局、绑定控件与监听器。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeStyle.applyTo(this)
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityProactiveRoleSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        MetroInsets.padHead(binding.headBar)
        binding.btnBack.setOnClickListener { finish() }
        companionId = intent.getLongExtra(EXTRA_COMPANION_ID, 0L)
        bindControls()
        lifecycleScope.launch { load() }
    }

    /** 从库中读角色与当前主动消息配置，回填控件；军师 / 关系关闭只显示提示。 */
    private suspend fun load() {
        loading = true
        val c = withContext(Dispatchers.IO) { db.companionDao().getById(companionId) }
        if (c == null) {
            finish()
            return
        }
        entity = c
        binding.title.text = "${c.name}的主动消息"
        val json = c.personalityJson
        // 军师只做顾问、关系关闭的角色不做关系化主动关怀，与 worker 的硬边界一致；
        // 这类角色不弹提示，直接隐藏全部控件
        val blocked = PersonaSettings.isAdvisor(json) || !PersonaSettings.relationEnabledOf(json)
        binding.proactiveSwitch.isVisible = !blocked
        binding.proactiveOpenLabel.isVisible = false
        if (blocked) {
            loading = false
            return
        }
        proactiveEnabled = PersonaSettings.proactiveEnabledOf(json)
        proactiveMinMinutes = PersonaSettings.proactiveMinMinutesOf(json)
        proactiveMaxMinutes = PersonaSettings.proactiveMaxMinutesOf(json)
        quietEnabled = PersonaSettings.quietEnabledOf(json)
        quietStartMinute = PersonaSettings.quietStartMinuteOf(json)
        quietEndMinute = PersonaSettings.quietEndMinuteOf(json)
        dailyLimit = PersonaSettings.proactiveDailyLimitOf(json)

        binding.proactiveSwitch.isChecked = proactiveEnabled
        binding.proactiveBox.isVisible = proactiveEnabled
        // 关闭状态时在开关下方提示"主动消息已关闭"，开启后让位给配置区
        binding.proactiveOpenLabel.isVisible = !proactiveEnabled
        binding.proactiveMinSlider.value = effectiveMin().toFloat().coerceIn(15f, 2880f)
        binding.proactiveMaxSlider.value = effectiveMax().toFloat().coerceIn(15f, 2880f)
        binding.roleQuietSwitch.isChecked = quietEnabled
        binding.roleQuietBox.isVisible = quietEnabled
        binding.roleQuietStartSlider.value = (quietStartMinute / 60f).coerceIn(0f, 23.5f)
        binding.roleQuietEndSlider.value = (quietEndMinute / 60f).coerceIn(0f, 23.5f)
        binding.roleDailyLimitSlider.value = dailyLimit.toFloat().coerceIn(0f, 20f)
        syncLabels()
        loading = false
    }

    /** 绑定全部控件监听：改动即时落库，回填期间由 [loading] 屏蔽。 */
    private fun bindControls() {
        binding.proactiveSwitch.setOnCheckedChangeListener { _, checked ->
            if (loading) return@setOnCheckedChangeListener
            proactiveEnabled = checked
            binding.proactiveBox.isVisible = checked
            binding.proactiveOpenLabel.isVisible = !checked
            // 首次开启且没配过窗口时给一组建议值：1～3 小时之间随机找你
            if (checked && proactiveMinMinutes <= 0) {
                proactiveMinMinutes = PersonaSettings.DEFAULT_PROACTIVE_MIN_MINUTES
                binding.proactiveMinSlider.value = proactiveMinMinutes.toFloat()
            }
            if (checked && proactiveMaxMinutes <= 0) {
                proactiveMaxMinutes = PersonaSettings.DEFAULT_PROACTIVE_MAX_MINUTES
                binding.proactiveMaxSlider.value = proactiveMaxMinutes.toFloat()
            }
            syncLabels()
            persist()
        }
        binding.proactiveMinSlider.addOnChangeListener { _, value, fromUser ->
            if (loading || !fromUser) return@addOnChangeListener
            proactiveMinMinutes = value.toInt()
            // 窗口下限上推上限，保证最长不小于最短
            if (proactiveMaxMinutes < proactiveMinMinutes) {
                proactiveMaxMinutes = proactiveMinMinutes
                binding.proactiveMaxSlider.value = proactiveMinMinutes.toFloat()
            }
            syncLabels()
            persist()
        }
        binding.proactiveMaxSlider.addOnChangeListener { _, value, fromUser ->
            if (loading || !fromUser) return@addOnChangeListener
            proactiveMaxMinutes = value.toInt()
            if (proactiveMaxMinutes < proactiveMinMinutes) {
                proactiveMaxMinutes = proactiveMinMinutes
                binding.proactiveMaxSlider.value = proactiveMinMinutes.toFloat()
            }
            syncLabels()
            persist()
        }
        binding.roleQuietSwitch.setOnCheckedChangeListener { _, checked ->
            if (loading) return@setOnCheckedChangeListener
            quietEnabled = checked
            binding.roleQuietBox.isVisible = checked
            syncLabels()
            persist()
        }
        binding.roleQuietStartSlider.addOnChangeListener { _, value, fromUser ->
            if (loading || !fromUser) return@addOnChangeListener
            quietStartMinute = (value * 60).toInt()
            syncLabels()
            persist()
        }
        binding.roleQuietEndSlider.addOnChangeListener { _, value, fromUser ->
            if (loading || !fromUser) return@addOnChangeListener
            quietEndMinute = (value * 60).toInt()
            syncLabels()
            persist()
        }
        binding.roleDailyLimitSlider.addOnChangeListener { _, value, fromUser ->
            if (loading || !fromUser) return@addOnChangeListener
            dailyLimit = value.toInt()
            syncLabels()
            persist()
        }
    }

    /** 生效的窗口下限：未配置时回落建议默认值 60 分钟。 */
    private fun effectiveMin(): Int =
        proactiveMinMinutes.takeIf { it > 0 } ?: PersonaSettings.DEFAULT_PROACTIVE_MIN_MINUTES

    /** 生效的窗口上限：未配置时回落建议默认值 180 分钟，且不小于下限。 */
    private fun effectiveMax(): Int =
        maxOf(
            proactiveMaxMinutes.takeIf { it > 0 } ?: PersonaSettings.DEFAULT_PROACTIVE_MAX_MINUTES,
            effectiveMin(),
        )

    /** 同步全部文案：发送窗口、免打扰区间与每日上限。 */
    private fun syncLabels() {
        binding.proactiveMinLabel.text = "最短安静 ${durationText(effectiveMin())}后可能主动找你"
        binding.proactiveMaxLabel.text = "最长安静 ${durationText(effectiveMax())}后可能主动找你"
        binding.roleQuietLabel.text = "免打扰时段：${timeText(quietStartMinute)} - ${timeText(quietEndMinute)}"
        binding.roleQuietStartLabel.text = "开始 ${timeText(quietStartMinute)}"
        binding.roleQuietEndLabel.text = "结束 ${timeText(quietEndMinute)}"
        binding.roleDailyLimitLabel.text =
            if (dailyLimit == 0) "每天不限条数" else "每天最多主动发 $dailyLimit 条"
    }

    /**
     * 把当前值写回 personalityJson 并落库。
     *
     * 外科手术式只替换主动消息相关键，其余字段原样保留；
     * 写库成功后同步本地实体，保证连续改动基于最新数据。
     */
    private fun persist() {
        val current = entity ?: return
        val json = Json
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                val obj = runCatching { json.parseToJsonElement(current.personalityJson).jsonObject }
                    .getOrDefault(JsonObject(emptyMap()))
                val updated = JsonObject(
                    obj.toMutableMap().apply {
                        put(PersonaSettings.KEY_PROACTIVE_ENABLED, JsonPrimitive(proactiveEnabled))
                        put(PersonaSettings.KEY_PROACTIVE_MIN_MINUTES, JsonPrimitive(proactiveMinMinutes))
                        put(PersonaSettings.KEY_PROACTIVE_MAX_MINUTES, JsonPrimitive(proactiveMaxMinutes))
                        put(PersonaSettings.KEY_QUIET_ENABLED, JsonPrimitive(quietEnabled))
                        put(PersonaSettings.KEY_QUIET_START_MINUTE, JsonPrimitive(quietStartMinute))
                        put(PersonaSettings.KEY_QUIET_END_MINUTE, JsonPrimitive(quietEndMinute))
                        put(PersonaSettings.KEY_PROACTIVE_DAILY_LIMIT, JsonPrimitive(dailyLimit))
                    },
                )
                val id = db.companionDao().upsert(
                    current.copy(
                        personalityJson = updated.toString(),
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
                current.copy(id = id, personalityJson = updated.toString())
            }
            entity = saved
        }
    }

    /**
     * 分钟数转中文时长，如 90 转 1 小时 30 分钟。
     *
     * @param minutes 分钟数
     */
    private fun durationText(minutes: Int): String = when {
        minutes < 60 -> "$minutes 分钟"
        minutes % 60 == 0 -> "${minutes / 60} 小时"
        else -> "${minutes / 60} 小时 ${minutes % 60} 分钟"
    }

    /**
     * 分钟数转时刻文案，如 1380 转 23:00、1425 转 23:30；支持跨零点区间的两端展示。
     *
     * @param minuteOfDay 当天 0 点起算的分钟数
     */
    private fun timeText(minuteOfDay: Int): String =
        String.format("%02d:%02d", minuteOfDay / 60, minuteOfDay % 60)

    companion object {
        private const val EXTRA_COMPANION_ID = "companion_id"

        /**
         * 构造启动本页的 Intent。
         *
         * @param context 上下文
         * @param companionId 角色标识
         */
        fun intent(context: Context, companionId: Long): Intent =
            Intent(context, ProactiveRoleSettingsActivity::class.java)
                .putExtra(EXTRA_COMPANION_ID, companionId)
    }
}
