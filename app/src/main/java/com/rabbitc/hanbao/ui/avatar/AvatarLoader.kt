package com.rabbitc.hanbao.ui.avatar

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import com.google.android.material.imageview.ShapeableImageView
import java.io.File

/**
 * 角色形象加载：既支持内置预设（avatarUri 存下标 "0".."3"），
 * 也支持用户自己上传的图片（avatarUri 存 "file:/data/.../c_xxx.png"）。
 *
 * 上传的图先在裁剪页确认构图，再导出 256px 方图存进应用私有目录 `files/avatars/`，
 * 只在本机使用，不参与备份。
 */
object AvatarLoader {

    const val FILE_PREFIX = "file:"

    /** 通知栏圆形头像边长（px）：256px 源图下采样到 192，清晰且不撑大通知 binder。 */
    private const val NOTIFY_ICON_PX = 192

    // 进程内缓存：key 为路径加文件修改时间，替换头像后旧键自动失效。
    private val cache = HashMap<String, Bitmap>()

    // ---- 通知大图标与圆形裁剪 ----
    /**
     * 通知栏右侧大图标：用角色自己的头像（自定义上传优先，否则按角色 id / 预设 key 回落预设头像）。
     *
     * 参考 QQ 通知样式裁成圆形透明底；解码或裁剪失败返回 null，由调用方省略大图标。
     */
    fun notificationBitmap(context: Context, companionId: Long, avatarRef: String?): Bitmap? {
        val source = customBitmap(avatarRef) ?: runCatching {
            BitmapFactory.decodeResource(context.resources, AvatarPresets.resolve(companionId, avatarRef))
        }.getOrNull() ?: return null
        return runCatching { circleCrop(source, NOTIFY_ICON_PX) }.getOrNull()
    }

    /** 居中裁正方形后缩放到目标边长，再用椭圆裁剪出圆形透明底位图。 */
    private fun circleCrop(source: Bitmap, size: Int): Bitmap {
        val side = minOf(source.width, source.height)
        val square = Bitmap.createBitmap(
            source,
            (source.width - side) / 2,
            (source.height - side) / 2,
            side,
            side,
        )
        val scaled = Bitmap.createScaledBitmap(square, size, size, true)
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = BitmapShader(scaled, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        canvas.drawOval(RectF(0f, 0f, size.toFloat(), size.toFloat()), paint)
        return out
    }

    // ---- 视图绑定 ----
    /** 统一的绑定入口：有自定义图就显示它，否则回落到预设头像。 */
    fun bind(view: ShapeableImageView, companionId: Long, avatarRef: String?) {
        val bitmap = customBitmap(avatarRef)
        if (bitmap != null) view.setImageBitmap(bitmap) else {
            view.setImageResource(AvatarPresets.resolve(companionId, avatarRef))
        }
    }

    // ---- 自定义头像缓存 ----
    /** 读取自定义头像文件（带按修改时间的缓存）。 */
    fun customBitmap(avatarRef: String?): Bitmap? {
        if (avatarRef.isNullOrBlank() || !avatarRef.startsWith(FILE_PREFIX)) return null
        val path = avatarRef.removePrefix(FILE_PREFIX)
        val file = File(path)
        if (!file.exists()) return null
        val key = "$path@${file.lastModified()}"
        cache[key]?.let { return it }
        val decoded = runCatching { BitmapFactory.decodeFile(path) }.getOrNull() ?: return null
        cache.keys.filter { it.startsWith("$path@") }.forEach { cache.remove(it) }
        cache[key] = decoded
        return decoded
    }

    // ---- 裁剪结果落盘 ----
    /**
     * 保存裁剪页导出的方图。
     *
     * 裁剪页已经把选择区域压缩成 256px PNG，这里只负责搬到头像目录并换一个正式文件名；
     * 不再二次居中裁剪，否则用户在裁剪页里选的构图会被推翻。
     */
    fun saveCropped(context: Context, croppedPath: String): String? {
        val app = context.applicationContext
        return runCatching {
            val source = File(croppedPath)
            if (!source.exists()) return null
            val dir = File(app.filesDir, "avatars").apply { mkdirs() }
            val dest = File(dir, "c_${System.currentTimeMillis()}.png")
            source.copyTo(dest, overwrite = true)
            source.delete()
            FILE_PREFIX + dest.absolutePath
        }.getOrNull()
    }
}
