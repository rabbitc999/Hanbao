package com.rabbitc.hanbao.ui.plugincanvas

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.rabbitc.hanbao.R
import com.rabbitc.hanbao.core.theme.ThemeStyle
import com.rabbitc.hanbao.databinding.ActivityPluginCanvasBinding
import com.rabbitc.hanbao.ui.MetroInsets
import kotlinx.coroutines.launch

/**
 * 插件画布页：顶栏 + 铺满剩余空间的 [PluginCanvasWebView]。
 *
 * 页面不含任何原生表单 / 按钮 / 会话记录控件：界面完全由插件 HTML 渲染，
 * 交互经 `canvas://action?d=...` 回传工具、经 `window.onState` 接收状态。
 * 所以棋类、转盘、拼图、白板……只要提供单文件 HTML 画布都能复用这一页。
 *
 * 中间交互不落库，退出由 [PluginCanvasViewModel] 取棋谱并清插件状态。
 */
class PluginCanvasActivity : AppCompatActivity() {

    // ---- 页面状态 ----
    private lateinit var binding: ActivityPluginCanvasBinding
    private lateinit var vm: PluginCanvasViewModel
    private var companionId: Long = 0L
    private var loaded = false

    // ---- 生命周期与画布绑定 ----
    /**
     * 初始化页面：套用主题、加载布局、绑定画布与监听器。
     * 主题必须在 inflate 前套用，否则 ?attr/ 颜色会定型错误。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeStyle.applyTo(this)
        super.onCreate(savedInstanceState)
        binding = ActivityPluginCanvasBinding.inflate(layoutInflater)
        setContentView(binding.root)
        MetroInsets.padHead(binding.headBar)

        companionId = intent.getLongExtra(EXTRA_COMPANION_ID, 0L)
        val pluginId = intent.getStringExtra(EXTRA_PLUGIN_ID).orEmpty()
        val tool = intent.getStringExtra(EXTRA_TOOL).orEmpty()
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val startArgs = intent.getStringExtra(EXTRA_START_ARGS).orEmpty()
        if (companionId <= 0L || tool.isBlank() || startArgs.isBlank()) {
            Toast.makeText(this, "画布参数不完整", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        binding.title.text = title.ifBlank { tool }
        vm = ViewModelProvider(
            this,
            PluginCanvasViewModel.factory(this, companionId, tool, startArgs, pluginId),
        )[PluginCanvasViewModel::class.java]
        if (vm.canvasHtml.isBlank()) {
            Toast.makeText(this, "插件未提供画布页面", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        // 零 JavascriptInterface：canvas:// 伪导航是 JS → 宿主唯一入口。
        binding.canvasView.setListeners(
            onAction = { argsJson -> vm.onAction(argsJson) },
            onClose = { exit() },
            audit = { message -> Log.w("PluginCanvas", message) },
            onRateLimited = PluginCanvasWebView.OnRateLimitedListener {
                Toast.makeText(this, "操作太频繁，请稍后再试", Toast.LENGTH_SHORT).show()
            },
        )
        binding.btnBack.setOnClickListener { exit() }
        binding.headBar.setOnClickListener { exit() }

        lifecycleScope.launch {
            vm.state.collect { state -> render(state) }
        }
        lifecycleScope.launch {
            vm.event.collect { msg ->
                if (msg.isNullOrBlank()) return@collect
                Toast.makeText(this@PluginCanvasActivity, msg, Toast.LENGTH_SHORT).show()
                vm.consumeEvent()
            }
        }
    }

    // ---- 状态渲染与退出收尾 ----
    /**
     * 把插件 HTML 与脱敏状态推给 WebView；HTML 入口固定后只更新状态，不重载页面。
     *
     * @param state 画布状态
     */
    private fun render(state: PluginCanvasViewModel.CanvasState) {
        if (state.html.isBlank()) return
        binding.canvasView.loadHtml(state.html, state.stateJson, vm.allowedDomains)
        loaded = true
    }

    /** 返回键 / 顶部返回 / 画布 canvas://close 都走收尾：取棋谱 + 清插件状态。 */
    private fun exit() {
        if (!loaded) {
            finish()
            return
        }
        vm.exit(::requestReview, ::finish)
    }

    // ---- AI 复盘与返回处理 ----
    /**
     * 请 AI 复盘点评这盘棋，或只把本会话累计战绩告诉 AI，但**不把棋谱写进聊天记录**。
     *
     * 复用聊天页同一个 ChatViewModel（挂在 Application 的 VMStore，key 按角色），
     * 回到聊天页就能看到 AI 的点评。走 [com.rabbitc.hanbao.ui.chat.ChatViewModel.sendReview]：
     * 棋谱或战绩只作为一次性背景进 prompt、用户消息不落库不显示，只有 AI 的回复出现在会话里。
     *
     * @param record 插件 review action 返回的背景材料
     * @param input 给 AI 的引子短句；空串走默认复盘问法
     */
    private fun requestReview(record: String, input: String) {
        if (companionId <= 0L || record.isBlank()) return
        runCatching {
            val app = application as com.rabbitc.hanbao.CompanionApp
            val chatVm = ViewModelProvider(
                app.chatViewModelStoreOwner,
                com.rabbitc.hanbao.ui.chat.ChatViewModel.factory(this, companionId),
            )["single_$companionId", com.rabbitc.hanbao.ui.chat.ChatViewModel::class.java]
            chatVm.sendReview(record, input)
        }.onFailure { Log.w("PluginCanvas", "send review failed", it) }
    }

    @Suppress("OVERRIDE_DEPRECATED", "DEPRECATION") // 页面返回走统一收尾；用 dispatcher 会绕过 exit() 的取棋谱 + 清理
    /**
     * 处理返回键。
     */
    override fun onBackPressed() {
        exit()
    }

    // ---- 启动入口 ----
    companion object {
        private const val EXTRA_COMPANION_ID = "companion_id"
        private const val EXTRA_PLUGIN_ID = "plugin_id"
        private const val EXTRA_TOOL = "tool"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_START_ARGS = "start_args"

        /**
         * @param pluginId 入口声明的插件 id，画布据此取页面与清单，不依赖工具是否已注册
         * @param tool 工具名；@param title 标题；@param startArgs 开局参数 JSON。
         */
        fun intent(
            context: Context,
            companionId: Long,
            tool: String,
            title: String,
            startArgs: String,
            pluginId: String = "",
        ): Intent = Intent(context, PluginCanvasActivity::class.java)
            .putExtra(EXTRA_COMPANION_ID, companionId)
            .putExtra(EXTRA_PLUGIN_ID, pluginId)
            .putExtra(EXTRA_TOOL, tool)
            .putExtra(EXTRA_TITLE, title)
            .putExtra(EXTRA_START_ARGS, startArgs)
    }
}
