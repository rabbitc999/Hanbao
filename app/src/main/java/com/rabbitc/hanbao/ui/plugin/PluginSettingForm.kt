package com.rabbitc.hanbao.ui.plugin

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.text.InputType
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.rabbitc.hanbao.R
import com.rabbitc.hanbao.core.plugin.PluginManifest
import com.rabbitc.hanbao.core.plugin.PluginSettingDef
import com.rabbitc.hanbao.databinding.ItemPluginSettingBinding
import com.rabbitc.hanbao.ui.AutoSaveText
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 插件式设置表单渲染器：按 manifest 的 [PluginSettingDef.type] 自动生成对应控件并自动保存。
 *
 * 插件设置页与角色提示词增强页共用同一套控件与防抖逻辑，避免两处各维护一份表单类型；
 * 支持 bool / secret / image / text / number / date / dateTime / time / choice(enum) 九种类型。
 * 每项改动即通过 [onSave] 回调落库，退出页面时由 [flush] 补写最后一笔，不设保存按钮。
 *
 * @param activity 宿主 Activity，提供生命周期作用域与主题资源
 * @param container 承载卡片的纵向容器
 * @param onSave 单项保存回调，参数为卡片归属标识、设置定义与当前字符串值
 * @param imageFilePrefix 图片落盘文件名前缀，避免不同归属的图片互相覆盖
 * @param onRequestImage 需要选择图片时触发，由宿主拉起系统选择器
 */
class PluginSettingForm(
    private val activity: AppCompatActivity,
    private val container: LinearLayout,
    private val onSave: (String, PluginSettingDef, String) -> Unit,
    private val imageFilePrefix: String = "",
    private val onRequestImage: () -> Unit = {},
) {
    // ---- 渲染与自动保存状态 ----
    private val fields = mutableListOf<Field>()
    /** 每个可编辑字段各自的防抖保存器；退出时统一 flush，互不重置对方的计时。 */
    private val pendingSaves = mutableListOf<AutoSaveText>()
    /** 渲染回填期间屏蔽监听器，避免程序化 setText / isChecked 写回旧值。 */
    var loading: Boolean = true
    private var pendingImage: Field? = null

    /** 图片选择器结果入口：由宿主 Activity 的 ActivityResultLauncher 转发。 */
    fun onImagePicked(uri: Uri?) {
        val field = pendingImage ?: return
        pendingImage = null
        if (uri != null) savePickedImage(field, uri)
    }

    /** 记录待选图片的字段，供宿主 Activity 拉起系统选择器。 */
    fun requestImage(field: PluginSettingDef) {
        pendingImage = fields.firstOrNull { it.def.key == field.key }
    }

    /** 清空旧视图与防抖器；重铺前调用，避免退出 flush 时写入已移除的旧视图。 */
    fun clear() {
        loading = true
        fields.clear()
        pendingSaves.clear()
        pendingImage = null
        container.removeAllViews()
    }

    /** 退出前逐个补写尚未到防抖时机的字段改动。 */
    fun flush() = pendingSaves.forEach { it.flush() }

    // ---- 分区渲染 ----
    /**
     * 按一级标题分卡渲染；扁平设置整体是一张无标题卡；空标题不渲染标题行。
     *
     * @param manifest 插件清单，提供设置分组与默认值
     * @param values 当前值表
     * @param include 过滤函数，仅渲染返回 true 的条目
     */
    fun renderSections(
        manifest: PluginManifest,
        values: Map<String, String>,
        include: (PluginSettingDef) -> Boolean = { true },
    ) {
        fun filterDefs(items: List<PluginSettingDef>): List<PluginSettingDef> = items.mapNotNull { def ->
            when {
                def.isSection || def.isGroup -> {
                    val children = filterDefs(def.items)
                    if (children.isEmpty()) null else def.copy(items = children)
                }
                def.key.isNotBlank() && include(def) -> def
                else -> null
            }
        }
        val all = filterDefs(manifest.settings)
        val sections = all.filter { it.isSection }
        val loose = all.filterNot { it.isSection }
        if (sections.isEmpty()) {
            addCard("", loose, values)
            return
        }
        sections.forEach { section -> addCard(section.section, section.items, values) }
        if (loose.isNotEmpty()) addCard("", loose, values)
    }

    /**
     * 往容器追加一张设置卡。
     *
     * @param title 卡片标题，空串不显示
     * @param defs 设置项定义
     * @param values 当前值表
     * @param tag 卡片归属标识，随保存回调原样回传
     * @param headerSwitch 标题右侧的总开关；关闭时隐藏本卡下方全部设置项，
     *   开关值同样通过 onSave 落库，不额外占一行设置
     */
    fun addCard(
        title: String,
        defs: List<PluginSettingDef>,
        values: Map<String, String>,
        tag: String = "",
        headerSwitch: PluginSettingDef? = null,
    ) {
        val card = LinearLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_card)
            val h = activity.resources.getDimensionPixelSize(R.dimen.card_padding_h)
            val t = activity.resources.getDimensionPixelSize(R.dimen.card_padding_top)
            val b = activity.resources.getDimensionPixelSize(R.dimen.card_padding_bottom)
            setPadding(h, t, h, b)
            (layoutParams as LinearLayout.LayoutParams).bottomMargin =
                activity.resources.getDimensionPixelSize(R.dimen.card_space)
        }
        // 卡片内容单独装一个容器：标题总开关关闭时整块隐藏，不占空间也不会误触。
        val content = LinearLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
            orientation = LinearLayout.VERTICAL
        }
        if (title.isNotBlank()) {
            val head = LinearLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
            }
            val label = TextView(activity).apply {
                text = title
                setTextColor(resolveAttr(R.attr.mcAccentDeep))
                textSize = 15f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
                )
            }
            head.addView(label)
            headerSwitch?.let { def ->
                val current = values[def.key] ?: def.default
                val checked = current == "true" || (current.isBlank() && def.default == "true")
                val toggle = MaterialSwitch(activity).apply {
                    isChecked = checked
                    setOnCheckedChangeListener { _, on ->
                        content.isVisible = on
                        if (!loading) onSave(tag, def, on.toString())
                    }
                }
                head.addView(toggle)
                content.isVisible = checked
            }
            if (headerSwitch == null) {
                label.setPadding(0, 0, 0, activity.resources.getDimensionPixelSize(R.dimen.gap_10))
            }
            card.addView(head)
        }
        var added = 0
        fun walk(items: List<PluginSettingDef>) {
            items.forEach { def ->
                when {
                    def.isGroup -> {
                        if (def.group.isNotBlank()) {
                            val groupLabel = TextView(activity).apply {
                                text = def.group
                                setTextColor(resolveAttr(R.attr.mcAccentDeep))
                                textSize = 13f
                                setPadding(0, activity.resources.getDimensionPixelSize(R.dimen.gap_8), 0, 0)
                            }
                            content.addView(groupLabel)
                        }
                        walk(def.items)
                    }
                    def.key.isNotBlank() -> {
                        if (added > 0) {
                            val divider = View(activity).apply {
                                layoutParams = LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT, 1
                                )
                                setBackgroundColor(resolveColor(R.color.qq_line))
                            }
                            content.addView(divider)
                        }
                        addField(tag, def, values[def.key] ?: def.default, content)
                        added++
                    }
                }
            }
        }
        walk(defs)
        card.addView(content)
        if (added > 0 || headerSwitch != null) container.addView(card)
    }

    // ---- 控件生成 ----
    /**
     * 按类型生成单个设置控件。
     *
     * @param tag 卡片归属标识
     * @param def 设置定义
     * @param value 初始值
     * @param card 所在卡片
     */
    private fun addField(tag: String, def: PluginSettingDef, value: String, card: LinearLayout) {
        val row = ItemPluginSettingBinding.inflate(LayoutInflater.from(activity), card, false)
        row.settingLabel.text = def.label.ifBlank { def.key }
        val field = Field(tag, def, row, value)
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
                    requestImage(def)
                    onRequestImage()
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
        when (def.type) {
            "secret", "text", "string", "number", "int" -> {
                val saver = AutoSaveText(
                    scope = activity.lifecycleScope,
                    enabled = { !loading },
                ) { saveField(field) }
                saver.watch(row.settingValue)
                pendingSaves += saver
            }
        }
        card.addView(row.root)
        fields += field
    }

    /** 把单选芯片的配色设成与设置页人设风格等 choice 选项一致。 */
    private fun applyChoiceChipStyle(chip: Chip) {
        val checkedColor = resolveAttr(R.attr.mcAccentSoft)
        val normalText = resolveColor(R.color.qq_text)
        val outline = Color.argb(
            70, Color.red(normalText), Color.green(normalText), Color.blue(normalText),
        )
        val checkedText = resolveAttr(R.attr.mcAccentDeep)
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), IntArray(0))
        val unselectedBg = resolveColor(R.color.qq_card)
        chip.isCheckedIconVisible = false
        chip.chipBackgroundColor = android.content.res.ColorStateList(
            states, intArrayOf(checkedColor, unselectedBg),
        )
        chip.chipStrokeColor = android.content.res.ColorStateList(
            states, intArrayOf(Color.TRANSPARENT, outline),
        )
        chip.chipStrokeWidth = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, 1f, activity.resources.displayMetrics,
        )
        chip.setTextColor(android.content.res.ColorStateList(states, intArrayOf(checkedText, normalText)))
    }

    /** 绑定单选 / 多选芯片，option 支持 显示文本|存储值。 */
    private fun bindChips(field: Field, group: ChipGroup) {
        val selected = field.value.split(',').filter { it.isNotBlank() }.toSet()
        group.isSingleSelection = !field.def.multiple
        val options = field.def.options.map { option ->
            val label = option.substringBefore('|', option)
            val value = option.substringAfter('|', option)
            label to value
        }
        group.setOnCheckedChangeListener(null)
        group.removeAllViews()
        options.forEach { (label, value) ->
            val chip = Chip(activity).apply {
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

    /** 日期 / 时间选择器。 */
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
            TimePickerDialog(activity, { _, h, m ->
                field.value = String.format(Locale.getDefault(), "%02d:%02d", h, m)
                field.binding.settingValue.setText(field.value)
                saveField(field)
            }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), true).show()
            return
        }
        DatePickerDialog(activity, { _, y, m, d ->
            if (field.def.type == "date") {
                field.value = String.format(Locale.getDefault(), "%04d-%02d-%02d", y, m + 1, d)
                field.binding.settingValue.setText(field.value)
                saveField(field)
            } else {
                val hour = cal.get(Calendar.HOUR_OF_DAY)
                val minute = cal.get(Calendar.MINUTE)
                TimePickerDialog(activity, { _, hh, mm ->
                    field.value = String.format(
                        Locale.getDefault(), "%04d-%02d-%02d %02d:%02d", y, m + 1, d, hh, mm
                    )
                    field.binding.settingValue.setText(field.value)
                    saveField(field)
                }, hour, minute, true).show()
            }
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show()
    }

    /** 图片先复制进 filesDir，绝不持久化 content://。 */
    private fun savePickedImage(field: Field, uri: Uri) {
        val dir = File(activity.filesDir, "plugin-images").apply { mkdirs() }
        val safeKey = field.def.key.replace(Regex("[^A-Za-z0-9_-]"), "_")
        val dest = File(dir, "${imageFilePrefix}$safeKey")
        runCatching {
            activity.contentResolver.openInputStream(uri)?.use { input ->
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
            Toast.makeText(activity, "图片保存失败：${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /** 已落盘图片预览。 */
    private fun showImagePreview(field: Field, path: String) {
        if (path.isBlank() || !File(path).isFile) return
        val bitmap = BitmapFactory.decodeFile(path) ?: return
        field.binding.settingImage.apply {
            isVisible = true
            setImageBitmap(bitmap)
        }
    }

    /** 单项保存；secret 留空代表不改，避免把掩码覆盖成空串。 */
    private fun saveField(field: Field) {
        val value = field.currentValue()
        if (field.def.type == "secret" && value.isBlank() &&
            field.binding.settingValue.hint?.toString()?.contains("已配置") == true
        ) return
        onSave(field.tag, field.def, value)
    }

    /** 解析主题属性色。 */
    private fun resolveAttr(attr: Int): Int {
        val tv = TypedValue()
        return if (activity.theme.resolveAttribute(attr, tv, true)) tv.data else resolveColor(R.color.qq_text)
    }

    /** 解析颜色资源。 */
    private fun resolveColor(colorRes: Int): Int =
        androidx.core.content.ContextCompat.getColor(activity, colorRes)

    /** 单个设置项的当前值与定义。 */
    private class Field(
        val tag: String,
        val def: PluginSettingDef,
        val binding: ItemPluginSettingBinding,
        initial: String,
    ) {
        var value: String = initial
        fun currentValue(): String = when (def.type) {
            "bool" -> (binding.settingBool as MaterialSwitch).isChecked.toString()
            "secret", "text", "string", "number", "int" -> binding.settingValue.text.toString()
            else -> value
        }
    }

    companion object {
        private const val MAX_IMAGE_BYTES = 5 * 1024 * 1024
    }
}
