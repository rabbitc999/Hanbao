package com.rabbitc.hanbao.ui.companion

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import com.rabbitc.hanbao.CompanionApp
import com.rabbitc.hanbao.R
import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.core.plugin.PluginSettingDef
import com.rabbitc.hanbao.core.plugin.RolePluginEnhancements
import com.rabbitc.hanbao.core.plugin.roleSettings
import com.rabbitc.hanbao.core.theme.ThemeStyle
import com.rabbitc.hanbao.databinding.ActivityCompanionPluginEnhancementBinding
import com.rabbitc.hanbao.ui.MetroInsets
import com.rabbitc.hanbao.ui.plugin.PluginSettingForm
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 角色提示词增强页：按角色维护声明了 `promptEnhancement` 的插件人设与风格设置。
 *
 * 与插件设置页共用 [PluginSettingForm]，因此 bool / choice / number / text 等控件由
 * manifest 的 `roleScoped` 项自动生成、改动即存；只列出增强类插件，天气位置等对局或
 * 运行时上下文片段插件不在此显示，也不受本页开关影响。
 *
 * 设置值落在 `CompanionEntity.personalityJson` 的 `plugin_enhancement` 字段，
 * 与情绪、关系等角色级开关同生命周期；新建角色时从 manifest 默认值快照模板。
 */
class CompanionPluginEnhancementActivity : AppCompatActivity() {
    private lateinit var binding: ActivityCompanionPluginEnhancementBinding
    private val app by lazy { application as CompanionApp }
    private val manager by lazy { app.pluginManager }
    private val db by lazy { AppDatabase.get(app) }
    private var companionId: Long = 0L
    private lateinit var form: PluginSettingForm
    /** 串行化单项自动保存，避免防抖期间多个字段同时读改写同一份 personalityJson。 */
    private val writeLock = Mutex()

    private val imagePicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        form.onImagePicked(uri)
    }

    // ---- 入口与初始化 ----
    companion object {
        const val EXTRA_COMPANION_ID = "companion_id"

        /**
         * 构造启动本页的 Intent。
         *
         * @param context 上下文
         * @param companionId 角色 id
         * @return Intent 类型结果
         */
        fun intent(context: Context, companionId: Long): Intent =
            Intent(context, CompanionPluginEnhancementActivity::class.java)
                .putExtra(EXTRA_COMPANION_ID, companionId)
    }

    /**
     * 初始化页面：应用主题、绑定视图与表单渲染器。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeStyle.applyTo(this)
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityCompanionPluginEnhancementBinding.inflate(layoutInflater)
        setContentView(binding.root)
        MetroInsets.padRoot(binding.root, withIme = true)
        MetroInsets.padHead(binding.headBar)
        companionId = intent.getLongExtra(EXTRA_COMPANION_ID, 0L)
        binding.btnBack.setOnClickListener { finish() }
        form = PluginSettingForm(
            activity = this,
            container = binding.settingsContainer,
            onSave = { pluginId, def, value -> saveField(pluginId, def, value) },
            imageFilePrefix = "companion_${companionId}_",
            onRequestImage = { imagePicker.launch("image/*") },
        )
        render()
    }

    /** 退出前补写尚未到防抖时机的字段改动。 */
    override fun onPause() {
        form.flush()
        super.onPause()
    }

    // ---- 表单渲染与落库 ----
    /** 加载角色与增强类插件清单，补齐模板默认值后渲染表单。 */
    private fun render() {
        lifecycleScope.launch {
            val companion = withContext(Dispatchers.IO) {
                db.companionDao().getById(companionId)
            }
            if (companion == null) {
                Toast.makeText(this@CompanionPluginEnhancementActivity, "角色不存在", Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            val manifests = manager.allManifests().filter {
                it.isRoleEnhancement && manager.isEnabled(it.id)
            }
            val stored = RolePluginEnhancements.of(companion.personalityJson).toMutableMap()
            // 老角色首次进入时按 manifest 默认模板补齐并落库，之后用户改动只影响本角色。
            manifests.forEach { manifest ->
                val defaults = mapOf(RolePluginEnhancements.ENABLED_KEY to "true") +
                    manifest.roleSettings().associate { it.key to it.default }
                val merged = defaults.toMutableMap().apply { putAll(stored[manifest.id].orEmpty()) }
                stored[manifest.id] = merged
            }
            if (stored.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    saveAll(stored)
                }
            }
            form.clear()
            manifests.forEach { manifest ->
                // 总开关放在卡片标题右侧，关闭时整块隐藏该插件的角色级设置项。
                val headerSwitch = PluginSettingDef(
                    key = RolePluginEnhancements.ENABLED_KEY,
                    type = "bool",
                    label = "启用${manifest.name}提示词增强",
                    default = "true",
                )
                form.addCard(
                    manifest.name,
                    manifest.roleSettings(),
                    stored[manifest.id].orEmpty(),
                    tag = manifest.id,
                    headerSwitch = headerSwitch,
                )
            }
            if (manifests.isEmpty()) {
                form.addCard("", emptyList(), emptyMap())
                Toast.makeText(
                    this@CompanionPluginEnhancementActivity,
                    "当前没有可用的提示词增强插件",
                    Toast.LENGTH_SHORT,
                ).show()
            }
            form.loading = false
        }
    }

    /**
     * 单项自动保存到当前角色的 personalityJson。
     *
     * @param pluginId 插件规范 id
     * @param def 设置定义
     * @param value 当前字符串值
     */
    private fun saveField(pluginId: String, def: PluginSettingDef, value: String) {
        lifecycleScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    writeLock.withLock {
                        val companion = db.companionDao().getById(companionId) ?: return@withLock
                        val updated = RolePluginEnhancements.write(
                            companion.personalityJson, pluginId, def.key, value,
                        )
                        if (updated != companion.personalityJson) {
                            db.companionDao().upsert(
                                companion.copy(
                                    personalityJson = updated,
                                    updatedAt = System.currentTimeMillis(),
                                ),
                            )
                        }
                    }
                }
            }.onFailure {
                Toast.makeText(
                    this@CompanionPluginEnhancementActivity,
                    "${def.label} 保存失败：${it.message}",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    /** 整表写入模板默认值，保留 personalityJson 的其它字段。 */
    private suspend fun saveAll(all: Map<String, Map<String, String>>) {
        writeLock.withLock {
            val companion = db.companionDao().getById(companionId) ?: return@withLock
            // 模板补齐只写差量：已经齐全时不刷新 updatedAt，避免每次打开都制造一次无意义更新。
            if (RolePluginEnhancements.of(companion.personalityJson) == all) return@withLock
            val updated = RolePluginEnhancements.writeAll(companion.personalityJson, all)
            if (updated != companion.personalityJson) {
                db.companionDao().upsert(
                    companion.copy(
                        personalityJson = updated,
                        updatedAt = System.currentTimeMillis(),
                    ),
                )
            }
        }
    }
}
