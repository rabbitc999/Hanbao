package com.rabbitc.hanbao.ui.settings

import android.annotation.SuppressLint
import android.app.Activity.RESULT_OK
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.rabbitc.hanbao.BuildConfig
import com.rabbitc.hanbao.R
import com.rabbitc.hanbao.core.NativeFeatures
import com.rabbitc.hanbao.core.theme.ThemeStyle
import com.rabbitc.hanbao.core.user.UserPrefs
import com.rabbitc.hanbao.databinding.ActivitySettingsBinding
import com.rabbitc.hanbao.ui.MetroInsets
import com.rabbitc.hanbao.ui.avatar.AvatarCropActivity
import com.rabbitc.hanbao.ui.avatar.GenderPicker
import com.rabbitc.hanbao.ui.avatar.UserAvatarStore
import com.rabbitc.hanbao.ui.data.DataCenterActivity
import com.rabbitc.hanbao.ui.provider.ProvidersActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 设置页：我的信息 / 主动消息 / 伙伴能力 / 数据中心 / 分享 / 更新 / 关于。
 *
 * 原来挂在首页的导航图里当 Fragment。改独立 Activity 是因为它是一级设置入口：
 * 从聊天页、从首页都能进来，返回语义应当是关掉设置，而不是在某个导航栈里退一步；
 * 首页也不再是它的宿主，两者可以互不依赖地被打开。
 */
class SettingsActivity : AppCompatActivity() {

    // ---- 页面状态与头像回调 ----
    private lateinit var binding: ActivitySettingsBinding

    private val vm: SettingsViewModel by viewModels { SettingsViewModel.factory(this) }

    /** 选一张图当我的头像：先交给裁剪页确认构图，再存本地私有目录。 */
    private val avatarPicker: ActivityResultLauncher<PickVisualMediaRequest> =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@registerForActivityResult
        cropLauncher.launch(AvatarCropActivity.intent(this, uri))
    }

    /** 裁剪页确认后落库；重新选择则重新打开相册。 */
    private val cropLauncher: ActivityResultLauncher<Intent> =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        when (result.resultCode) {
            RESULT_OK -> {
                val path = AvatarCropActivity.cropPathFrom(result.data) ?: run {
                    Toast.makeText(this, "裁剪结果读取失败，请重试", Toast.LENGTH_SHORT).show()
                    return@registerForActivityResult
                }
                val appContext = applicationContext
                lifecycleScope.launch {
                    val saved = withContext(Dispatchers.IO) { UserAvatarStore.saveCropped(appContext, path) }
                    renderAvatar()
                    if (!saved) {
                        Toast.makeText(appContext, "这张图片保存失败，换一张试试", Toast.LENGTH_SHORT).show()
                    }
                }
            }

            AvatarCropActivity.RESULT_REPICK -> {
                avatarPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
        }
    }

    // ---- 生命周期与入口绑定 ----
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    @SuppressLint("SetTextI18n")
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

        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // 导航栏区域用 root 底色填充，内容在上方
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, 0, bars.right, bars.bottom)
            insets
        }
        // 昵称输入框在可滚动内容里：只把滚动区底部垫到输入法上方，底部导航留在原位不被键盘顶起来。
        val settingsScroll = binding.settingsScroll
        val scrollPaddingBottom = settingsScroll.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(settingsScroll) { v, insets ->
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, scrollPaddingBottom + ime)
            insets
        }
        settingsScroll.requestApplyInsets()
        MetroInsets.padHead(binding.headBar)
        // 设置现在是底部导航的四个根页之一，切页走 BottomNav（无动画、层级不变）
        com.rabbitc.hanbao.ui.BottomNav.bind(
            this, binding.bottomNav.root, com.rabbitc.hanbao.ui.BottomNav.Tab.SETTINGS,
        )
        // 我的信息：昵称 + 性别都存 SharedPreferences，注入 prompt 时读它们
        fillUserNickname()
        fillUserGender()

        fillPartnerAbilitySubtitle()
        binding.rowAiService.setOnClickListener {
            startActivity(Intent(this, ProvidersActivity::class.java))
        }
        binding.rowThemeStyle.setOnClickListener {
            startActivity(Intent(this, ThemeStyleActivity::class.java))
        }
        binding.rowProactive.setOnClickListener {
            startActivity(Intent(this, ProactiveSettingsActivity::class.java))
        }
        binding.rowPlugins.setOnClickListener {
            startActivity(Intent(this, com.rabbitc.hanbao.ui.plugin.PluginListActivity::class.java))
        }
        binding.rowDataCenter.setOnClickListener {
            startActivity(DataCenterActivity.intent(this))
        }
        binding.rowAbout.setOnClickListener {
            startActivity(com.rabbitc.hanbao.ui.about.AboutActivity.intent(this))
        }

        binding.avatarRow.setOnClickListener {
            avatarPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }

        binding.aboutSubtitle.text = "版本、更新与作者"
        renderAvatar()
    }

    // ---- 入口能力文案 ----
    /**
     * 伙伴能力入口副标题按安装包实际带的原生库显示。
     *
     * 裁剪包（--no-llm / --no-onnx）不带本机大模型或语音推理库，
     * 若仍写死可以使用本地服务会给出做不到的承诺；这里用 [NativeFeatures] 探测后再决定文案。
     */
    private fun fillPartnerAbilitySubtitle() {
        val hasLlm = NativeFeatures.hasLocalLlm()
        val hasOnnx = NativeFeatures.hasOnnx()
        binding.aiServiceSubtitle.text = when {
            hasLlm && hasOnnx -> "可以用本机模型与本机语音，也可以用云端"
            hasOnnx -> "可以用本机语音，也可以用云端"
            else -> "可以使用云端服务"
        }
    }

    // ---- 昵称与性别设置 ----
    /**
     * 昵称：角色叫我的方式。边打边存（[android.widget.EditText] 的输入监听），不设保存按钮。
     *
     * 为什么不用 TextWatcher 之外的机制：这个值只进 prompt 的可变区，下一句话就会带上，
     * 用户不需要再点一次确认；写 prefs 用 apply()，不会卡输入。
     */
    private fun fillUserNickname() {
        val input = binding.userNickname
        // 先用 setText 会让 TextWatcher 立刻把读到的值再写回去，这里先挂监听前赋值
        input.setText(UserPrefs.nickname(this))
        input.doAfterTextChanged { editable ->
            val raw = editable?.toString().orEmpty()
            // 只存清洗后的值，但**不回写输入框**——否则用户打空格时会被光标拽回去
            UserPrefs.setNickname(this, raw)
        }
        input.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                // 失焦时把清洗结果同步回输入框（去掉多余空格、截断超长）
                val clean = UserPrefs.sanitize(input.text.toString())
                if (clean != input.text.toString()) input.setText(clean)
            }
        }
    }

    /**
     * 我的性别：男 / 女 / 自定义 / 秘密，默认秘密。
     *
     * 存在 `local_ui` 这一组偏好里（和用户头像同一个 prefs），不跟任何角色的关系绑定——
     * 它描述的是我，不是某段关系。四颗芯片的行为交给 [GenderPicker]。
     */
    private fun fillUserGender() {
        val prefs = getSharedPreferences(UserPrefs.PREFS, MODE_PRIVATE)
        GenderPicker.bind(
            activity = this,
            group = binding.userGenderGroup,
            current = prefs.getString(UserPrefs.KEY_GENDER, null),
            makeChip = { label ->
                // 和角色编辑页的性别标签同一套 item_chip_qq 样式（QqChip + selector 背景/文字色）
                (layoutInflater.inflate(R.layout.item_chip_qq, binding.userGenderGroup, false) as Chip)
                    .apply {
                        id = View.generateViewId()
                        text = label
                    }
            },
            onPicked = { value ->
                prefs.edit().putString(UserPrefs.KEY_GENDER, value).apply()
            },
        )
    }

    // ---- 头像渲染 ----
    /**
     * 渲染头像。
     */
    private fun renderAvatar() {
        val ctx = this
        UserAvatarStore.bind(binding.userAvatar, ctx)
    }
}
