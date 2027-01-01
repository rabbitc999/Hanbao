package com.rabbitc.hanbao.ui.plugin

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.view.LayoutInflater
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.rabbitc.hanbao.CompanionApp
import com.rabbitc.hanbao.R
import com.rabbitc.hanbao.core.plugin.PluginManifest
import com.rabbitc.hanbao.core.plugin.PluginInstaller
import com.rabbitc.hanbao.core.plugin.PluginUrlImporter
import com.rabbitc.hanbao.core.location.LocationRepository
import com.rabbitc.hanbao.databinding.ActivityPluginListBinding
import com.rabbitc.hanbao.databinding.ItemPluginRowBinding
import com.rabbitc.hanbao.core.theme.ThemeStyle
import com.rabbitc.hanbao.ui.MetroInsets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 插件管理页：列表 / 开关 / 导入 / 设置 / 审计。
 *
 * 沿用设置页的 QqCard + 行布局，不引入新根页面、不加返回箭头动画。
 * 默认只启用联网搜索与出行服务，其余插件默认关闭；开关由 [PluginManager] 写入 Room 并重建 LuaState。
 */
class PluginListActivity : AppCompatActivity() {
    // ---- 页面状态与导入回调 ----
    private lateinit var binding: ActivityPluginListBinding
    private val manager by lazy { (application as CompanionApp).pluginManager }

    private var allManifests: List<PluginManifest> = emptyList()
    private var page = 0
    private var query = ""

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            handleImportResult(PluginInstaller.import(this@PluginListActivity, uri)) { overwrite ->
                lifecycleScope.launch {
                    handleImportResult(
                        PluginInstaller.import(this@PluginListActivity, uri, overwrite),
                    ) {}
                }
            }
        }
    }

    /** 统一处理导入结果：用户插件同 id 冲突时弹窗询问是否覆盖，系统内置插件直接拦下。 */
    private fun handleImportResult(
        result: PluginInstaller.ImportResult,
        retry: (Boolean) -> Unit,
    ) {
        when (result) {
            is PluginInstaller.ImportResult.Conflict ->
                MaterialAlertDialogBuilder(this)
                    .setTitle("覆盖导入")
                    .setMessage("已安装同名插件 ${result.name}（${result.id}），是否覆盖？系统内置插件不可覆盖。")
                    .setPositiveButton("覆盖导入") { _, _ -> retry(true) }
                    .setNegativeButton("取消", null)
                    .show()
            else -> {
                Toast.makeText(this, result.displayText(), Toast.LENGTH_SHORT).show()
                render()
            }
        }
    }

    // ---- 定位权限与位置刷新 ----
    /**
     * 启用位置天气类插件时弹定位权限框。
     *
     * 位置采集开关原本挂在设置页，随能力一起插件化后改由插件开关驱动：开启插件＝开启位置采集。
     * 拒绝授权就把开关拨回去，避免出现插件开着却永远拿不到数据的死状态。
     */
    private var pendingLocationPluginId: String? = null
    private val locationLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val pluginId = pendingLocationPluginId
        pendingLocationPluginId = null
        if (granted) {
            // 权限申请前提前返回了，这里要把插件真正启用，别只开位置采集却漏了插件本身。
            if (pluginId != null) {
                lifecycleScope.launch {
                    val ok = manager.enable(pluginId).isSuccess
                    if (!ok) Toast.makeText(this@PluginListActivity, "启用失败，请稍后重试", Toast.LENGTH_SHORT).show()
                    com.rabbitc.hanbao.core.plugin.PluginTimerScheduler.sync(
                        this@PluginListActivity, manager.allManifests()
                    )
                }
            }
            LocationRepository.setEnabled(this, true)
            refreshLocation()
        } else {
            if (pluginId != null) lifecycleScope.launch { manager.disable(pluginId) }
            LocationRepository.setEnabled(this, false)
            Toast.makeText(this, "没有定位权限，位置与天气不可用", Toast.LENGTH_SHORT).show()
            render()
        }
    }

    /**
     * 是否包含LocationPermission。
     * @return Boolean 类型结果
     */
    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * 刚打开位置插件 / 授予权限时补一次数据，让插件立刻可用。
     *
     * 位置和天气（出行服务插件）都传 [force] 绕过 2 小时节流：这是用户主动开启，不能让他再等一个刷新周期。
     * 平时进聊天页的刷新不带 force，由 Repository 按 2 小时节奏自己把门。
     */
    private fun refreshLocation() {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                LocationRepository.refresh(this@PluginListActivity, force = true)
            }
        }
    }

    /** 是否还有启用中的位置能力插件：判断是否该关掉位置采集的真相源。 */
    private fun anyLocationPluginEnabled(): Boolean =
        manager.allManifests().any { m -> "location" in m.permissions && manager.isEnabled(m.id) }

    // ---- 生命周期与搜索绑定 ----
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
        binding = ActivityPluginListBinding.inflate(layoutInflater)
        setContentView(binding.root)
        MetroInsets.padRoot(binding.root)
        MetroInsets.padHead(binding.headBar)
        binding.btnBack.setOnClickListener { finish() }
        binding.btnImport.setOnClickListener { showImportDialog() }
        binding.pluginSearch.addTextChangedListener(object : TextWatcher {
            /**
             * 文本变化前记录现场。
             *
             * @param s s
             * @param start start
             * @param count count
             * @param after after
             */
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            /**
             * 文本变化过程中处理。
             *
             * @param s s
             * @param start start
             * @param before before
             * @param count count
             */
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            /**
             * 文本变化后处理。
             *
             * @param s s
             */
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim().orEmpty()
                page = 0
                renderList()
            }
        })
        binding.pagePrev.setOnClickListener {
            if (page > 0) { page--; renderList() }
        }
        binding.pageNext.setOnClickListener {
            page++
            renderList()
        }
    }

    /**
     * 进入页面，以及从插件详情 / 设置页返回时重扫磁盘。
     * 卸载在详情页里删目录并清 PluginManager 缓存，onCreate 那次 scan 已过期，
     * 所以统一在 onResume 刷新，保证卸载 / 导入 / 开关变化立刻反映到列表。
     */
    override fun onResume() {
        super.onResume()
        render()
    }

    // ---- 导入弹框 ----
    /**
     * 导入弹框：主入口是填 zip 下载地址（自动下载安装），本地文件作为备选。
     * 白底主题与其他确认框一致；校验失败只提示，不关闭弹框，方便用户直接改地址重试。
     */
    private fun showImportDialog() {
        val density = resources.displayMetrics.density
        val pad = (20 * density).toInt()
        val input = EditText(this).apply {
            // 占位提示保持简短；可复制的真实示例 zip 直链写在文档里（使用指南第 9 节）。
            hint = "ZIP 下载的 HTTP 地址"
            inputType = InputType.TYPE_TEXT_VARIATION_URI
            filters = arrayOf(InputFilter.LengthFilter(2048))
            setSingleLine(true)
            textSize = 14f
        }
        val box = FrameLayout(this).apply {
            setPadding(pad, pad / 4, pad, 0)
            addView(
                input,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        val dialog = MaterialAlertDialogBuilder(this, R.style.Theme_Companion_Dialog)
            .setTitle("导入插件")
            .setMessage("填写插件 zip 的下载地址，下载后自动安装。也可以用本地文件。")
            .setView(box)
            .setNegativeButton("下载导入", null)
            .setNeutralButton("选择文件") { _, _ -> importLauncher.launch("application/zip") }
            .setPositiveButton("取消", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
                val url = input.text?.toString().orEmpty()
                PluginUrlImporter.validateUrl(url)?.let { reason ->
                    Toast.makeText(this@PluginListActivity, reason, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                dialog.dismiss()
                Toast.makeText(this@PluginListActivity, "正在下载插件包…", Toast.LENGTH_SHORT).show()
                lifecycleScope.launch {
                    handleImportResult(PluginUrlImporter.import(this@PluginListActivity, url)) { overwrite ->
                        lifecycleScope.launch {
                            handleImportResult(
                                PluginUrlImporter.import(this@PluginListActivity, url, overwrite),
                            ) {}
                        }
                    }
                }
            }
        }
        dialog.show()
    }

    // ---- 列表渲染与插件行 ----
    /**
     * 根据当前状态刷新界面。
     * 状态集中渲染，避免多处零散更新导致不一致。
     */
    private fun render() {
        lifecycleScope.launch {
            allManifests = runCatching { manager.scan() }
                .onFailure { Toast.makeText(this@PluginListActivity, "扫描失败：${it.message}", Toast.LENGTH_SHORT).show() }
                .getOrDefault(emptyList())
            page = 0
            renderList()
        }
    }

    /** 搜索 + 每 10 个一页；512 个插件也不会一次性塞满列表。 */
    private fun renderList() {
        val filtered = if (query.isBlank()) {
            allManifests
        } else {
            val q = query.lowercase()
            allManifests.filter { m ->
                listOf(m.id, m.name, m.author, m.authorId, m.license)
                    .plus(m.tools).plus(m.commands)
                    .any { it.contains(q, ignoreCase = true) }
            }
        }
        val pageCount = maxOf(1, (filtered.size + PAGE_SIZE - 1) / PAGE_SIZE)
        page = page.coerceIn(0, pageCount - 1)
        val start = page * PAGE_SIZE
        val visible = filtered.drop(start).take(PAGE_SIZE)

        binding.pluginList.removeAllViews()
        visible.forEach { addRow(it) }
        binding.pluginPager.isVisible = filtered.size > PAGE_SIZE
        binding.pageInfo.text = "${page + 1} / $pageCount"
        binding.pagePrev.isEnabled = page > 0
        binding.pageNext.isEnabled = page < pageCount - 1
        if (filtered.isEmpty() && query.isNotBlank()) {
            binding.pageInfo.text = "没有匹配的插件"
        }
    }

    /**
     * add行相关处理。
     *
     * @param manifest manifest
     */
    private fun addRow(manifest: PluginManifest) {
        val row = ItemPluginRowBinding.inflate(LayoutInflater.from(this), binding.pluginList, false)
        row.pluginName.text = manifest.name
        // 开关初值以 PluginManager 里落库的 plugin_state 为准：启动时白名单已补齐显式记录，
        // 这里不按 id 猜默认值，用户主动关掉的白名单插件才不会在下次进页面时被重新点亮。
        val enabled = manager.isEnabled(manifest.id)
        row.pluginSwitch.isChecked = enabled
        row.pluginMeta.text = buildString {
            append("v${manifest.version}")
            if (manifest.isPrompt) append(" · 提示词")
            if (manifest.isTool) append(" · 工具")
            if (manifest.commands.isNotEmpty()) append(" · /${manifest.commands.first()}")
            if (manifest.permissions.isNotEmpty()) append(" · ${manifest.permissions.size} 项权限")
        }
        row.pluginSwitch.setOnCheckedChangeListener { _, checked ->
            lifecycleScope.launch {
                val needsLocation = "location" in manifest.permissions
                // 位置能力插件（位置天气 / 地铁 GPS）开启＝开启位置采集：先拿权限，再建 state。
                // 别的插件照旧直接 enable，别被定位权限框打断。
                if (checked && needsLocation && !hasLocationPermission()) {
                    pendingLocationPluginId = manifest.id
                    locationLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
                    com.rabbitc.hanbao.core.plugin.PluginTimerScheduler.sync(
                        this@PluginListActivity, manager.allManifests()
                    )
                    return@launch
                }
                val ok = if (checked) manager.enable(manifest.id).isSuccess else {
                    manager.disable(manifest.id); true
                }
                if (!ok) {
                    row.pluginSwitch.isChecked = false
                    Toast.makeText(this@PluginListActivity, "启用失败，请稍后重试", Toast.LENGTH_SHORT).show()
                } else if (needsLocation) {
                    // 位置采集跟着还有没有启用中的位置插件走：最后一个关掉才清缓存，
                    // 免得关掉地铁插件却把位置天气插件还在用的数据清了。
                    if (checked || anyLocationPluginEnabled()) {
                        LocationRepository.setEnabled(this@PluginListActivity, true)
                        refreshLocation()
                    } else {
                        LocationRepository.setEnabled(this@PluginListActivity, false)
                    }
                }
                com.rabbitc.hanbao.core.plugin.PluginTimerScheduler.sync(
                    this@PluginListActivity, manager.allManifests()
                )
            }
        }
        // 空设置插件没有可调项：按钮保留但置灰，点了没反应，避免点进去一片空白。
        val hasSettings = manifest.settings.isNotEmpty()
        row.btnSettings.isEnabled = hasSettings
        row.btnSettings.alpha = if (hasSettings) 1f else 0.35f
        row.btnSettings.setOnClickListener {
            if (!hasSettings) return@setOnClickListener
            startActivity(PluginSettingsActivity.intent(this, manifest.id))
        }
        row.root.setOnClickListener {
            startActivity(PluginDetailActivity.intent(this, manifest.id))
        }
        binding.pluginList.addView(row.root)
    }

    // ---- 分页常量 ----
    companion object {
        private const val PAGE_SIZE = 10
    }
}
