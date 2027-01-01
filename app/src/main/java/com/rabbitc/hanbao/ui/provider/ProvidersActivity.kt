package com.rabbitc.hanbao.ui.provider

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.rabbitc.hanbao.R
import com.rabbitc.hanbao.core.NativeFeatures
import com.rabbitc.hanbao.core.ai.AiException
import com.rabbitc.hanbao.core.data.ProviderCatalog
import com.rabbitc.hanbao.core.data.db.AiProviderEntity
import com.rabbitc.hanbao.core.local.EmbeddedModelInstaller
import com.rabbitc.hanbao.core.local.EmbeddedModels
import com.rabbitc.hanbao.core.local.LocalLlmProtocol
import com.rabbitc.hanbao.core.local.LocalModelCatalog
import com.rabbitc.hanbao.core.theme.ThemeStyle
import com.rabbitc.hanbao.core.voice.KokoroDownloader
import com.rabbitc.hanbao.core.voice.LocalAsrState
import com.rabbitc.hanbao.core.voice.LocalTtsState
import com.rabbitc.hanbao.core.voice.SenseVoiceDownloader
import com.rabbitc.hanbao.databinding.ActivityProvidersBinding
import com.rabbitc.hanbao.ui.MetroInsets
import com.rabbitc.hanbao.ui.local.LocalModelsActivity
import kotlinx.coroutines.launch
import java.io.File

/**
 *伙伴能力页。预设服务商仍可全字段改写为自定义服务；
 * API Key 交由 ViewModel 走 Android Keystore 加密后只存引用。
 *
 * 从设置页的 Fragment 改成独立 Activity：它有自己的返回=回设置语义，
 * 而且编辑服务商本来就是整页 Activity，这页没有理由比它更"轻"。
 */
class ProvidersActivity : AppCompatActivity() {

    private lateinit var binding: ActivityProvidersBinding

    private val vm: ProvidersViewModel by viewModels { ProvidersViewModel.factory(this) }

    /** 已经用 Toast 提示过的那一次测试，避免回到前台重新订阅时重复弹。 */
    private var lastToastSeq = 0L

    /** 当前列表快照：用来判断服务配置有没有变，变了就重新查余额。 */
    private var providers: List<AiProviderEntity> = emptyList()
    private val balances = mutableMapOf<Long, String>()
    private val balanceLoading = mutableSetOf<Long>()

    private val adapter = ProviderAdapter(
        onDefault = { vm.setDefault(it.id) },
        onTest = { vm.testConnection(it) },
        onEdit = { openEditor(it) },
        onDelete = { confirmDelete(it) },
        onBalance = { fetchBalance(it, force = true) },
        onRecharge = { openRecharge(it) },
    )

    /**
     * 初始化页面：设置主题、加载布局、绑定视图与监听器。
     * 主题必须在 inflate 前套用，否则 ?attr/ 颜色会定型错误。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        // 先套配色再 super.onCreate()：布局一 inflate，?attr/ 就定型了
        ThemeStyle.applyTo(this)
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        binding = ActivityProvidersBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // 裁剪包按原生库实际情况收起本地功能卡片：--no-onnx 包没有 onnx 语音，
        // --no-llm / --no-onnx 包没有本机大模型
        val hasOnnx = NativeFeatures.hasOnnx()
        val hasLocalLlm = NativeFeatures.hasLocalLlm()
        binding.localAsrCard.isVisible = hasOnnx
        binding.localTtsCard.isVisible = hasOnnx
        binding.localLlmCard.isVisible = hasLocalLlm

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, 0, bars.right, bars.bottom)
            insets
        }
        MetroInsets.padHead(binding.headBar)

        binding.list.layoutManager = LinearLayoutManager(this)
        binding.list.adapter = adapter
        adapter.lockedIds = EmbeddedModels.lockedProviderIds(this)
        binding.btnAdd.setOnClickListener { openEditor(null) }
        //伙伴能力是设置页的下一层，返回就是关掉这一页
        binding.btnBack.setOnClickListener { finish() }
        // 本地语音识别包卡片：按当前状态切换为下载 / 取消 / 删除
        binding.localAsrAction.setOnClickListener {
            when (SenseVoiceDownloader.state.value) {
                is LocalAsrState.Ready -> confirmDeleteLocalAsr()
                is LocalAsrState.Downloading -> SenseVoiceDownloader.cancel()
                is LocalAsrState.NotDownloaded, is LocalAsrState.Failed ->
                    SenseVoiceDownloader.download(this)
            }
        }
        // 本地语音合成模型卡片：与识别包各自独立，允许同时下载
        binding.localTtsAction.setOnClickListener {
            when (KokoroDownloader.state.value) {
                is LocalTtsState.Ready -> confirmDeleteLocalTts()
                is LocalTtsState.Downloading -> KokoroDownloader.cancel()
                is LocalTtsState.NotDownloaded, is LocalTtsState.Failed ->
                    KokoroDownloader.download(this)
            }
        }
        // 本机大模型卡片：统一进档位页管理（下载 / 删除 / 启用），本页只展示当前档位状态
        binding.localLlmAction.setOnClickListener {
            startActivity(LocalModelsActivity.intent(this))
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    // 回到页面先按文件刷新（离开期间可能已下完或已被清理），再跟随进度
                    SenseVoiceDownloader.refresh(this@ProvidersActivity)
                    SenseVoiceDownloader.state.collect { renderLocalAsr(it) }
                }
                launch {
                    KokoroDownloader.refresh(this@ProvidersActivity)
                    KokoroDownloader.state.collect { renderLocalTts(it) }
                }
                launch {
                    EmbeddedModelInstaller.installed.collect { installed ->
                        if (installed) {
                            SenseVoiceDownloader.refresh(this@ProvidersActivity)
                            KokoroDownloader.refresh(this@ProvidersActivity)
                        }
                    }
                }
                launch {
                    vm.providers.collect { list ->
                        // 配置改了（换 Key / 换地址 / 换模型）就让旧余额失效，重新查
                        list.filter { p ->
                            providers.firstOrNull { it.id == p.id } != p
                        }.forEach { balances.remove(it.id) }
                        providers = list
                        // 裁剪包不带本机大模型时连服务行一起收起，避免残留一条点进去就退出的卡片
                        val visible = if (hasLocalLlm) {
                            list
                        } else {
                            list.filter { it.protocol != LocalLlmProtocol.PROTOCOL }
                        }
                        adapter.lockedIds = EmbeddedModels.lockedProviderIds(this@ProvidersActivity)
                        adapter.submitList(visible)
                        binding.emptyHint.isVisible = visible.isEmpty()
                        publishBalances()
                        list.forEach { fetchBalance(it) }
                        // 本机大模型卡片跟着服务列表刷新（启用 / 删除 / 换档位都体现在这一张卡上）
                        renderLocalLlm(list)
                    }
                }
                launch {
                    vm.test.collect { state ->
                        // 测试中…交给被点的那张卡片，结果一次性弹 Toast，不再占用页面版面
                        adapter.testingId = if (state.running) state.providerId else 0L
                        if (!state.running && state.result.isNotEmpty() && state.seq > lastToastSeq) {
                            lastToastSeq = state.seq
                            Toast.makeText(
                                this@ProvidersActivity,
                                state.result,
                                if (state.ok) Toast.LENGTH_SHORT else Toast.LENGTH_LONG,
                            ).show()
                        }
                    }
                }
            }
        }
    }

    /**
     * 查一张卡片的余额。
     *
     * 同一个服务正在查时不要重复发请求。失败不弹 Toast，
     * 卡片上写Key 无效 / 不支持 / 查询失败，点一下余额可以重试。
     */
    private fun fetchBalance(provider: AiProviderEntity, force: Boolean = false) {
        if (provider.id in balanceLoading) return
        if (!force && balances.containsKey(provider.id)) return
        // 本机模型没有余额概念，也不发网络请求
        if (provider.protocol == LocalLlmProtocol.PROTOCOL) {
            balances[provider.id] = "本机模型"
            publishBalances()
            return
        }
        if (provider.baseUrl.isBlank()) {
            balances[provider.id] = "未配置地址"
            publishBalances()
            return
        }
        balanceLoading += provider.id
        publishBalances()
        lifecycleScope.launch {
            // Kimi 的余额路径不是 DeepSeek 那套，按服务商目录注入官方接口
            val balanceUrl = ProviderCatalog.find(provider.name, provider.baseUrl)?.balanceUrl
            val result = vm.loadBalance(provider.baseUrl, "", provider, balanceUrl)
            balanceLoading -= provider.id
            balances[provider.id] = result.fold(
                onSuccess = { it.short() },
                onFailure = { e ->
                    when (e) {
                        is AiException.Auth -> "Key 无效"
                        is AiException.Balance -> "余额不足"
                        is AiException.BadRequest -> "不支持"
                        else -> "查询失败"
                    }
                },
            )
            publishBalances()
        }
    }

    /**
     * 发布Balances。
     */
    private fun publishBalances() {
        adapter.balances = balances.toMap()
        adapter.balanceLoading = balanceLoading.toSet()
    }

    /**
     * 用系统浏览器打开官方充值 / 账单页。只认能力目录里的 https 地址，
     * 不把用户输入框里的任意 URL 直接丢给浏览器。
     */
    private fun openRecharge(provider: AiProviderEntity) {
        val url = ProviderCatalog.find(provider.name, provider.baseUrl)?.rechargeUrl
        if (url == null || !url.startsWith("https://")) {
            Toast.makeText(this, "该服务没有已知的充值入口", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            Toast.makeText(this, "没有可用的浏览器", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 确认Delete。
     *
     * @param item 条目
     */
    private fun confirmDelete(item: AiProviderEntity) {
        if (EmbeddedModels.isLockedProvider(this, item.id)) return
        MaterialAlertDialogBuilder(this, R.style.Theme_Companion_Dialog)
            .setTitle("删除${item.name}？")
            .setMessage("该服务的 API Key 会一并从系统安全存储中清除。")
            .setPositiveButton("删除") { _, _ -> vm.delete(item) }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------- 本地语音识别包 ----------

    /**
     * 按下载状态刷新本地语音识别卡片。
     *
     * 卡片只保留一行固定说明，状态交给徽标与进度条表达；按钮文案与点击行为
     * （下载 / 取消 / 删除 / 重试）跟着状态走，不额外堆说明文字。
     *
     * @param state 下载器当前状态
     */
    private fun renderLocalAsr(state: LocalAsrState) {
        val locked = EmbeddedModels.isLocked(this, "sensevoice")
        binding.localAsrAction.isVisible = !locked
        when (state) {
            is LocalAsrState.NotDownloaded -> {
                binding.localAsrBadge.setText(R.string.local_badge_not_downloaded)
                binding.localAsrDesc.setText(R.string.local_asr_desc)
                binding.localAsrProgress.isVisible = false
                binding.localAsrAction.setText(R.string.local_action_download)
            }

            is LocalAsrState.Downloading -> {
                binding.localAsrBadge.text =
                    getString(R.string.local_badge_downloading, state.percent)
                binding.localAsrDesc.setText(R.string.local_asr_desc)
                binding.localAsrProgress.isVisible = true
                binding.localAsrProgress.progress = state.percent
                binding.localAsrAction.setText(R.string.local_action_cancel)
            }

            is LocalAsrState.Ready -> {
                binding.localAsrBadge.setText(if (locked) R.string.local_badge_builtin else R.string.local_badge_ready)
                binding.localAsrDesc.setText(R.string.local_asr_desc)
                binding.localAsrProgress.isVisible = false
                binding.localAsrAction.setText(R.string.local_action_delete)
            }

            is LocalAsrState.Failed -> {
                binding.localAsrBadge.setText(R.string.local_badge_failed)
                binding.localAsrDesc.text = state.message
                binding.localAsrProgress.isVisible = false
                binding.localAsrAction.setText(R.string.local_action_retry)
            }
        }
    }

    /** 删除离线语音识别数据前先二次确认。 */
    private fun confirmDeleteLocalAsr() {
        MaterialAlertDialogBuilder(this, R.style.Theme_Companion_Dialog)
            .setTitle(R.string.local_delete_asr_title)
            .setMessage(R.string.local_delete_asr_message)
            .setPositiveButton(R.string.local_delete_confirm) { _, _ -> SenseVoiceDownloader.delete(this) }
            .setNegativeButton(R.string.local_cancel, null)
            .show()
    }

    // ---------- 本地语音合成包 ----------

    /**
     * 按下载状态刷新本地语音合成卡片。
     *
     * 四态与本地识别卡片一致：徽标给一眼状态，说明行固定一行，进度条只在下载中显示；
     * 按钮文案与点击行为跟着状态走。
     *
     * @param state 下载器当前状态
     */
    private fun renderLocalTts(state: LocalTtsState) {
        val locked = EmbeddedModels.isLocked(this, "kokoro")
        binding.localTtsAction.isVisible = !locked
        when (state) {
            is LocalTtsState.NotDownloaded -> {
                binding.localTtsBadge.setText(R.string.local_badge_not_downloaded)
                binding.localTtsDesc.setText(R.string.local_tts_desc)
                binding.localTtsProgress.isVisible = false
                binding.localTtsAction.setText(R.string.local_action_download)
            }

            is LocalTtsState.Downloading -> {
                binding.localTtsBadge.text =
                    getString(R.string.local_badge_downloading, state.percent)
                binding.localTtsDesc.setText(R.string.local_tts_desc)
                binding.localTtsProgress.isVisible = true
                binding.localTtsProgress.progress = state.percent
                binding.localTtsAction.setText(R.string.local_action_cancel)
            }

            is LocalTtsState.Ready -> {
                binding.localTtsBadge.setText(if (locked) R.string.local_badge_builtin else R.string.local_badge_ready)
                binding.localTtsDesc.setText(R.string.local_tts_desc)
                binding.localTtsProgress.isVisible = false
                binding.localTtsAction.setText(R.string.local_action_delete)
            }

            is LocalTtsState.Failed -> {
                binding.localTtsBadge.setText(R.string.local_badge_failed)
                binding.localTtsDesc.text = state.message
                binding.localTtsProgress.isVisible = false
                binding.localTtsAction.setText(R.string.local_action_retry)
            }
        }
    }

    /** 删除离线语音合成数据前先二次确认。 */
    private fun confirmDeleteLocalTts() {
        MaterialAlertDialogBuilder(this, R.style.Theme_Companion_Dialog)
            .setTitle(R.string.local_delete_tts_title)
            .setMessage(R.string.local_delete_tts_message)
            .setPositiveButton(R.string.local_delete_confirm) { _, _ -> KokoroDownloader.delete(this) }
            .setNegativeButton(R.string.local_cancel, null)
            .show()
    }

    /**
     * 刷新本机大模型卡片：按当前本机服务行与模型文件是否就绪显示状态。
     *
     * 未启用 / 文件缺失 / 已就绪三种口径；下载进度不在这里展示，
     * 统一到档位页看（卡片只做入口与当前档位摘要）。
     */
    private fun renderLocalLlm(list: List<AiProviderEntity>) {
        val local = list.firstOrNull { it.protocol == LocalLlmProtocol.PROTOCOL }
        if (local == null) {
            binding.localLlmBadge.setText(R.string.local_llm_badge_idle)
            binding.localLlmDesc.setText(R.string.local_llm_desc_idle)
            return
        }
        val spec = LocalModelCatalog.byId(local.model)
        val ready = spec != null && local.baseUrl.isNotBlank() && File(local.baseUrl).isFile
        if (spec != null && ready) {
            binding.localLlmBadge.setText(R.string.local_badge_ready)
            binding.localLlmDesc.text = getString(
                R.string.local_llm_desc_active,
                spec.title,
                LocalModelCatalog.formatBytes(spec.totalBytes),
            )
        } else {
            binding.localLlmBadge.setText(R.string.local_llm_badge_missing)
            binding.localLlmDesc.setText(R.string.local_llm_desc_missing)
        }
    }

    // ---------- 编辑（整页 Activity） ----------

    /**
     * 打开Editor。
     *
     * @param existing existing
     */
    private fun openEditor(existing: AiProviderEntity?) {
        // 本机模型行不套用在线服务的编辑页（没有 Key / 地址可填），统一进档位页管理
        if (existing?.protocol == LocalLlmProtocol.PROTOCOL) {
            startActivity(LocalModelsActivity.intent(this))
            return
        }
        startActivity(
            ProviderEditActivity.intent(
                this,
                existing?.id ?: 0L,
                capabilitiesOnly = existing != null && EmbeddedModels.isLockedProvider(this, existing.id),
            ),
        )
    }

    /**
     * 页面或视图销毁时释放资源、解绑监听。
     * 防止监听器持有引用造成泄漏。
     */
    override fun onDestroy() {
        super.onDestroy()
        binding.list.adapter = null
    }
}
