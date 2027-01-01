package com.rabbitc.hanbao.ui.about

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.rabbitc.hanbao.core.theme.ThemeStyle
import com.rabbitc.hanbao.databinding.ActivityAboutStoryBinding
import com.rabbitc.hanbao.ui.MarkdownRenderer
import com.rabbitc.hanbao.ui.MetroInsets

/**
 * 作者的故事：全屏阅读页，内容来自 `assets/about/story.md`。
 *
 * 正文复用 [MarkdownRenderer]（与插件详情 README、聊天附件预览同一套 Markwon 配置），
 * 标题、段落、列表、代码块与分隔线都按 Markdown 语义渲染，不再为这一篇单独手写按块排版。
 *
 * 退出再进来会回到上次的位置：读长文最烦的就是手滑退出后又从第一段开始。
 */
class AboutStoryActivity : AppCompatActivity() {

    // ---- 页面状态与阅读位置 ----
    private lateinit var binding: ActivityAboutStoryBinding

    private val prefs by lazy { getSharedPreferences("about_story", MODE_PRIVATE) }

    // ---- 生命周期与阅读位置 ----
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

        binding = ActivityAboutStoryBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, 0, bars.right, bars.bottom)
            insets
        }
        MetroInsets.padHead(binding.headBar)

        binding.btnBack.setOnClickListener { finish() }

        val md = runCatching {
            assets.open("about/story.md").bufferedReader().use { it.readText() }
        }.getOrNull()
        if (md.isNullOrBlank()) {
            Toast.makeText(this, "故事文件缺失", Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        MarkdownRenderer.render(binding.storyBody, md)

        // 恢复上次读到的地方（等布局完成，否则 scrollTo 会被 measure 冲掉）
        val saved = prefs.getInt(KEY_SCROLL, 0)
        if (saved > 0) binding.storyScroll.post { binding.storyScroll.scrollTo(0, saved) }
    }

    /**
     * 页面失去焦点时暂停进行中的工作。
     * 避免页面不可见后仍占用资源。
     */
    override fun onPause() {
        super.onPause()
        if (::binding.isInitialized) {
            prefs.edit().putInt(KEY_SCROLL, binding.storyScroll.scrollY).apply()
        }
    }

    // ---- 常量 ----
    private companion object {
        private const val KEY_SCROLL = "scroll"
    }
}
