package com.rabbitc.hanbao.ui.chat

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.min

/**
 * 可双指缩放 / 单指拖动 / 双击放大的 ImageView，用于 PDF 页面预览与聊天图片全屏预览。
 *
 * 为什么不用现成的 WebView 缩放：`HtmlPreview.showFullScreen` 靠 WebView 内置缩放，
 * 那是给 SVG/HTML 用的；这里要缩放的是 `PdfRenderer` 直接出来的 Bitmap 与聊天图片。
 * 头像那套 `AvatarCropView` 绑定了方形裁剪框，也不适用。这里用 Android 标准的
 * [ScaleGestureDetector] + [Matrix]，逻辑自包含，不引第三方库。
 *
 * 约定：
 * - 初始（1x）是整图 fitCenter，换图时 [resetZoom] 回到这个状态；
 * - 缩放区间 [1x, [MAX_USER_SCALE]x]，拖到边界会钳住，不会把图片拖出舞台露出黑边；
 * - 缩放焦点跟随手指，双指一松不会跳回中心；
 * - 需要单击关闭的调用方设 [onSingleTap]，等过双击间隔确认不是双击才回调，双击放大不误触。
 */
class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : AppCompatImageView(context, attrs) {

    // ---- 变换状态与初始化 ----
    private val matrix = Matrix()
    private var baseScale = 1f
    private var imageW = 0f
    private var imageH = 0f
    private var lastX = 0f
    private var lastY = 0f

    private val scaleDetector = ScaleGestureDetector(context, ScaleListener())
    private val tapDetector = GestureDetector(context, TapListener())

    /** 单击（确认不是双击）时回调；没设就什么也不做，PDF 翻页预览不设。 */
    var onSingleTap: (() -> Unit)? = null

    init {
        scaleType = ScaleType.MATRIX
        // 持有同一个 Matrix 实例；后续所有变换都改它，再 setImageMatrix 触发重绘。
        super.setImageMatrix(matrix)
    }

    // ---- 位图设置与复位 ----
    /** 换页时传入新位图，自动回到 1x 整页显示。 */
    override fun setImageBitmap(bm: Bitmap?) {
        super.setImageBitmap(bm)
        // 用 Bitmap 的原始尺寸算基准缩放，绕开 BitmapDrawable 按 density 再缩放的坑。
        imageW = bm?.width?.toFloat() ?: 0f
        imageH = bm?.height?.toFloat() ?: 0f
        resetZoom()
    }

    /**
     * 视图尺寸变化时重算内部几何参数。
     * 裁剪框等几何量依赖实际尺寸，尺寸变化必须同步更新。
     *
     * @param w 宽度
     * @param h 高度
     * @param oldw 变化前宽度
     * @param oldh 变化前高度
     */
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        resetZoom()
    }

    /** 回到整页铺满、不裁切的初始状态。 */
    fun resetZoom() {
        if (imageW <= 0 || imageH <= 0 || width <= 0 || height <= 0) return
        baseScale = min(width / imageW, height / imageH)
        matrix.reset()
        matrix.setScale(baseScale, baseScale)
        matrix.postTranslate(
            (width - imageW * baseScale) / 2f,
            (height - imageH * baseScale) / 2f,
        )
        super.setImageMatrix(matrix)
        invalidate()
    }

    // ---- 缩放边界钳制 ----
    /** 当前总缩放（含基准），读 matrix 的 X 缩放分量。 */
    private fun totalScale(): Float {
        val v = FloatArray(9)
        matrix.getValues(v)
        return v[Matrix.MSCALE_X]
    }

    /**
     * 把缩放限制在 [baseScale, baseScale * MAX_USER_SCALE]，并把平移钳在边界内：
     * 图片比舞台窄/矮时居中锁死，否则左右/上下边缘不许越过舞台。
     */
    private fun clamp() {
        if (imageW <= 0 || imageH <= 0 || width <= 0 || height <= 0) return
        val v = FloatArray(9)
        matrix.getValues(v)
        val cur = v[Matrix.MSCALE_X]
        val wanted = cur.coerceIn(baseScale, baseScale * MAX_USER_SCALE)
        if (wanted != cur) {
            // 缩放中心取舞台中心；用户手势的焦点缩放已在 onScale 里做过，这里只兜边界
            matrix.postScale(wanted / cur, wanted / cur, width / 2f, height / 2f)
            matrix.getValues(v)
        }
        val drawnW = imageW * v[Matrix.MSCALE_X]
        val drawnH = imageH * v[Matrix.MSCALE_Y]
        v[Matrix.MTRANS_X] = if (drawnW <= width) {
            (width - drawnW) / 2f
        } else {
            v[Matrix.MTRANS_X].coerceIn(width - drawnW, 0f)
        }
        v[Matrix.MTRANS_Y] = if (drawnH <= height) {
            (height - drawnH) / 2f
        } else {
            v[Matrix.MTRANS_Y].coerceIn(height - drawnH, 0f)
        }
        matrix.setValues(v)
        super.setImageMatrix(matrix)
        invalidate()
    }

    // ---- 触摸事件与手势监听 ----
    @SuppressLint("ClickableViewAccessibility")
    /**
     * 处理触摸事件实现拖拽/手势。
     *
     * @param event 触摸事件
     * @return Boolean 类型结果
     */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val scaleHandled = scaleDetector.onTouchEvent(event)
        val tapHandled = tapDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                lastX = event.getX(0)
                lastY = event.getY(0)
            }
            MotionEvent.ACTION_MOVE -> {
                // 单指拖动（双指时交给 scaleDetector，避免缩放同时平移导致抖动）
                if (!scaleDetector.isInProgress && event.pointerCount == 1) {
                    matrix.postTranslate(event.getX(0) - lastX, event.getY(0) - lastY)
                    clamp()
                }
                lastX = event.getX(0)
                lastY = event.getY(0)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return scaleHandled || tapHandled || true
    }

    /**
     * ScaleListener 类。
     */
    private inner class ScaleListener : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        /**
         * onScale相关处理。
         *
         * @param detector detector
         * @return Boolean 类型结果
         */
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val cur = totalScale()
            val wanted = (cur * detector.scaleFactor).coerceIn(baseScale, baseScale * MAX_USER_SCALE)
            if (wanted != cur) {
                // 以双指中点为锚点缩放，锚点下的内容保持不动
                matrix.postScale(wanted / cur, wanted / cur, detector.focusX, detector.focusY)
                clamp()
            }
            return true
        }
    }

    /**
     * TapListener 类。
     */
    private inner class TapListener : GestureDetector.SimpleOnGestureListener() {
        /** 按下即接管，后续单击确认与双击才都会被派发。 */
        override fun onDown(e: MotionEvent): Boolean = true

        /**
         * onDoubleTap相关处理。
         *
         * @param e e
         * @return Boolean 类型结果
         */
        override fun onDoubleTap(e: MotionEvent): Boolean {
            // 双击在整图与 2.5x 放大之间切换，以点击点为锚点
            val cur = totalScale()
            val target = if (cur > baseScale * 1.4f) baseScale else baseScale * 2.5f
            matrix.postScale(target / cur, target / cur, e.x, e.y)
            clamp()
            return true
        }

        /**
         * 单击确认：等过双击间隔才回调，双击放大不会顺带触发。
         *
         * @param e 触摸事件
         * @return 设置了单击回调时返回 true
         */
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            onSingleTap?.invoke()
            return onSingleTap != null
        }
    }

    // ---- 缩放上限常量 ----
    private companion object {
        /** 最大放大倍数（相对整页 fitCenter）。 */
        const val MAX_USER_SCALE = 5f
    }
}
