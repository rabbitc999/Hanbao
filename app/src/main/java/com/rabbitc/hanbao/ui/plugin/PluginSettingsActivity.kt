package com.rabbitc.hanbao.ui.plugin

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.rabbitc.hanbao.CompanionApp
import com.rabbitc.hanbao.R
import com.rabbitc.hanbao.core.plugin.PluginAudit
import com.rabbitc.hanbao.core.plugin.PluginSettingDef
import com.rabbitc.hanbao.core.theme.ThemeStyle
import com.rabbitc.hanbao.databinding.ActivityPluginSettingsBinding
import com.rabbitc.hanbao.ui.MetroInsets
import com.rabbitc.hanbao.ui.chat.FilePreviewActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 插件设置页：每个一级标题一张卡片，空标题不显示标题行。
 *
 * 设置控件的类型分派、自动保存与退出补写统一由 [PluginSettingForm] 承担；
 * 标了 `roleScoped` 的人设/风格项不在此显示，由角色提示词增强页按角色维护。
 * 运行日志与工具调用记录入口仍挂在本页末尾。
 */
class PluginSettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivityPluginSettingsBinding
    private val manager by lazy { (application as CompanionApp).pluginManager }
    private lateinit var pluginId: String
    private lateinit var form: PluginSettingForm

    private val imagePicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        form.onImagePicked(uri)
    }

    companion object {
        const val EXTRA_PLUGIN_ID = "plugin_id"
        /**
         * 构造启动本页的 Intent。
         * 统一入口，避免各处散落 Intent 拼装。
         *
         * @param context 上下文
         * @param pluginId 插件Id
         * @return Intent 类型结果
         */
        fun intent(context: Context, pluginId: String): Intent =
            Intent(context, PluginSettingsActivity::class.java).putExtra(EXTRA_PLUGIN_ID, pluginId)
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
        binding = ActivityPluginSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // 插件设置里可能有多行文本输入项，底部避让输入法，避免键盘盖住列表里的输入框。
        MetroInsets.padRoot(binding.root, withIme = true)
        MetroInsets.padHead(binding.headBar)
        pluginId = intent.getStringExtra(EXTRA_PLUGIN_ID).orEmpty()
        binding.btnBack.setOnClickListener { finish() }
        form = PluginSettingForm(
            activity = this,
            container = binding.settingsContainer,
            onSave = { _, def, value -> saveField(def, value) },
            imageFilePrefix = "${pluginId}_",
            onRequestImage = { imagePicker.launch("image/*") },
        )
        render()
    }

    /**
     * 退出前逐个补写还没到防抖时机的字段改动。
     * 每个字段有独立的防抖保存器，只 flush 仍有待写任务的那些，不会互相重置计时。
     */
    override fun onPause() {
        form.flush()
        super.onPause()
    }

    /**
     * 根据当前状态刷新界面。
     * 状态集中渲染，避免多处零散更新导致不一致。
     */
    private fun render() {
        lifecycleScope.launch {
            val manifest = manager.manifestOf(pluginId) ?: run {
                Toast.makeText(this@PluginSettingsActivity, "插件不存在", Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            val values = manager.settingsOf(pluginId)
            form.clear()
            // 角色级设置项由角色提示词增强页维护，这里只显示插件通用设置。
            form.renderSections(manifest, values) { !it.roleScoped }
            addLogCard()
            addTraceCard()
            form.loading = false
        }
    }

    /** 运行日志入口卡：一个 50dp 居中的动作行，点开按类别查看结构化日志并支持清空。 */
    private fun addLogCard() {
        addActionCard("运行日志") { showLogDialog() }
    }

    /** 工具调用记录入口卡：打开该插件完整的工具调用与结果 Markdown 文档。 */
    private fun addTraceCard() {
        addActionCard("工具调用记录") { openToolTrace() }
    }

    /**
     * 构造一张居中动作行的入口卡，追加到设置项列表末尾。
     *
     * @param label 动作行文案
     * @param onClick 点击回调
     */
    private fun addActionCard(label: String, onClick: () -> Unit) {
        val card = LinearLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            val h = resources.getDimensionPixelSize(R.dimen.card_padding_h)
            setPadding(h, 0, h, 0)
            (layoutParams as LinearLayout.LayoutParams).bottomMargin =
                resources.getDimensionPixelSize(R.dimen.card_space)
        }
        val row = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (50f * resources.displayMetrics.density).toInt(),
            )
            gravity = android.view.Gravity.CENTER
            text = label
            textSize = 15f
            setTextColor(resolveAttr(R.attr.mcAccent))
            setOnClickListener { onClick() }
        }
        card.addView(row)
        binding.settingsContainer.addView(card)
    }

    /**
     * 打开工具调用记录：后台准备插件对应的 Markdown 文件，再交给文件预览页渲染。
     * 预览页按 md 渲染标题、代码块与分段，并支持另存到本机。
     */
    private fun openToolTrace() {
        lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) {
                runCatching { manager.toolTraceFile(pluginId) }.getOrNull()
            }
            if (file == null) {
                Toast.makeText(this@PluginSettingsActivity, "工具调用记录打开失败", Toast.LENGTH_SHORT).show()
                return@launch
            }
            startActivity(FilePreviewActivity.intent(this@PluginSettingsActivity, file.absolutePath))
        }
    }

    /** 日志查看弹窗：按类别筛选最近 80 条，危险清空统一二次确认。 */
    private fun showLogDialog() {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = resources.getDimensionPixelSize(R.dimen.gap_12)
            setPadding(pad, pad, pad, pad)
        }
        val chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipRow)
        }
        val body = TextView(this).apply {
            textSize = 12f
            setTextColor(resolveColor(R.color.qq_text))
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply { addView(body) }
        content.addView(chipScroll)
        content.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            resources.getDimensionPixelSize(R.dimen.gap_10) * 28,
        ).apply {
            topMargin = resources.getDimensionPixelSize(R.dimen.gap_10)
        })
        var selected = "all"
        /** 按当前选中的日志类别重新读取最近 80 条插件日志并刷新弹窗正文。 */
        fun refresh() {
            lifecycleScope.launch {
                val rows = manager.recentLogs(
                    limit = 80,
                    category = selected.takeIf { it != "all" },
                )
                body.text = if (rows.isEmpty()) "暂无日志"
                else rows.joinToString("\n") { it.line }
            }
        }
        // 筛选项不用 Material Chip：弹窗里 Chip 的未选中底色会被主题色染成淡粉，
        // 与设置页人设风格那种白底灰描边的观感不一致，这里直接画圆角底。
        val normalFg = resolveColor(R.color.qq_text)
        val normalBg = resolveColor(R.color.qq_card)
        val checkedBg = resolveAttr(R.attr.mcAccentSoft)
        val checkedFg = resolveAttr(R.attr.mcAccentDeep)
        val outline = Color.argb(
            70, Color.red(normalFg), Color.green(normalFg), Color.blue(normalFg),
        )
        val density = resources.displayMetrics.density
        /** 按选中态重绘筛选按钮：选中淡强调色底，未选中白底加中性描边。 */
        fun paintChip(view: TextView, checked: Boolean) {
            view.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 10f * density
                setColor(if (checked) checkedBg else normalBg)
                if (!checked) setStroke((1f * density).toInt().coerceAtLeast(1), outline)
            }
            view.setTextColor(if (checked) checkedFg else normalFg)
        }
        val chipViews = ArrayList<Pair<TextView, String>>()
        val chipPadH = resources.getDimensionPixelSize(R.dimen.gap_12)
        val chipPadV = resources.getDimensionPixelSize(R.dimen.gap_8)
        PluginAudit.CATEGORIES.forEach { category ->
            val chip = TextView(this).apply {
                text = when (category) {
                    "all" -> "全部"
                    "plugin" -> "插件"
                    "tool" -> "工具"
                    "host" -> "系统能力"
                    else -> "启停"
                }
                gravity = android.view.Gravity.CENTER
                textSize = 12f
                includeFontPadding = false
                setPadding(chipPadH, chipPadV, chipPadH, chipPadV)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginEnd = resources.getDimensionPixelSize(R.dimen.gap_6)
                }
                setOnClickListener {
                    selected = category
                    chipViews.forEach { (view, c) -> paintChip(view, c == selected) }
                    refresh()
                }
            }
            paintChip(chip, category == selected)
            chipViews += chip to category
            chipRow.addView(chip)
        }
        val dialog = MaterialAlertDialogBuilder(this, R.style.Theme_Companion_Dialog)
            .setTitle("运行日志")
            .setView(content)
            .setNegativeButton("关闭", null)
            .setPositiveButton("清空日志", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.Dialog.BUTTON_POSITIVE).setTextColor(
                resolveColor(R.color.qq_danger)
            )
            dialog.getButton(android.app.Dialog.BUTTON_POSITIVE).setOnClickListener {
                MaterialAlertDialogBuilder(this, R.style.Theme_Companion_Dialog)
                    .setTitle("清空全部插件日志？")
                    .setMessage("这会删除所有插件的运行、工具与系统能力记录，无法恢复。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("清空") { _, _ ->
                        lifecycleScope.launch { manager.clearLogs(); refresh() }
                    }
                    .show()
            }
        }
        refresh()
        dialog.show()
    }

    /** 单项自动保存到插件全局设置；失败时 Toast 提示，不关闭页面。 */
    private fun saveField(def: PluginSettingDef, value: String) {
        lifecycleScope.launch {
            val result = manager.setSetting(pluginId, def.key, value)
            // 单项失败不 finish：用户可能仍在改其它项，退出时由 onPause 兜底补写。
            if (result.isFailure) {
                Toast.makeText(
                    this@PluginSettingsActivity,
                    "${def.label} 保存失败：${result.exceptionOrNull()?.message}",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    /** 解析主题属性色。 */
    private fun resolveAttr(attr: Int): Int {
        val tv = TypedValue()
        return if (theme.resolveAttribute(attr, tv, true)) tv.data else resolveColor(R.color.qq_text)
    }

    /** 解析颜色资源。 */
    private fun resolveColor(colorRes: Int): Int =
        androidx.core.content.ContextCompat.getColor(this, colorRes)
}
