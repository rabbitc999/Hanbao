package com.rabbitc.hanbao.ui.chat

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.AnimationUtils
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 语音波形 / 频谱柱控件。
 *
 * 两种用法共用同一套竖条绘制：
 * - 历史语音气泡：[setBars] 一次性传入整段语音的 FFT 包络柱（静态）；
 * - 录音弹窗：[pushBars] 每帧传入实时 FFT 频谱柱，内部做快升慢降平滑，
 *   停止推送后目标值衰减回零，柱高跟着说话音量变大变小。
 *
 * 未收到数据（或加载失败）时画一副固定的占位波形，不留空白也不撑大布局。
 */
class VoiceWaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    // ---- 绘制状态与动画循环 ----
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()

    /** 当前画出来的柱值（0..1）；null = 还没数据，画占位波形。 */
    private var current: FloatArray? = null
    /** 实时模式的目标柱值；静态模式为 null。 */
    private var target: FloatArray? = null
    private var animating = false
    private var lastPushAt = 0L

    /** 柱色；默认中性灰，绑定方会随气泡文字色 / 主题色改。 */
    var barColor: Int = DEFAULT_COLOR
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private val frame = object : Runnable {
        override fun run() {
            val cur = current ?: return
            val tgt = target ?: return
            var moving = false
            for (i in cur.indices) {
                cur[i] += (tgt[i] - cur[i]) * SMOOTH
                if (abs(tgt[i] - cur[i]) > 0.005f) moving = true
            }
            // 约一帧没收到新频谱就当作停顿：目标值自己回落，柱跟着矮下去
            if (AnimationUtils.currentAnimationTimeMillis() - lastPushAt > DECAY_AFTER_MS) {
                for (i in tgt.indices) tgt[i] *= DECAY
                moving = true
            }
            invalidate()
            if (moving) postOnAnimation(this) else animating = false
        }
    }

    // ---- 柱值输入 ----
    /** 静态设置柱值（历史语音气泡）；空数组回到占位波形。 */
    fun setBars(values: FloatArray) {
        stopAnimation()
        target = null
        current = if (values.isEmpty()) null else FloatArray(values.size) { values[it].coerceIn(0f, 1f) }
        invalidate()
    }

    /** 实时推入一帧频谱柱（录音弹窗），内部平滑过渡。 */
    fun pushBars(values: FloatArray) {
        if (values.isEmpty()) return
        val cur = current
        if (cur == null || cur.size != values.size) {
            current = FloatArray(values.size)
            target = FloatArray(values.size) { values[it].coerceIn(0f, 1f) }
        } else {
            val tgt = target
            if (tgt == null) {
                target = FloatArray(values.size) { values[it].coerceIn(0f, 1f) }
            } else {
                for (i in values.indices) tgt[i] = values[i].coerceIn(0f, 1f)
            }
        }
        lastPushAt = AnimationUtils.currentAnimationTimeMillis()
        if (!animating) {
            animating = true
            postOnAnimation(frame)
        }
    }

    // ---- 重置、生命周期与绘制 ----
    /** 回到占位波形并停掉动画（录音开始 / 结束时调用）。 */
    fun reset() {
        stopAnimation()
        target = null
        current = null
        invalidate()
    }

    private fun stopAnimation() {
        animating = false
        removeCallbacks(frame)
    }

    override fun onDetachedFromWindow() {
        stopAnimation()
        super.onDetachedFromWindow()
    }

    /**
     * 未指定尺寸时按密度给出固定的默认宽高，避免波形柱把气泡撑大或压扁；
     * 外层布局仍可通过 MeasureSpec 覆盖。
     */
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val defW = (60 * resources.displayMetrics.density).toInt()
        val defH = (24 * resources.displayMetrics.density).toInt()
        setMeasuredDimension(
            resolveSize(defW, widthMeasureSpec),
            resolveSize(defH, heightMeasureSpec),
        )
    }

    /**
     * 按当前柱值居中绘制圆角竖条；无数据时画占位波形，避免空白或加载失败时布局跳动。
     * 柱高由 0..1 归一化值映射，最小高度保留圆角直径。
     */
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val values = current
        val bars = values ?: PLACEHOLDER
        val n = bars.size
        if (n == 0) return
        paint.color = barColor
        val cell = w / n
        val barW = max(1f, cell * 0.55f)
        val radius = barW / 2f
        val minH = min(h, radius * 2f)
        val centerY = h / 2f
        for (i in 0 until n) {
            val v = bars[i].coerceIn(0f, 1f)
            val barH = minH + (h - minH) * v
            val left = cell * i + (cell - barW) / 2f
            val top = centerY - barH / 2f
            rect.set(left, top, left + barW, top + barH)
            canvas.drawRoundRect(rect, radius, radius, paint)
        }
    }

    private companion object {
        const val DEFAULT_COLOR = 0xFF9AA3AD.toInt()

        /** 未加载出数据时的占位波形（16 根，错落有致，与语音频谱同口径）。 */
        val PLACEHOLDER: FloatArray = floatArrayOf(
            0.30f, 0.55f, 0.38f, 0.78f, 0.95f, 0.62f, 0.44f, 0.82f,
            0.56f, 0.90f, 0.50f, 0.68f, 0.34f, 0.60f, 0.42f, 0.26f,
        )

        const val SMOOTH = 0.42f
        const val DECAY = 0.86f
        const val DECAY_AFTER_MS = 70L
    }
}
