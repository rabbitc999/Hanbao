package com.rabbitc.hanbao.ui.chat

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import androidx.core.graphics.PathParser
import java.io.StringReader

/**
 * 把插件包自带的 SVG 图标渲染成高分辨率 Bitmap。
 *
 * 聊天+面板的图标来自插件自己的包，不引用宿主系统 drawable——这样用户插件也能
 * 自带图标。这里只实现图标场景需要的最小 SVG 子集（rect / circle / ellipse / line /
 * polygon / polyline / path + fill / stroke / g 继承），不支持渐变 / 文本 / 滤镜。
 * 解析失败返回 null，调用方用默认图标兜底，绝不让单个坏图标拖垮整个面板。
 */
internal object PluginIconSvg {

    // ---- 解析入口与光栅化 ----
    /** 渲染为 sizePx × sizePx 的图；viewBox 缺省按 100×100 处理。 */
    fun render(svg: String, sizePx: Int): Bitmap? {
        if (svg.isBlank() || sizePx <= 0) return null
        return runCatching {
            val parser = XmlPullParserFactory.newInstance().newPullParser().apply {
                setInput(StringReader(svg))
            }
            val state = DrawState()
            var viewBox = ViewBox(0f, 0f, 100f, 100f)
            var sawSvg = false

            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    when (parser.name.lowercase()) {
                        "svg" -> {
                            sawSvg = true
                            parser.getAttributeValue(null, "viewBox")?.let { ViewBox.parse(it) }?.let { viewBox = it }
                        }
                        "g" -> state.push(styleFrom(parser))
                        "rect" -> drawRect(parser, state, styleFrom(parser))
                        "circle" -> drawCircle(parser, state, styleFrom(parser))
                        "ellipse" -> drawEllipse(parser, state, styleFrom(parser))
                        "line" -> drawLine(parser, state, styleFrom(parser))
                        "polygon", "polyline" -> drawPoints(parser, state, styleFrom(parser))
                        "path" -> drawPath(parser, state, styleFrom(parser))
                    }
                } else if (event == XmlPullParser.END_TAG) {
                    if (parser.name.lowercase() != "svg") state.pop()
                }
                event = parser.next()
            }
            if (!sawSvg) return null
            rasterize(svg, viewBox, state.shapes, sizePx)
        }.getOrNull()
    }

    /** 实际把收集到的图元画到 Bitmap；viewBox 决定缩放与平移。 */
    private fun rasterize(svg: String, vb: ViewBox, shapes: List<Shape>, sizePx: Int): Bitmap? {
        if (vb.w <= 0 || vb.h <= 0 || shapes.isEmpty()) return null
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val scale = minOf(sizePx / vb.w, sizePx / vb.h)
        canvas.save()
        canvas.scale(scale, scale)
        canvas.translate(-vb.x, -vb.y)
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        shapes.forEach { shape ->
            val path = shape.path ?: return@forEach
            if (shape.fill != Color.TRANSPARENT) {
                fillPaint.color = shape.fill
                canvas.drawPath(path, fillPaint)
            }
            if (shape.stroke != Color.TRANSPARENT && shape.strokeWidth > 0f) {
                strokePaint.color = shape.stroke
                strokePaint.strokeWidth = shape.strokeWidth
                canvas.drawPath(path, strokePaint)
            }
        }
        canvas.restore()
        return bitmap
    }

    // ===== 图元收集：把属性转换成 android.graphics.Path 与颜色 =====

    // ---- 基本图元转换 ----
    /**
     * 绘制Rect。
     *
     * @param p p
     * @param s s
     * @param style style
     */
    private fun drawRect(p: XmlPullParser, s: DrawState, style: Style) {
        val x = num(p, "x"); val y = num(p, "y")
        val w = num(p, "width"); val h = num(p, "height")
        if (w <= 0 || h <= 0) return
        val rx = num(p, "rx", num(p, "ry"))
        val path = Path()
        if (rx > 0) path.addRoundRect(
            x, y, x + w, y + h, rx, rx, Path.Direction.CW,
        ) else path.addRect(x, y, x + w, y + h, Path.Direction.CW)
        s.emit(path, style)
    }

    /**
     * 绘制Circle。
     *
     * @param p p
     * @param s s
     * @param style style
     */
    private fun drawCircle(p: XmlPullParser, s: DrawState, style: Style) {
        val cx = num(p, "cx"); val cy = num(p, "cy"); val r = num(p, "r")
        if (r <= 0) return
        val path = Path().apply { addCircle(cx, cy, r, Path.Direction.CW) }
        s.emit(path, style)
    }

    /**
     * 绘制Ellipse。
     *
     * @param p p
     * @param s s
     * @param style style
     */
    private fun drawEllipse(p: XmlPullParser, s: DrawState, style: Style) {
        val cx = num(p, "cx"); val cy = num(p, "cy")
        val rx = num(p, "rx"); val ry = num(p, "ry")
        if (rx <= 0 || ry <= 0) return
        val path = Path().apply {
            addOval(cx - rx, cy - ry, cx + rx, cy + ry, Path.Direction.CW)
        }
        s.emit(path, style)
    }

    /**
     * 绘制Line。
     *
     * @param p p
     * @param s s
     * @param style style
     */
    private fun drawLine(p: XmlPullParser, s: DrawState, style: Style) {
        val path = Path().apply {
            moveTo(num(p, "x1"), num(p, "y1"))
            lineTo(num(p, "x2"), num(p, "y2"))
        }
        s.emit(path, style)
    }

    /**
     * 绘制Points。
     *
     * @param p p
     * @param s s
     * @param style style
     */
    private fun drawPoints(p: XmlPullParser, s: DrawState, style: Style) {
        val pts = p.getAttributeValue(null, "points") ?: return
        val nums = SPLIT_NUMBERS.split(pts.trim()).filter { it.isNotBlank() }.mapNotNull { it.toFloatOrNull() }
        if (nums.size < 4) return
        val path = Path()
        path.moveTo(nums[0], nums[1])
        var i = 2
        while (i + 1 < nums.size) {
            path.lineTo(nums[i], nums[i + 1])
            i += 2
        }
        if (p.name.lowercase() == "polygon") path.close()
        s.emit(path, style)
    }

    /**
     * 绘制Path。
     *
     * @param p p
     * @param s s
     * @param style style
     */
    private fun drawPath(p: XmlPullParser, s: DrawState, style: Style) {
        val d = p.getAttributeValue(null, "d") ?: return
        val path = runCatching { PathParser.createPathFromPathData(d) }.getOrNull() ?: return
        s.emit(path, style)
    }

    // ---- 样式继承与状态栈 ----
    /** 读取元素自身属性；没写的字段为 null，表示继承 g 的样式。 */
    private fun styleFrom(p: XmlPullParser): Style = Style(
        fill = p.getAttributeValue(null, "fill")?.let { parseColor(it) },
        stroke = p.getAttributeValue(null, "stroke")?.let { parseColor(it) },
        strokeWidth = p.getAttributeValue(null, "stroke-width")?.toFloatOrNull(),
    )

    /**
     * 绘制样式栈：g 元素压入它的样式，子图元与最近一层 g 样式合并。
     * 图元自身没写的属性沿用 g 的（如 `<g stroke="#fff" fill="none">` 下的 path）。
     */
    private class DrawState {
        val shapes = mutableListOf<Shape>()
        private val groupStyles = ArrayDeque<Style>()

        /** g 入栈：与父 g 合并，未指定的字段继承父级。 */
        fun push(style: Style) {
            val parent = groupStyles.lastOrNull() ?: Style()
            groupStyles.addLast(
                Style(
                    fill = style.fill ?: parent.fill,
                    stroke = style.stroke ?: parent.stroke,
                    strokeWidth = style.strokeWidth ?: parent.strokeWidth,
                ),
            )
        }

        /**
         * pop相关处理。
         */
        fun pop() {
            if (groupStyles.isNotEmpty()) groupStyles.removeLast()
        }

        /** 图元入列：与最近一层 g 合并，最终都给出确定值。 */
        fun emit(path: Path, own: Style) {
            val g = groupStyles.lastOrNull() ?: Style()
            shapes += Shape(
                path = path,
                fill = own.fill ?: g.fill ?: Color.BLACK,
                stroke = own.stroke ?: g.stroke ?: Color.TRANSPARENT,
                strokeWidth = own.strokeWidth ?: g.strokeWidth ?: 0f,
            )
        }
    }

    /** null = 未指定（继承）；显式 none 解析为 Color.TRANSPARENT。 */
    private data class Style(
        val fill: Int? = null,
        val stroke: Int? = null,
        val strokeWidth: Float? = null,
    )

    /**
     * Shape 类。
     */
    private data class Shape(
        val path: Path?,
        val fill: Int,
        val stroke: Int,
        val strokeWidth: Float,
    )

    // ---- 数据类型与辅助解析 ----
    /**
     * ViewBox 类。
     */
    private data class ViewBox(val x: Float, val y: Float, val w: Float, val h: Float) {
        companion object {
            /**
             * 解析相关处理。
             *
             * @param raw raw
             * @return ViewBox? 类型结果
             */
            fun parse(raw: String): ViewBox? {
                val parts = SPLIT_NUMBERS.split(raw.trim()).mapNotNull { it.toFloatOrNull() }
                return if (parts.size == 4) ViewBox(parts[0], parts[1], parts[2], parts[3]) else null
            }
        }
    }

    /**
     * num相关处理。
     *
     * @param p p
     * @param name name
     * @param default default
     * @return Float 类型结果
     */
    private fun num(p: XmlPullParser, name: String, default: Float = 0f): Float =
        p.getAttributeValue(null, name)?.toFloatOrNull() ?: default

    // ---- 颜色解析 ----
    /** SVG 颜色：#RGB / #RRGGBB / #AARRGGBB / none / 少数颜色名；解析不了按透明处理。 */
    internal fun parseColor(raw: String): Int {
        val v = raw.trim()
        if (v.equals("none", true)) return Color.TRANSPARENT
        if (v.startsWith("#")) {
            val hex = v.removePrefix("#")
            return runCatching {
                when (hex.length) {
                    3 -> {
                        val r = hex[0].toString().repeat(2).toInt(16)
                        val g = hex[1].toString().repeat(2).toInt(16)
                        val b = hex[2].toString().repeat(2).toInt(16)
                        Color.rgb(r, g, b)
                    }
                    6 -> Color.rgb(
                        hex.substring(0, 2).toInt(16),
                        hex.substring(2, 4).toInt(16),
                        hex.substring(4, 6).toInt(16),
                    )
                    8 -> Color.argb(
                        hex.substring(0, 2).toInt(16),
                        hex.substring(2, 4).toInt(16),
                        hex.substring(4, 6).toInt(16),
                        hex.substring(6, 8).toInt(16),
                    )
                    else -> Color.TRANSPARENT
                }
            }.getOrDefault(Color.TRANSPARENT)
        }
        return when (v.lowercase()) {
            "white" -> Color.WHITE
            "black" -> Color.BLACK
            "red" -> Color.RED
            "transparent" -> Color.TRANSPARENT
            else -> Color.TRANSPARENT
        }
    }

    private val SPLIT_NUMBERS = Regex("[\\s,]+")
}
