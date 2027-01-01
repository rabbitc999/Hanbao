package com.rabbitc.hanbao

import android.app.Application
import android.content.Intent
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import com.rabbitc.hanbao.core.ai.LowBalanceWatcher
import com.rabbitc.hanbao.core.data.ConversationConsolidator
import com.rabbitc.hanbao.core.data.LegacyLocalModelCleanup
import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.core.local.EmbeddedModelInstaller
import com.rabbitc.hanbao.core.location.LocationRepository
import com.rabbitc.hanbao.core.plugin.PluginManager
import com.rabbitc.hanbao.core.security.AndroidApiKeyVault
import com.rabbitc.hanbao.core.user.UserPrefs
import com.rabbitc.hanbao.platform.ProactiveWorker
import com.rabbitc.hanbao.ui.onboarding.LegacyResetActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 应用入口。
 *
 * 几件事：把我的信息交给 [UserPrefs]；起主动消息后台 Worker；
 * 冷启动清掉无效的本机模型服务行与模型文件，见 [LegacyLocalModelCleanup]。
 *
 * 我的信息里的称呼要在后台主动消息里读到，所以交给 [UserPrefs]。
 *
 * 另外在后台跑一次 [ConversationConsolidator]：单聊规定一个角色一段会话，
 * 多段会话在这里并成一段，界面永远只看得到最新那段。
 */
class CompanionApp : Application() {

    // ---- 常量与后台作用域 ----
    companion object {
        /** 与 assets/plugins/travel-buddy/manifest.json 的 id 一致。 */
        private const val TRAVEL_BUDDY_PLUGIN_ID = "travel-buddy"
    }

    /** 应用级后台作用域：冷启动的收口任务不该跟着某个页面一起死。 */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // ---- 进程级单例与状态 ----
    /**
     * 聊天页 ViewModel 的宿主：挂在 Application 上，不随 Activity 退出被清掉。
     *
     * 这样正在等待的 AI 回复跟着应用活，退出对话页、切到首页、按 Home 都不会
     * 取消 viewModelScope 里的请求；回到聊天页也还是同一个 VM，临时气泡能接着更新。
     * 每个角色用不同的 key，互不串状态。进程被系统回收时仍会中断——这属于
     * Android 进程生命周期，不是页面主动停止。
     */
    private val chatViewModelStore = ViewModelStore()
    val chatViewModelStoreOwner: ViewModelStoreOwner = object : ViewModelStoreOwner {
        override val viewModelStore: ViewModelStore get() = this@CompanionApp.chatViewModelStore
    }

    /**
     * 插件总控的进程级单例。所有页面 / Worker 共用同一份 LuaState 与设置缓存，
     * 避免出现两个 Manager 同时改一个插件的状态。
     */
    val pluginManager: PluginManager by lazy {
        PluginManager(this, AppDatabase.get(this))
    }

    /**
     * 冷启动扫出的余额见底的服务。主界面 STARTED 时读一次弹温暖提醒；
     * 用 seq 让它只弹一次（切页面回来不会重复打扰），详见 MainActivity。
     */
    data class LowBalanceNotice(val seq: Long, val services: List<LowBalanceWatcher.LowService>)
    private val _lowBalance = MutableStateFlow(LowBalanceNotice(0L, emptyList()))
    val lowBalance: StateFlow<LowBalanceNotice> = _lowBalance.asStateFlow()
    private var lowBalanceSeq = 0L

    /** 余额扫描只跑一次。触发时机交给 MainActivity 首屏渲染后，这里用幂等兜底。 */
    private val lowBalanceScanned = AtomicBoolean(false)

    /** 数据库就绪后的初始化只跑一次；旧库等待用户决策时不能提前打开 Room。 */
    private val dbInitialized = AtomicBoolean(false)

    // ---- 余额提醒 ----
    /**
     * 扫一次在用服务的余额，见底就让主界面温柔提醒投喂。
     *
     * 不在 onCreate 里跑：每次查询是同步阻塞网络调用（readTimeout 最高 60s），冷启动就跟
     * 收口任务、首页人物列表抢 IO 线程池，会让人物列表显示变慢。改由 MainActivity 在
     * 人物列表首屏渲染完成后调用。结果仍写回 [lowBalance]，由主界面订阅弹窗。
     */
    fun ensureLowBalanceScan() {
        if (!lowBalanceScanned.compareAndSet(false, true)) return
        appScope.launch {
            val db = AppDatabase.get(this@CompanionApp)
            runCatching { LowBalanceWatcher.scan(db, AndroidApiKeyVault()) }
                .onSuccess { lows ->
                    if (lows.isNotEmpty()) {
                        lowBalanceSeq += 1
                        _lowBalance.value = LowBalanceNotice(lowBalanceSeq, lows)
                    }
                }
        }
    }

    // ---- 启动初始化 ----
    /** 应用启动时初始化；旧编号数据库先交给用户决定是否舍弃。 */
    override fun onCreate() {
        super.onCreate()
        // 提示词模板随 APK 打在 assets/prompts/：启动时把资产读取器注入，
        // 供 PromptAssembler / 摘要 / 情绪等所有走 PromptTemplates 的调用读模板。
        com.rabbitc.hanbao.core.prompt.template.PromptTemplates.installAssetLoader { path ->
            runCatching { assets.open(path).use { it.readBytes().toString(Charsets.UTF_8) } }.getOrNull()
        }
        UserPrefs.init(this)
        // 本机大模型运行时注入 Context：用于取 nativeLibraryDir 加载 llama.cpp 的 CPU 后端变体
        com.rabbitc.hanbao.core.local.LocalLlmRuntime.install(this)
        // 自定义性格标签目录：提示词组装是纯 Kotlin，读进程内缓存；冷启动在这里灌一次。
        com.rabbitc.hanbao.core.companion.CustomTraitsStore.load(this)
        val version = AppDatabase.readUserVersion(this)
        if (AppDatabase.needsLegacyReset(version)) {
            startActivity(
                Intent(this, LegacyResetActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    .putExtra(LegacyResetActivity.EXTRA_VERSION, version),
            )
            return
        }
        initializeAfterDatabaseReady()
    }

    /** 数据库可用后启动后台收口与主动消息；旧库确认舍弃后也走这里补跑，幂等。 */
    fun initializeAfterDatabaseReady() {
        if (!dbInitialized.compareAndSet(false, true)) return
        appScope.launch {
            val db = AppDatabase.get(this@CompanionApp)
            // 插件先于其他收口任务启动：内置插件展开 + 恢复用户开启的插件 + 注册工具
            runCatching { pluginManager.start() }
                .onFailure { android.util.Log.e("PluginManager", "start failed", it) }
            // 位置天气从设置页开关迁到插件：老用户开关还开着但插件没启用，补启用一次，
            // 免得升级后悄悄丢了能力。幂等：插件已开就什么都不做。
            runCatching {
                if (LocationRepository.isEnabled(this@CompanionApp) &&
                    !pluginManager.isEnabled(TRAVEL_BUDDY_PLUGIN_ID) &&
                    pluginManager.allManifests().any { it.id == TRAVEL_BUDDY_PLUGIN_ID }
                ) {
                    pluginManager.enable(TRAVEL_BUDDY_PLUGIN_ID)
                }
            }.onFailure { android.util.Log.e("TravelBuddyMigration", "migrate failed", it) }
            // 清掉无效的本机模型服务与模型文件，幂等可重复跑
            LegacyLocalModelCleanup.purgeProviders(db)
            LegacyLocalModelCleanup.purgeModelFiles(filesDir)
            // 构建期嵌入的模型与预置伙伴能力：先释放文件，再落库并按需激活默认。
            // 已有默认伙伴能力时只保存锁定配置，不覆盖用户选择。
            EmbeddedModelInstaller.ensureInstalled(this@CompanionApp)
            EmbeddedModelInstaller.activateDefaults(this@CompanionApp, db)
            ConversationConsolidator.merge(db)
            // 连发气泡的拆分只执行一次，完成后不再扫描
        }
        // 余额扫描不在这里跑：它是同步阻塞网络调用，会跟首页人物列表抢 IO 线程池拖慢首屏。
        // 改由 MainActivity 在人物列表首屏渲染后调用 ensureLowBalanceScan()（幂等）。
        // 首页与二级页都是独立 Activity，谁先被打开不确定
        // （通知点进来会直接落在聊天页），所以挪到这里，冷启动就一定执行到。
        ProactiveWorker.schedule(this, enabled = true)
        // 更新检查不放在这里：弹窗需要 Activity 上下文，改由主界面 MainActivity 触发
    }
}
