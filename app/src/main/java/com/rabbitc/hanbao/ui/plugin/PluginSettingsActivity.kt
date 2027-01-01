package com.rabbitc.hanbao.ui.plugin

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.materialswitch.MaterialSwitch
import androidx.core.view.WindowCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.rabbitc.hanbao.core.plugin.PluginAudit
import com.rabbitc.hanbao.CompanionApp
import com.rabbitc.hanbao.R
import com.rabbitc.hanbao.core.plugin.PluginManifest
import com.rabbitc.hanbao.core.plugin.PluginSettingDef
import com.rabbitc.hanbao.core.theme.ThemeStyle
import com.rabbitc.hanbao.databinding.ActivityPluginSettingsBinding
import com.rabbitc.hanbao.databinding.ItemPluginSettingBinding
import com.rabbitc.hanbao.ui.AutoSaveText
import com.rabbitc.hanbao.ui.MetroInsets
import com.rabbitc.hanbao.ui.chat.FilePreviewActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 插件设置页：每个一级标题一张卡片，空标题不显示标题行。
 *
 * 支持九种类型：bool / secret / image / text / number / date / dateTime / time / choice。
 * 日期时间用系统选择器，避免手输格式错误；图片先复制进 filesDir，绝不持久化 content://。
 * secret 项掩码输入，自动保存后只回显"已配置"，明文不落库也不进日志。
 * 不设保存按钮：每项改动即落库，退出页面时补写最后一笔。
 */
class PluginSettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivityPluginSettingsBinding
    private val manager by lazy { (application as CompanionApp).pluginManager }
    private lateinit var pluginId: String
    private val fields = mutableListOf<Field>()
    // ---- 自动保存状态 ----
    /** 每个可编辑字段各自的防抖保存器；退出时统一 flush，互不重置对方的计时。 */
    private val pendingSaves = mutableListOf<AutoSaveText>()
    /** 渲染回填期间屏蔽监听器，避免程序化 setText / isChecked 写回旧值。 */
    private var loading = true
    private var pendingImage: Field? = null

    private val imagePicker = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        val field = pendingImage ?: return@registerForActivityResult
        pendingImage = null
        if (uri != null) savePickedImage(field, uri)
    }

    companion object {
        const val EXTRA_PLUGIN_ID = "plugin_id"
        private const val MAX_IMAGE_BYTES = 5 * 1024 * 1024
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
        render()
    }

    /**
     * 退出前逐个补写还没到防抖时机的字段改动。
     * 每个字段有独立的 [AutoSaveText]，只 flush 仍有待写任务的那些，不会互相重置计时。
     */
    override fun onPause() {
        pendingSaves.forEach { it.flush() }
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
            // 重铺前清掉旧防抖器并关掉监听：旧视图即将移除，不能在退出 flush 时再写库，
            // 也不能让回填用的 setText / isChecked 触发保存。
            loading = true
            fields.clear()
            pendingSaves.clear()
            binding.settingsContainer.removeAllViews()
            renderSections(manifest, values)
            addLogCard()
            addTraceCard()
            loading = false
        }
    }

    /**
     * 运行日志入口卡：一个 50dp 居中的动作行，点开按类别查看结构化日志并支持清空。
     * 放在设置项之后，不影响任何插件的自动保存与退出补写。
     */
    private fun addLogCard() {
        addActionCard("运行日志") { showLogDialog() }
    }

    /**
     * 工具调用记录入口卡：打开该插件完整的工具调用与结果 Markdown 文档。
     * 文档记录每次调用的原始参数与完整结果，不随运行日志的条数上限与保留天数裁剪。
     */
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

    /** 一级标题分卡；扁平设置整体是一张无标题卡；空标题不渲染标题行。 */
    private fun renderSections(manifest: PluginManifest, values: Map<String, String>) {
        val sections = manifest.settings.filter { it.isSection }
        val loose = manifest.settings.filterNot { it.isSection }
        if (sections.isEmpty()) {
            addCard("", loose, values)
            return
        }
        sections.forEach { section -> addCard(section.section, section.items, values) }
        if (loose.isNotEmpty()) addCard("", loose, values)
    }

    /**
     * addCard相关处理。
     *
     * @param title 标题
     * @param defs defs
     * @param values values
     */
    private fun addCard(title: String, defs: List<PluginSettingDef>, values: Map<String, String>) {
        val card = LinearLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            val h = resources.getDimensionPixelSize(R.dimen.card_padding_h)
            val t = resources.getDimensionPixelSize(R.dimen.card_padding_top)
            val b = resources.getDimensionPixelSize(R.dimen.card_padding_bottom)
            setPadding(h, t, h, b)
            (layoutParams as LinearLayout.LayoutParams).bottomMargin =
                resources.getDimensionPixelSize(R.dimen.card_space)
        }
        if (title.isNotBlank()) {
            val label = TextView(this).apply {
                text = title
                setTextColor(resolveAttr(R.attr.mcAccentDeep))
                textSize = 15f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                setPadding(0, 0, 0, resources.getDimensionPixelSize(R.dimen.gap_10))
            }
            card.addView(label)
        }
        var added = 0
        /**
         * walk相关处理。
         *
         * @param items items
         */
        fun walk(items: List<PluginSettingDef>) {
            items.forEach { def ->
                when {
                    def.isGroup -> {
                        if (def.group.isNotBlank()) {
                            val groupLabel = TextView(this).apply {
                                text = def.group
                                setTextColor(resolveAttr(R.attr.mcAccentDeep))
                                textSize = 13f
                                setPadding(0, resources.getDimensionPixelSize(R.dimen.gap_8), 0, 0)
                            }
                            card.addView(groupLabel)
                        }
                        walk(def.items)
                    }
                    def.key.isNotBlank() -> {
                        if (added > 0) {
                            val divider = View(this).apply {
                                layoutParams = LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT, 1
                                )
                                setBackgroundColor(resolveColor(R.color.qq_line))
                            }
                            card.addView(divider)
                        }
                        addField(def, values[def.key] ?: def.default, card)
                        added++
                    }
                }
            }
        }
        walk(defs)
        if (added > 0) binding.settingsContainer.addView(card)
    }

    /**
     * add字段相关处理。
     *
     * @param def def
     * @param value 值
     * @param card card
     */
    private fun addField(def: PluginSettingDef, value: String, card: LinearLayout) {
        val row = ItemPluginSettingBinding.inflate(LayoutInflater.from(this), card, false)
        row.settingLabel.text = def.label.ifBlank { def.key }
        val field = Field(def, row, value)
        when (def.type) {
            "bool" -> {
                row.settingValue.isVisible = false
                row.settingBool.isVisible = true
                row.settingBool.isChecked = value == "true" || (value.isBlank() && def.default == "true")
                row.settingBool.setOnCheckedChangeListener { _, _ ->
                    if (!loading) saveField(field)
                }
            }
            "secret" -> {
                row.settingValue.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                row.settingValue.setText("")
                row.settingValue.hint = if (value.startsWith("ks:")) "已配置（留空不改）" else "未配置"
            }
            "number" -> row.settingValue.inputType =
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            "date", "dateTime", "time" -> {
                row.settingValue.isFocusable = false
                row.settingValue.setText(value.ifBlank { "未设置" })
                row.settingPick.isVisible = true
                row.settingPick.setOnClickListener { showPicker(field) }
            }
            "image" -> {
                row.settingValue.isFocusable = false
                row.settingValue.setText(if (value.isBlank()) "未选择" else File(value).name)
                row.settingImagePick.isVisible = true
                row.settingImagePick.setOnClickListener {
                    pendingImage = field
                    imagePicker.launch("image/*")
                }
                showImagePreview(field, value)
            }
            "choice", "enum" -> {
                row.settingValue.isFocusable = false
                row.settingValue.isVisible = false
                row.settingChipScroll.isVisible = true
                bindChips(field, row.settingChips)
            }
            else -> row.settingValue.setText(value)
        }
        // ---- 字段绑定与防抖 ----
        // 文本 / 密钥 / 数字框逐字段各建一个防抖器：改 A 不会重置 B 的待写任务；
        // 日期、图片、choice 由各自回调立即落库，不需要防抖器。
        when (def.type) {
            "secret", "text", "string", "number", "int" -> {
                val saver = AutoSaveText(
                    scope = lifecycleScope,
                    enabled = { !loading },
                ) { saveField(field) }
                saver.watch(row.settingValue)
                pendingSaves += saver
            }
        }
        card.addView(row.root)
        fields += field
    }

    /**
     * 把单选芯片的配色设成与设置页人设风格等 choice 选项一致：
     * 选中为浅强调色底加强调色文字，未选中为透明底加中性描边与正文色文字。
     *
     * @param chip 目标芯片
     */
    private fun applyChoiceChipStyle(chip: Chip) {
        val checkedColor = resolveAttr(R.attr.mcAccentSoft)
        // 未选中必须是中性色：之前用 mcBubble（主题粉/蓝浮层色），空 chip 会糊成粉色块。
        // 不走 android.R.attr.textColorPrimary：resolveAttr 只能拿直接颜色，
        // attr 指向 ColorStateList 时会把资源 id 当 ARGB，未选中 chip 的文字就透明了。
        val normalText = resolveColor(R.color.qq_text)
        val outline = Color.argb(
            70, Color.red(normalText), Color.green(normalText), Color.blue(normalText),
        )
        val checkedText = resolveAttr(R.attr.mcAccentDeep)
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), IntArray(0))
        // 未选中显式给白底而不是透明：在运行日志弹窗里透明底会被 Chip 主题色染成淡粉，
        // 与设置页白底加灰描边的观感不一致。
        val unselectedBg = resolveColor(R.color.qq_card)
        chip.isCheckedIconVisible = false
        chip.chipBackgroundColor = android.content.res.ColorStateList(
            states, intArrayOf(checkedColor, unselectedBg),
        )
        chip.chipStrokeColor = android.content.res.ColorStateList(
            states, intArrayOf(Color.TRANSPARENT, outline),
        )
        chip.chipStrokeWidth = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, 1f, resources.displayMetrics,
        )
        chip.setTextColor(android.content.res.ColorStateList(states, intArrayOf(checkedText, normalText)))
    }

    /**
     * 绑定Chips。
     *
     * @param field field
     * @param group group
     */
    private fun bindChips(field: Field, group: ChipGroup) {
        val selected = field.value.split(',').filter { it.isNotBlank() }.toSet()
        group.isSingleSelection = !field.def.multiple
        // option 支持 "显示文本|存储值"：界面显示中文，落库/传给 Lua 的是英文值。
        val options = field.def.options.map { option ->
            val label = option.substringBefore('|', option)
            val value = option.substringAfter('|', option)
            label to value
        }
        group.setOnCheckedChangeListener(null)
        group.removeAllViews()
        options.forEach { (label, value) ->
            val chip = Chip(this).apply {
                id = View.generateViewId()
                text = label
                isCheckable = true
                isChecked = value in selected
                applyChoiceChipStyle(this)
            }
            group.addView(chip)
        }
        group.setOnCheckedChangeListener { _, _ ->
            field.value = options.indices.mapNotNull { i ->
                val chip = group.getChildAt(i) as? Chip
                if (chip?.isChecked == true) options[i].second else null
            }.joinToString(",")
            if (!loading) saveField(field)
        }
    }

    /**
     * 显示Picker。
     *
     * @param field field
     */
    private fun showPicker(field: Field) {
        val fmt = when (field.def.type) {
            "date" -> SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
            "dateTime" -> SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
            else -> SimpleDateFormat("HH:mm", Locale.getDefault())
        }
        val cal = Calendar.getInstance().apply {
            runCatching { time = fmt.parse(field.value) ?: Date() }
        }
        if (field.def.type == "time") {
            TimePickerDialog(this, { _, h, m ->
                field.value = String.format(Locale.getDefault(), "%02d:%02d", h, m)
                field.binding.settingValue.setText(field.value)
                saveField(field)
            }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), true).show()
            return
        }
        DatePickerDialog(this, { _, y, m, d ->
            if (field.def.type == "date") {
                field.value = String.format(Locale.getDefault(), "%04d-%02d-%02d", y, m + 1, d)
                field.binding.settingValue.setText(field.value)
                saveField(field)
            } else {
                val hour = cal.get(Calendar.HOUR_OF_DAY)
                val minute = cal.get(Calendar.MINUTE)
                TimePickerDialog(this, { _, hh, mm ->
                    field.value = String.format(
                        Locale.getDefault(), "%04d-%02d-%02d %02d:%02d", y, m + 1, d, hh, mm
                    )
                    field.binding.settingValue.setText(field.value)
                    saveField(field)
                }, hour, minute, true).show()
            }
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    /**
     * 保存Picked图片。
     *
     * @param field field
     * @param uri 资源 URI
     */
    private fun savePickedImage(field: Field, uri: Uri) {
        val dir = File(filesDir, "plugin-images").apply { mkdirs() }
        val safeKey = field.def.key.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val dest = File(dir, "${pluginId}_$safeKey")
        runCatching {
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(dest).use { output ->
                    val bytes = input.readBytes()
                    if (bytes.size > MAX_IMAGE_BYTES) error("图片超过 5MB")
                    output.write(bytes)
                }
            } ?: error("无法读取图片")
            field.value = dest.absolutePath
            field.binding.settingValue.setText(dest.name)
            showImagePreview(field, field.value)
            saveField(field)
        }.onFailure {
            Toast.makeText(this, "图片保存失败：${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 显示图片预览。
     *
     * @param field field
     * @param path 路径
     */
    private fun showImagePreview(field: Field, path: String) {
        if (path.isBlank() || !File(path).isFile) return
        val bitmap = BitmapFactory.decodeFile(path) ?: return
        field.binding.settingImage.apply {
            isVisible = true
            setImageBitmap(bitmap)
        }
    }

    // ---- 单项落库 ----
    /**
     * 单项自动保存到持久层；失败时 Toast 提示，不关闭页面。
     * 只写触发改动的这一项，避免防抖期间把别的字段的半成品一起覆盖掉。
     */
    private fun saveField(field: Field) {
        lifecycleScope.launch {
            val value = field.currentValue()
            // secret 留空 = 不改，避免把"已配置"的掩码覆盖成空串
            if (field.def.type == "secret" && value.isBlank() &&
                field.binding.settingValue.hint?.toString()?.contains("已配置") == true
            ) return@launch
            val result = manager.setSetting(pluginId, field.def.key, value)
            // 单项失败不 finish：用户可能仍在改其它项，退出时由 onPause 兜底补写。
            if (result.isFailure) {
                Toast.makeText(
                    this@PluginSettingsActivity,
                    "${field.def.label} 保存失败：${result.exceptionOrNull()?.message}",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    /**
     * 解析Attr。
     *
     * @param attr attr
     * @return Int 类型结果
     */
    private fun resolveAttr(attr: Int): Int {
        val tv = TypedValue()
        return if (theme.resolveAttribute(attr, tv, true)) tv.data else resolveColor(R.color.qq_text)
    }

    /**
     * 解析颜色。
     *
     * @param colorRes 颜色Res
     * @return Int 类型结果
     */
    private fun resolveColor(colorRes: Int): Int =
        androidx.core.content.ContextCompat.getColor(this, colorRes)

    /**
     * Field 类。
     */
    private class Field(
        val def: PluginSettingDef,
        val binding: ItemPluginSettingBinding,
        initial: String,
    ) {
        var value: String = initial
        /**
         * currentValue相关处理。
         * @return String 类型结果
         */
        fun currentValue(): String = when (def.type) {
            "bool" -> (binding.settingBool as MaterialSwitch).isChecked.toString()
            "secret", "text", "string", "number", "int" -> binding.settingValue.text.toString()
            else -> value
        }
    }

}
