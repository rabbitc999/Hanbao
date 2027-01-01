package com.rabbitc.hanbao.ui.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.view.Gravity
import android.view.View
import androidx.annotation.StyleRes
import com.rabbitc.hanbao.R
import java.io.File
import java.io.FileOutputStream

/**
 * 聊天背景（AGENTS.md §7.10）：浅灰背景、跟随主题、从相册选一张，共 3 种。
 *
 * 全局一个键，换一次所有会话都生效。跟随主题不是固定色值：`bg_chat_theme` 用
 * `?attr/mcHead` 渐变到 `?attr/mcPageBg`，顶部与标题栏同色不出现接缝，
 * 换主题配色后自动跟着变。
 *
 * 入口在系统设置主页聊天背景（见 SettingsActivity）、会话内的聊天设置页，
 * 以及配色样式页（ThemeStyleActivity，可直接在这页选）。
 */
object ChatBackgrounds {

    // ---- 选项表与下标 ----
    /** 浅灰背景：固定中性浅灰，不跟主题。 */
    const val SHALLOW_INDEX = 0

    /** 跟随主题：与标题栏同色的主题浮层色渐变到页面底色。 */
    const val FOLLOW_THEME_INDEX = 1

    /** 从相册选一张：自定义图。 */
    const val CUSTOM_INDEX = 2

    /** 预设背景（浅灰 + 跟随主题），下标与 [LABELS] 前两项一致；自定义图不在表内。 */
    private val PRESETS = intArrayOf(
        R.color.qq_page_bg,
        R.drawable.bg_chat_theme,
    )

    /** 选项名，顺序和界面列表下标一一对应，最后一项留给相册。 */
    private val LABELS = arrayOf(
        "浅灰背景",
        "跟随主题",
        "从相册选一张…",
    )

    /** 预设档数；测试用它保证 [LABELS] 没漏项。 */
    fun presetCount(): Int = PRESETS.size

    /**
     * 取Of。
     *
     * @param index 索引
     * @return String 类型结果
     */
    fun labelOf(index: Int): String = LABELS.getOrElse(index) { LABELS[0] }

    /**
     * 标签相关处理。
     * @return Array<String> 类型结果
     */
    fun labels(): Array<String> = LABELS.copyOf()

    /** 越界的下标一律回落默认，避免非法值把页面刷成透明。 */
    fun resourceAt(index: Int): Int = PRESETS.getOrElse(index) { PRESETS[0] }

    // ---- 启动页配色映射 ----
    /**
     * 启动页装饰配色：聊天背景选跟随主题时直接用当前主题配色的 overlay；
     * 浅灰与相册自定义图按约定回落蓝色渐变（[R.style.ThemeOverlay_Companion_Sky]），
     * 异常值同样回落，不让启动页无样式。
     *
     * @param index 聊天背景下标
     * @param themeOverlay 当前主题配色的 overlay（`ThemeStyle.Palette.overlay`）
     */
    @StyleRes
    fun splashOverlay(index: Int, themeOverlay: Int): Int =
        if (index == FOLLOW_THEME_INDEX) themeOverlay else R.style.ThemeOverlay_Companion_Sky

    // ---- 设置读取与旧值归并 ----
    /** 全局唯一的背景键；`backgroundKey` 在 SQLite 里就是主键。 */
    const val KEY = "chat_bg"

    /** 落库值：沿用旧版的 0 浅灰与 5 自定义图，新写入不再产生 2..4。 */
    private const val STORED_SHALLOW = "0"
    private const val STORED_FOLLOW_THEME = "1"
    private const val STORED_CUSTOM = "5"

    /**
     * 背景下标转落库值。
     * 自定义图继续写旧值 5，避免和旧版 2..4（四套旧渐变）撞车，老数据才能区分开。
     *
     * @param index 界面下标 [SHALLOW_INDEX] / [FOLLOW_THEME_INDEX] / [CUSTOM_INDEX]
     * @return 写进 `app_settings` 的字符串
     */
    fun storageValue(index: Int): String = when (index) {
        FOLLOW_THEME_INDEX -> STORED_FOLLOW_THEME
        CUSTOM_INDEX -> STORED_CUSTOM
        else -> STORED_SHALLOW
    }

    /**
     * 读取背景下标，兼容旧版数字值并归并：
     * 旧版 0 浅灰保留，旧版 1..4 四套固定渐变归并为跟随主题，旧版 5 与新版自定义都落到 2；
     * 读不到、脏值或越界一律默认 0（浅灰）。
     *
     * @param get 按 key 读设置值
     */
    suspend fun readIndex(get: suspend (String) -> String?): Int =
        when (get(KEY)?.toIntOrNull() ?: 0) {
            SHALLOW_INDEX -> SHALLOW_INDEX
            in FOLLOW_THEME_INDEX..4 -> FOLLOW_THEME_INDEX
            5 -> CUSTOM_INDEX
            else -> SHALLOW_INDEX
        }

    /**
     * 把背景刷到某个 View 上。
     *
     * 自定义图读不出来（用户清过数据、文件损坏）时静默回落默认背景——
     * 背景是装饰，失败了不该弹错误挡住聊天。
     * 跟随主题的 drawable 里是主题属性，setBackgroundResource 会按 View 当前主题解析，
     * 换配色后重新调用本方法就会变色。
     */
    fun applyTo(context: Context, view: View, index: Int) {
        if (index == CUSTOM_INDEX) {
            val bitmap = load(context)
            if (bitmap != null) {
                view.background = BitmapDrawable(context.resources, bitmap).apply {
                    gravity = Gravity.FILL
                }
                return
            }
        }
        runCatching { view.setBackgroundResource(resourceAt(index)) }
    }

    // ---- 自定义图片存取 ----
    /**
     * 文件相关处理。
     *
     * @param context 上下文
     * @return File 类型结果
     */
    private fun file(context: Context): File = File(File(context.filesDir, "backgrounds"), "chat_bg.jpg")

    /**
     * 自定义背景：按屏幕宽度降采样后存成 jpg。
     *
     * 直接存原图会把几 MB 的位图塞进内存，滚动消息时很容易 OOM，
     * 而且背景只铺满一屏，留全分辨率没有意义。
     */
    fun save(context: Context, uri: Uri): Boolean = runCatching {
        val maxWidth = context.resources.displayMetrics.widthPixels.coerceAtLeast(1080)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0) return false

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxWidth) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = context.contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, options)
        } ?: return false

        val dest = file(context)
        dest.parentFile?.mkdirs()
        FileOutputStream(dest).use { bitmap.compress(Bitmap.CompressFormat.JPEG, 88, it) }
        bitmap.recycle()
        true
    }.getOrDefault(false)

    /**
     * 从数据源加载数据。
     *
     * @param context 上下文
     * @return Bitmap? 类型结果
     */
    fun load(context: Context): Bitmap? {
        val file = file(context)
        if (!file.exists()) return null
        return runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
    }
}
