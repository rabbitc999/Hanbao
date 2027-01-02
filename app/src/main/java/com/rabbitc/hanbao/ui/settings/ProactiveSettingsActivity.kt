package com.rabbitc.hanbao.ui.settings

import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.activity.viewModels
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.rabbitc.hanbao.R
import com.rabbitc.hanbao.core.chat.ChatDisplayPolicy
import com.rabbitc.hanbao.core.companion.CustomTrait
import com.rabbitc.hanbao.core.companion.CustomTraitCatalog
import com.rabbitc.hanbao.core.companion.CustomTraitCategory
import com.rabbitc.hanbao.core.companion.CustomTraitsStore
import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.core.data.db.getBool
import com.rabbitc.hanbao.core.data.db.setBool
import com.rabbitc.hanbao.core.theme.ThemeStyle
import com.rabbitc.hanbao.core.user.UserPrefs
import com.rabbitc.hanbao.databinding.ActivityProactiveSettingsBinding
import com.rabbitc.hanbao.ui.MetroInsets
import kotlinx.coroutines.launch

/**
 * 聊天设置页（系统设置入口）：聊天显示 + 自定义性格标签目录。
 *
 * 类名沿用 ProactiveSettingsActivity 不改（清单、跳转都认它），只是页面职能扩到聊天设置。
 * 主动消息已整体改为角色级能力（角色编辑页的"主动消息"卡配置，默认关闭），
 * 本页不再有任何全局主动消息开关、免打扰时段或每日上限设置。
 * 五组性格标签卡和聊天全局开关同属一套全局偏好，
 * 不再单独占一个二级页；标签的编辑 / 删除仍走各自的独立编辑页，不增加本页层级。
 */
class ProactiveSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityProactiveSettingsBinding
    private val vm: SettingsViewModel by viewModels { SettingsViewModel.factory(this) }
    private val db by lazy { AppDatabase.get(this) }

    /** 恢复勾选状态时不把开关监听误触发成写库。 */
    private var restoringChatMoodSwitch = false

    /** 标签编辑页保存 / 删除后都回 OK，这里整页重铺，避免和缓存里的旧芯片对不上。 */
    private val traitEditor = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == RESULT_OK) renderTraits()
    }

    /**
     * 初始化页面：设置主题、加载布局、绑定视图与监听器。
     * 主题必须在 inflate 前套用，否则 ?attr/ 颜色会定型错误。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeStyle.applyTo(this)
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityProactiveSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        MetroInsets.padHead(binding.headBar)
        binding.btnBack.setOnClickListener { finish() }

        bindDisplaySwitch(
            binding.showRelationKindSwitch,
            ChatDisplayPolicy.KEY_SHOW_RELATION_KIND,
            ChatDisplayPolicy.DEFAULT_SHOW_RELATION_KIND,
        )
        bindDisplaySwitch(
            binding.stripTrailingPunctuationSwitch,
            ChatDisplayPolicy.KEY_STRIP_TRAILING_PUNCTUATION,
            ChatDisplayPolicy.DEFAULT_STRIP_TRAILING_PUNCTUATION,
        )
        // 不让 Ta 修改关系在角色设置里（仅陪伴类型有效）
        // 情绪系统、聊天摘要与减少关心频率固定全局启用、不可设置，不再读写旧开关键
        loadDisplaySettings()
        // 心情卡显隐开关：直接生效，不弹确认（后续会接虚拟形象，交互保持轻量）
        binding.showChatMoodSwitch.isChecked = UserPrefs.showChatMood(this)
        binding.showChatMoodSwitch.setOnCheckedChangeListener { _, checked ->
            if (restoringChatMoodSwitch) return@setOnCheckedChangeListener
            UserPrefs.setShowChatMood(this, checked)
        }

        // ---- 自定义性格标签（由 CustomTraitsActivity 并入本页） ----
        binding.addStyle.setOnClickListener { openAddTrait(CustomTraitCategory.STYLE) }
        binding.addDynamics.setOnClickListener { openAddTrait(CustomTraitCategory.DYNAMICS) }
        binding.addEmotion.setOnClickListener { openAddTrait(CustomTraitCategory.EMOTION) }
        binding.addExpression.setOnClickListener { openAddTrait(CustomTraitCategory.EXPRESSION) }
        binding.addSlider.setOnClickListener { openAddTrait(CustomTraitCategory.SLIDER) }
        renderTraits()
    }

    /**
     * 页面重新回到前台时刷新数据或状态。
     * 回到前台时数据可能已被其他页面改动，需重新读取。
     */
    override fun onResume() {
        super.onResume()
        // 角色设置页改过同样的开关，回到这里要同步勾选状态
        loadDisplaySettings()
        val desired = UserPrefs.showChatMood(this)
        if (binding.showChatMoodSwitch.isChecked != desired) {
            restoringChatMoodSwitch = true
            binding.showChatMoodSwitch.isChecked = desired
            restoringChatMoodSwitch = false
        }
        // 标签编辑页返回时统一从仓库重读，保证芯片与最新目录一致
        renderTraits()
    }

    // ---- 自定义性格标签管理 ----

    /** 每次进页面都从仓库重读，编辑页保存后走的是同一条路径。 */
    private fun renderTraits() {
        val catalog = CustomTraitsStore.load(this)
        bindTraitGroup(binding.styleGroup, catalog, CustomTraitCategory.STYLE)
        bindTraitGroup(binding.dynamicsGroup, catalog, CustomTraitCategory.DYNAMICS)
        bindTraitGroup(binding.emotionGroup, catalog, CustomTraitCategory.EMOTION)
        bindTraitGroup(binding.expressionGroup, catalog, CustomTraitCategory.EXPRESSION)
        bindTraitGroup(binding.sliderGroup, catalog, CustomTraitCategory.SLIDER)
    }

    /**
     * 绑定一组标签芯片：内置在前、自定义在后；同名自定义项在 load() 里已去重。
     *
     * @param group 目标芯片组
     * @param catalog 当前标签目录
     * @param category 标签分组
     */
    private fun bindTraitGroup(
        group: ChipGroup,
        catalog: CustomTraitCatalog,
        category: CustomTraitCategory,
    ) {
        group.removeAllViews()
        com.rabbitc.hanbao.core.companion.SystemTraits.options(category).forEach { label ->
            group.addView(traitTagRow(group, label, trait = null))
        }
        catalog.traits.filter { it.category == category }.forEach { trait ->
            group.addView(traitTagRow(group, trait.label, trait = trait))
        }
    }

    /**
     * 一颗标签芯片：内置项点开只读详情、无删除图标；自定义项点芯片进编辑页、点叉二次确认删除。
     *
     * 不用 chip 前缀区分身份——那样标签名本身就脏了，写进角色档案会和内置名对不上。
     * 也不再套外层身份小卡片，避免和白卡不叠白卡的版式冲突。
     */
    private fun traitTagRow(
        parent: ChipGroup,
        label: String,
        trait: CustomTrait?,
    ): View {
        val row = layoutInflater.inflate(R.layout.item_manage_tag, parent, false)
        val chip = row.findViewById<Chip>(R.id.tagChip)
            .apply {
                id = View.generateViewId()
                text = label
                isCheckable = false
            }
        if (trait == null) {
            chip.isCloseIconVisible = false
            chip.setOnClickListener {
                traitEditor.launch(CustomTraitEditActivity.builtinIntent(this@ProactiveSettingsActivity, label))
            }
            chip.setOnLongClickListener {
                Toast.makeText(this@ProactiveSettingsActivity, "${label}是内置标签，不能删除或修改", Toast.LENGTH_SHORT).show()
                true
            }
        } else {
            // 删除图标收在芯片内部，点它删、点芯片其余部分进编辑；外面不再挂圆框按钮。
            chip.isCloseIconVisible = true
            chip.setOnCloseIconClickListener { confirmDeleteTrait(trait) }
            chip.setOnClickListener {
                traitEditor.launch(CustomTraitEditActivity.intent(this@ProactiveSettingsActivity, trait.id))
            }
        }
        return row
    }

    /**
     * 删除自定义标签前二次确认：标签可能已被角色勾选，删掉后那些角色会静默失去该项。
     * 后果不直观，所以按删除类操作的统一口径弹确认框。
     */
    private fun confirmDeleteTrait(trait: CustomTrait) {
        MaterialAlertDialogBuilder(this, R.style.Theme_Companion_Dialog)
            .setTitle("删除标签${trait.label}？")
            .setMessage("已选这个标签的角色会一并失去它，无法恢复。")
            .setPositiveButton("删除") { _, _ ->
                CustomTraitsStore.delete(this, trait.id)
                Toast.makeText(this, "已删除${trait.label}", Toast.LENGTH_SHORT).show()
                renderTraits()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 打开新增标签 / 滑杆编辑页。 */
    private fun openAddTrait(category: CustomTraitCategory) {
        traitEditor.launch(CustomTraitEditActivity.intent(this, null, category))
    }

    /** 只写库；勾选状态由 [loadDisplaySettings] 统一回填，避免和监听互相触发。 */
    private fun bindDisplaySwitch(
        view: com.google.android.material.materialswitch.MaterialSwitch,
        key: String,
        default: Boolean,
    ) {
        view.setOnCheckedChangeListener { _, checked ->
            lifecycleScope.launch {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    db.appSettingsDao().setBool(key, checked)
                }
            }
        }
    }

    /**
     * 加载Display设置。
     */
    private fun loadDisplaySettings() {
        lifecycleScope.launch {
            val s = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                DisplaySettings(
                    kind = db.appSettingsDao().getBool(
                        ChatDisplayPolicy.KEY_SHOW_RELATION_KIND,
                        ChatDisplayPolicy.DEFAULT_SHOW_RELATION_KIND,
                    ),
                    stripPunctuation = db.appSettingsDao().getBool(
                        ChatDisplayPolicy.KEY_STRIP_TRAILING_PUNCTUATION,
                        ChatDisplayPolicy.DEFAULT_STRIP_TRAILING_PUNCTUATION,
                    ),
                )
            }
            binding.showRelationKindSwitch.isChecked = s.kind
            binding.stripTrailingPunctuationSwitch.isChecked = s.stripPunctuation
        }
    }

    /**
     * DisplaySettings 类。
     */
    private data class DisplaySettings(
        val kind: Boolean,
        val stripPunctuation: Boolean,
    )
}
