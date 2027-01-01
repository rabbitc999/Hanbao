package com.rabbitc.hanbao.ui.onboarding

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import androidx.annotation.StyleRes
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.rabbitc.hanbao.R
import com.rabbitc.hanbao.core.data.RecentMessageCache
import com.rabbitc.hanbao.core.data.db.AppDatabase
import com.rabbitc.hanbao.core.theme.ThemeStyle
import com.rabbitc.hanbao.ui.chat.ChatBackgrounds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * 启动页：聊天背景色光晕 + 手机聊天页面（矢量手机框 + 超分兔子 PNG）+ 手写体应用名（矢量字形，无字体文件依赖）。
 *
 * 配色口径：聊天背景选跟随主题时跟当前主题配色走；选浅灰或相册自定义图时按约定
 * 回落蓝色渐变，所以樱花主题配浅灰背景显示蓝色启动页不是串色。
 *
 * 停留时间 = max(最短展示 500 毫秒, 缓存预热完成)。预加载在后台跑，不阻塞 UI：
 * 把每个会话最近 [RecentMessageCache.PRELOAD_LIMIT] 条消息读进内存，供聊天页 / 查找页首帧加速。
 * 两者都满足后进 [OnboardingActivity]——它内部按 seen 标记决定显示引导还是直接进首页。
 */
class SplashActivity : AppCompatActivity() {

    // ---- 启动配色与缓存预热 ----
    /**
     * 初始化页面：设置主题、加载布局、绑定视图与监听器。
     * 主题必须在 inflate 前套用，否则 ?attr/ 颜色会定型错误。
     *
     * @param savedInstanceState 保存的实例状态
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        // 必须在 super.onCreate() 前定色：布局里的 ?attr/mcBubble、?attr/mcAccentSoft
        // 一旦 inflate 就固化，事后再 applyStyle 这一帧不会变色。聊天背景选跟随主题时
        // 取 ThemeStyle 当前配色的 overlay，浅灰与自定义图仍回落蓝色渐变。
        @StyleRes val overlay = runBlocking(Dispatchers.IO) {
            runCatching {
                val db = AppDatabase.get(applicationContext)
                val bgIndex = ChatBackgrounds.readIndex { key -> db.appSettingsDao().get(key)?.value }
                ChatBackgrounds.splashOverlay(bgIndex, ThemeStyle.current(applicationContext).overlay)
            }.getOrDefault(R.style.ThemeOverlay_Companion_Sky)
        }
        theme.applyStyle(overlay, true)

        // 先设白色窗口背景，避免冷启动第一帧黑/主题未生效的闪烁。
        window.setBackgroundDrawableResource(android.R.color.white)
        super.onCreate(savedInstanceState)
        // overlay 会带上主题色的状态栏；启动页仍保持白底，别被染成粉/紫。
        window.statusBarColor = Color.WHITE
        window.navigationBarColor = Color.WHITE
        supportActionBar?.hide()
        setContentView(R.layout.activity_splash)

        lifecycleScope.launch {
            // 并行跑最短展示与缓存预热，取较慢者
            coroutineScope {
                val minimum = async { delay(MIN_DISPLAY_MS) }
                val preload = async(Dispatchers.IO) {
                    runCatching { RecentMessageCache.preload(AppDatabase.get(applicationContext)) }
                }
                awaitAll(minimum, preload)
            }
            startActivity(Intent(this@SplashActivity, OnboardingActivity::class.java))
            @Suppress("DEPRECATION")
            overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
            finish()
        }
    }

    companion object {
        // ---- 最短展示时长 ----
        /** 最短展示时长：加载再快也停留 500 毫秒。 */
        private const val MIN_DISPLAY_MS = 500L
    }
}
