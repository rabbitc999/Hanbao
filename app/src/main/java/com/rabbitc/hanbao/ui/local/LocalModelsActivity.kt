package com.rabbitc.hanbao.ui.local

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.rabbitc.hanbao.R
import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.core.local.EmbeddedModelInstaller
import com.rabbitc.hanbao.core.local.EmbeddedModels
import com.rabbitc.hanbao.core.local.LocalLlmRuntime
import com.rabbitc.hanbao.core.local.LocalModelActivation
import com.rabbitc.hanbao.core.local.LocalModelCatalog
import com.rabbitc.hanbao.core.local.LocalModelDownloader
import com.rabbitc.hanbao.core.local.LocalModelSpec
import com.rabbitc.hanbao.core.local.LocalModelState
import com.rabbitc.hanbao.core.theme.ThemeStyle
import com.rabbitc.hanbao.databinding.ActivityLocalModelsBinding
import com.rabbitc.hanbao.ui.MetroInsets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 本机大模型档位页：列出 Qwen3.5 全档位，管理下载、删除与启用。
 *
 * 启用一个档位就是把本机服务行（协议 LOCAL_LLM）的 baseUrl 指向模型主文件并设为默认，
 * 聊天、摘要、主动消息全部自动切到本机推理；删除已启用档位只删文件不删服务行，
 * 聊天时会明确提示模型文件不存在，等用户重新下载或切换档位。
 */
class LocalModelsActivity : AppCompatActivity() {

    // ---- 页面依赖 ----
    private lateinit var binding: ActivityLocalModelsBinding

    /** 数据库：只在用到时打开，避免旧库等待决策时就提前初始化 Room。 */
    private val db: AppDatabase by lazy { AppDatabase.get(applicationContext) }

    private var activeId: String? = null
    private var readyIds: Set<String> = emptySet()

    private val adapter = LocalModelAdapter(
        onAction = { spec -> onActionClick(spec) },
        onUse = { spec -> activate(spec) },
        onDelete = { spec -> confirmDelete(spec) },
    )

    companion object {
        /** 打开本机模型档位页。 */
        fun intent(context: Context): Intent = Intent(context, LocalModelsActivity::class.java)
    }

    // ---- 生命周期 ----
    override fun onCreate(savedInstanceState: Bundle?) {
        // 先套配色再 super.onCreate()：布局一 inflate，?attr/ 就定型了
        ThemeStyle.applyTo(this)
        super.onCreate(savedInstanceState)
        // 裁剪包不带 llama.cpp 原生库，模型下了也跑不了，直接回退并说明原因
        if (!LocalLlmRuntime.isAvailable()) {
            Toast.makeText(this, R.string.local_llm_unavailable, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityLocalModelsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, 0, bars.right, bars.bottom)
            insets
        }
        MetroInsets.padHead(binding.headBar)
        binding.btnBack.setOnClickListener { finish() }

        // 本机内存决定每个档位的适配标签；读不到就不打标签，不影响下载与使用
        val ramMb = LocalModelCatalog.totalRamMb(this)

        binding.list.layoutManager = LinearLayoutManager(this)
        binding.list.adapter = adapter
        adapter.ramMb = ramMb
        adapter.submitList(EmbeddedModels.catalogSpecs(this))
        adapter.lockedIds = EmbeddedModels.manifest(this).models
            .filter { it.kind == "llm" }
            .map { it.id }
            .toSet()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    // 嵌入文件在启动时后台释放，释放完刷新就绪集合与内置标记
                    EmbeddedModelInstaller.installed.collect { installed ->
                        if (installed) refreshFiles()
                    }
                }
                launch {
                    LocalModelDownloader.refresh()
                    LocalModelDownloader.state.collect { state ->
                        adapter.state = state
                        // 下载完成 / 删除后按文件复核就绪集合，按钮立刻切换
                        refreshFiles()
                        // 刚下载完的档位不会自动启用，等用户在卡片上点"使用"
                    }
                }
                launch { refreshActive() }
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        binding.list.adapter = null
    }

    // ---- 文件与启用状态 ----
    /** 按磁盘文件刷新已下载就绪的档位集合。 */
    private fun refreshFiles() {
        val ids = EmbeddedModels.catalogSpecs(this)
            .filter { LocalModelCatalog.isReady(this, it) }
            .map { it.id }
            .toSet()
        if (ids == readyIds) return
        readyIds = ids
        adapter.readyIds = ids
    }

    /** 从数据库刷新当前启用的档位（换档位或外部删了服务行都能同步）。 */
    private suspend fun refreshActive() {
        val id = runCatching { LocalModelActivation.active(db)?.model }.getOrNull()
        activeId = id
        adapter.activeId = id
        refreshFiles()
    }

    // ---- 操作：下载 / 取消 ----
    /** 点下载：同档位下载中则取消，其他档位下载中则提示先取消，空闲则开下。 */
    private fun onActionClick(spec: LocalModelSpec) {
        when (val state = LocalModelDownloader.state.value) {
            is LocalModelState.Downloading -> {
                if (state.modelId == spec.id) {
                    LocalModelDownloader.cancel()
                } else {
                    Toast.makeText(this, R.string.local_llm_toast_busy, Toast.LENGTH_SHORT).show()
                }
            }
            else -> LocalModelDownloader.download(this, spec)
        }
    }

    // ---- 操作：启用 ----
    /** 启用档位：写本机服务行并设为默认，再后台预加载模型。 */
    private fun activate(spec: LocalModelSpec) {
        if (!LocalModelCatalog.isReady(this, spec)) {
            refreshFiles()
            return
        }
        lifecycleScope.launch {
            runCatching { LocalModelActivation.activate(db, this@LocalModelsActivity, spec) }
                .onSuccess {
                    Toast.makeText(
                        this@LocalModelsActivity,
                        getString(R.string.local_llm_toast_activated, spec.title),
                        Toast.LENGTH_SHORT,
                    ).show()
                    refreshActive()
                    // 后台把模型加载进内存，第一条消息不用等加载；失败不影响界面，发消息时会再次尝试
                    val path = LocalModelCatalog.mainFile(applicationContext, spec).absolutePath
                    launch(Dispatchers.IO) { runCatching { LocalLlmRuntime.preload(path) } }
                }
                .onFailure { e ->
                    Toast.makeText(
                        this@LocalModelsActivity,
                        "启用失败：${e.message.orEmpty()}",
                        Toast.LENGTH_LONG,
                    ).show()
                }
        }
    }

    // ---- 操作：删除 ----
    /** 删除前二次确认；当前启用中的档位用更重的提示文案。 */
    private fun confirmDelete(spec: LocalModelSpec) {
        if (EmbeddedModels.isLocked(this, spec.id)) return
        val inUse = spec.id == activeId
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.local_llm_delete_title, spec.title))
            .setMessage(
                if (inUse) R.string.local_llm_delete_in_use_message else R.string.local_llm_delete_message,
            )
            .setPositiveButton(R.string.local_delete_confirm) { _, _ -> deleteSpec(spec) }
            .setNegativeButton(R.string.local_cancel, null)
            .show()
    }

    /** 删档位目录；删的是当前已加载的模型时顺带释放内存里的权重。 */
    private fun deleteSpec(spec: LocalModelSpec) {
        lifecycleScope.launch {
            LocalModelDownloader.delete(this@LocalModelsActivity, spec)
            if (spec.id == activeId) runCatching { LocalLlmRuntime.release() }
            refreshFiles()
        }
    }
}
