package com.rabbitc.hanbao.ui.chat

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.google.android.material.imageview.ShapeableImageView
import com.rabbitc.hanbao.R
import com.google.android.material.shape.CornerFamily
import com.google.android.material.shape.ShapeAppearanceModel
import java.io.File
import kotlin.math.roundToInt

/**
 * 消息气泡里的图片渲染。
 *
 * 一条消息可以带多张图：单张按原比例尽量铺满（最宽 210dp、最高 260dp），
 * 两张及以上排成两列方形网格，最多显示 6 张。
 * 单张长图同样完整显示原图（等比、不裁剪），点开全屏看整张；发给 AI 的长图切片
 * 只是模型请求的派生物，不在用户端拆片展示。
 *
 * 解码一律带降采样：手机相册里常见的 4000×3000 原图直接读进 ImageView 会 OOM，
 * 列表滚动时也会卡，所以按目标像素反推 inSampleSize，再进 LruCache。
 */
object ImageMessages {

    // ---- 缓存与尺寸辅助 ----
    private const val MAX_IMAGES = 6
    private const val CACHE_BYTES = 16 * 1024 * 1024

    private val cache = object : LruCache<String, Bitmap>(CACHE_BYTES) {
        /**
         * sizeOf相关处理。
         *
         * @param key 键
         * @param value 值
         * @return Int 类型结果
         */
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /**
     * dp 转 px。
     * 布局代码里需按屏幕密度换算。
     *
     * @param context 上下文
     * @param value 值
     * @return Int 类型结果
     */
    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).roundToInt()

    // ---- 气泡图片网格渲染 ----
    /**
     * 在 [container] 里按 [paths] 重新铺一遍图片。
     *
     * @param maxWidthPx 气泡允许的最大宽度（像素）
     * @param onOpen 点某张图时回调，交给上层做全屏预览
     * @param onLongPress 长按某张图时回调，参数是被长按的图片本身（菜单要贴着它弹）。
     *                    图片自己消费了触摸事件，必须显式往上传，
     *                    否则复制 / 删除这条消息的菜单在图片消息上永远出不来。
     */
    fun render(
        container: LinearLayout,
        paths: List<String>,
        maxWidthPx: Int,
        onOpen: (String) -> Unit,
        onLongPress: (View) -> Unit,
    ) {
        container.removeAllViews()
        val shown = paths.take(MAX_IMAGES)
        if (shown.isEmpty()) {
            container.isVisible = false
            return
        }
        container.isVisible = true
        val context = container.context
        val gap = dp(context, 4)
        val corner = dp(context, 10).toFloat()

        if (shown.size == 1) {
            val path = shown.first()
            val (width, height) = sizeFor(path, maxWidthPx, dp(context, 260), dp(context, 120))
            container.addView(imageView(context, path, width, height, corner, onOpen, onLongPress))
            return
        }

        // 两列方形网格
        val cell = (maxWidthPx - gap) / 2
        var row: LinearLayout? = null
        shown.forEachIndexed { index, path ->
            if (index % 2 == 0) {
                row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = if (index == 0) 0 else gap }
                }
                container.addView(row)
            }
            val view = imageView(context, path, cell, cell, corner, onOpen, onLongPress)
            view.layoutParams = LinearLayout.LayoutParams(cell, cell).apply {
                if (index % 2 == 1) marginStart = gap
            }
            row?.addView(view)
        }
    }

    // ---- 单图视图与降采样加载 ----
    /**
     * 图片View相关处理。
     *
     * @param context 上下文
     * @param path 路径
     * @param width width
     * @param height height
     * @param corner corner
     * @param onOpen onOpen
     * @param onLongPress onLongPress
     * @return ShapeableImageView 类型结果
     */
    private fun imageView(
        context: Context,
        path: String,
        width: Int,
        height: Int,
        corner: Float,
        onOpen: (String) -> Unit,
        onLongPress: (View) -> Unit,
        scaleType: ImageView.ScaleType = ImageView.ScaleType.CENTER_CROP,
    ): ShapeableImageView {
        val view = ShapeableImageView(context)
        view.layoutParams = LinearLayout.LayoutParams(width, height)
        view.shapeAppearanceModel = ShapeAppearanceModel.builder()
            .setAllCorners(CornerFamily.ROUNDED, corner)
            .build()
        // 圆角保留，同时给 1dp 灰色描边：白气泡 / 浅灰底上的图片不至于糊成一块。
        // ShapeableImageView 的描边画在图片边缘内侧，不会把图片挤出既定宽高。
        view.strokeWidth = dp(context, 1).toFloat()
        view.strokeColor = ColorStateList.valueOf(
            ContextCompat.getColor(context, R.color.qq_image_border),
        )
        view.scaleType = scaleType
        val bitmap = load(path, maxOf(width, height))
        if (bitmap != null) {
            view.setImageBitmap(bitmap)
        } else {
            // 文件被清理掉了：留一个灰块，至少不会显示成一张破图
            view.setBackgroundColor(0xFFF1F2F4.toInt())
        }
        view.setOnClickListener { onOpen(path) }
        view.setOnLongClickListener {
            onLongPress(view)
            true
        }
        return view
    }

    /**
     * 单图尺寸：先按最大宽度铺开，超高就反过来压宽度。
     *
     * 关键是**不裁剪**——只在高度上做限制会让竖图被 centerCrop 切掉上下，
     * 用户点开全屏才发现原图比气泡里多一截。这里让宽高比始终等于原图。
     */
    private fun sizeFor(path: String, maxWidth: Int, maxHeight: Int, minHeight: Int): Pair<Int, Int> {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { BitmapFactory.decodeFile(path, bounds) }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return maxWidth to maxHeight / 2
        val ratio = bounds.outHeight.toFloat() / bounds.outWidth

        var width = maxWidth
        var height = (width * ratio).roundToInt()
        if (height > maxHeight) {
            height = maxHeight
            width = (height / ratio).roundToInt()
        }
        if (height < minHeight) {
            height = minHeight
            width = (height / ratio).roundToInt().coerceAtMost(maxWidth)
        }
        return width to height
    }

    /** 降采样读图，走内存缓存；[targetPx] 是显示边长的上限。 */
    fun load(path: String, targetPx: Int): Bitmap? {
        val file = File(path)
        if (!file.exists()) return null
        val key = "$path|$targetPx|${file.lastModified()}"
        cache.get(key)?.let { return it }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, targetPx)
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val bitmap = runCatching { BitmapFactory.decodeFile(path, options) }.getOrNull() ?: return null
        cache.put(key, bitmap)
        return bitmap
    }

    /**
     * sampleSize相关处理。
     *
     * @param width width
     * @param height height
     * @param target 目标
     * @return Int 类型结果
     */
    private fun sampleSize(width: Int, height: Int, target: Int): Int {
        var sample = 1
        var w = width
        var h = height
        while (w / 2 >= target && h / 2 >= target) {
            w /= 2
            h /= 2
            sample *= 2
        }
        return sample
    }
}

// ---- 全屏原图预览 ----
/**
 * 全屏看原图：黑底、等比完整显示，双指缩放 / 单指拖动 / 双击放大，单击关闭。
 *
 * 缩放直接复用 PDF 预览那套 [ZoomableImageView]，不另写手势；单击关闭走它的
 * [ZoomableImageView.onSingleTap]，等过双击间隔确认不是双击才触发，双击放大不会误关。
 * 用 Dialog 而不是新建 Activity，是为了不打断聊天页的状态（输入框草稿、滚动位置）。
 */
object ImagePreviewDialog {

    /** 操作提示停留时长（毫秒），之后淡出，不一直挡着原图。 */
    private const val HINT_MS = 3500L

    /**
     * 显示界面或提示。
     *
     * @param context 上下文
     * @param path 路径
     */
    fun show(context: Context, path: String) {
        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val image = ZoomableImageView(context).apply {
            setBackgroundColor(Color.BLACK)
            ImageMessages.load(path, 1440)?.let { setImageBitmap(it) }
        }
        val hint = TextView(context).apply {
            text = "双指缩放 · 单指拖动 · 双击放大 · 单击关闭"
            textSize = 11f
            setTextColor(Color.WHITE)
            setBackgroundResource(R.drawable.bg_overlay_pill)
            val padH = ImageMessages.dp(context, 12)
            val padV = ImageMessages.dp(context, 4)
            setPadding(padH, padV, padH, padV)
        }
        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            addView(
                image,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            addView(
                hint,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
                ).apply { bottomMargin = ImageMessages.dp(context, 56) },
            )
        }
        dialog.setContentView(
            root,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        dialog.window?.let { window: Window ->
            window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            window.setGravity(Gravity.CENTER)
        }
        image.onSingleTap = { dialog.dismiss() }
        // 提示几秒后淡出；弹窗先关掉时一并撤掉这个回调
        val hideHint = Runnable {
            hint.animate().alpha(0f).setDuration(300).withEndAction { hint.visibility = View.GONE }.start()
        }
        hint.postDelayed(hideHint, HINT_MS)
        dialog.setOnDismissListener { hint.removeCallbacks(hideHint) }
        dialog.show()
    }
}
