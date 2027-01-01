package com.rabbitc.hanbao.core.files

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Base64
import java.util.UUID
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 图片预处理与长图切分（发送前落盘，历史重挂直接读切片，不重复解码）。
 *
 * 为什么必须切：1280×6457 这类长截图等比缩到 1536px 长边后，短边只剩 304px，
 * 中文正文糊成一团；按长轴切成 5 片 1280×1536 且相邻重叠 128px，短边保持 1280 不缩，
 * 文字才读得清。普通图（比例 ≤2.5）不切，避免无谓增加切片数与 token。
 *
 * 纯几何判定与 EXIF 解析都是纯 JVM 实现，可在 JVM 单测里直接验证；
 * 只有 [process] 触碰 android.graphics.Bitmap。
 */
object LongImageSlicer {

    // ---- 切分参数（与 CLI cli/src/attachments.rs 逐项对齐） ----

    /** 单片长边上限；超过才等比缩。 */
    const val MAX_SLICE_EDGE = 1536

    /** 短边下限：短边 ≤1536 时保持原分辨率不缩，这是保中文可读的关键。 */
    const val MIN_SHORT_EDGE = 512

    /** 自适应切分时的输出短边上限：6 片稠密中文截图压在这之内才能守住 1.5MB 共享图片预算。 */
    const val ADAPT_MAX_SHORT_EDGE = 900

    /** 相邻切片重叠像素（约 10%），避免一行文字被切在边界上断裂。 */
    const val OVERLAP = 128

    /** 单张长图最多几片，与 ImageMessages.MAX_IMAGES 对齐。 */
    const val MAX_SLICES = 6

    /** JPEG 编码质量。 */
    const val QUALITY = 80

    /** 触发长图切分的最小短边：太小的缩略图切了也没意义。 */
    const val MIN_SLICE_SHORT_EDGE = 320

    /** 触发长图切分的宽高比阈值。 */
    const val LONG_RATIO = 2.5f

    /** 长边超过此值且比例 >2.0 时也按长图切。 */
    const val LONG_EDGE_HINT = 2400

    /** 长轴方向：竖图从上到下切，横图从左到右切。 */
    enum class Axis { VERTICAL, HORIZONTAL }

    /** 单个切片的裁剪框（原图坐标）与输出尺寸。 */
    data class Box(
        val x: Int,
        val y: Int,
        val width: Int,
        val height: Int,
        val outWidth: Int,
        val outHeight: Int,
    )

    /** 一张图的完整处理计划。 */
    data class Plan(
        /** EXIF 校正后的宽高。 */
        val width: Int,
        val height: Int,
        val boxes: List<Box>,
        val axis: Axis,
        /** true = 长图沿长轴切片；false = 普通图单张压缩。 */
        val sliced: Boolean,
        /** true = 即使自适应缩放后仍超过 [MAX_SLICES]，只保留前 6 段。 */
        val truncated: Boolean,
    ) {
        /** 拼进 prompt 的阅读顺序说明；普通图为空。 */
        val note: String get() = when {
            truncated -> "【长图过长，仅展示前 ${boxes.size} 段，完整内容可按需读取】"
            sliced && boxes.size > 1 -> when (axis) {
                Axis.VERTICAL -> "【长图，共 ${boxes.size} 段，按从上到下顺序拼接】"
                Axis.HORIZONTAL -> "【长图，共 ${boxes.size} 段，按从左到右顺序拼接】"
            }
            else -> ""
        }

        /** 是否覆盖了原图长轴（单测验证用）。 */
        fun coversLongAxis(): Boolean {
            val long = max(width, height)
            val last = boxes.lastOrNull() ?: return false
            return if (axis == Axis.VERTICAL) last.y + last.height >= long
            else last.x + last.width >= long
        }
    }

    /** 落盘处理结果。原图保留给用户预览 / 备份，切片供模型编码。 */
    data class Processed(
        val originalPath: String,
        val mimeType: String,
        val width: Int,
        val height: Int,
        val slicePaths: List<String>,
        val dataUrls: List<String>,
        val note: String,
    )

    // ---- 纯几何 / EXIF 判定 ----

    /**
     * 按 EXIF 校正后的尺寸计算切分计划。
     *
     * @param width 解码得到的原始宽度
     * @param height 解码得到的原始高度
     * @param orientation EXIF Orientation（1..8，1 = 正常）
     */
    fun plan(width: Int, height: Int, orientation: Int = 1): Plan {
        // 5..8 是带转置的方向，宽高互换；调用方解码后也会按同一方向变换 Bitmap
        val oriented = orientation in 5..8
        val w = if (oriented) max(1, height) else max(1, width)
        val h = if (oriented) max(1, width) else max(1, height)
        val short = min(w, h)
        val long = max(w, h)
        val vertical = h >= w
        val axis = if (vertical) Axis.VERTICAL else Axis.HORIZONTAL
        val ratio = long.toFloat() / short.toFloat()
        val sliced = short >= MIN_SLICE_SHORT_EDGE &&
            (ratio > LONG_RATIO || (long > LONG_EDGE_HINT && ratio > 2.0f))

        // 短边 ≤1536 时 scale=1（不缩），这是中文长截图可读的前提
        val initialScale = if (short > MAX_SLICE_EDGE) {
            max(MIN_SHORT_EDGE.toFloat() / short, MAX_SLICE_EDGE.toFloat() / short)
        } else {
            1f
        }

        if (!sliced) {
            val singleScale = min(1f, MAX_SLICE_EDGE.toFloat() / long.toFloat())
            val outW = clampEdge((w * singleScale).roundToInt())
            val outH = clampEdge((h * singleScale).roundToInt())
            return Plan(w, h, listOf(Box(0, 0, w, h, outW, outH)), axis, false, false)
        }

        // 在原图坐标系里按给定缩放比算切片长边、重叠与步长
        /** 按给定缩放比计算原图坐标系里的切片长边、相邻重叠与步长，重叠不超过切片长的四分之一。
         * @param s 输出像素与原图像素之比的缩放比
         * @return 切片长边、重叠与步长组成的三元组
         */
        fun geometry(s: Float): Triple<Int, Int, Int> {
            val len = max(1, (MAX_SLICE_EDGE / s).roundToInt())
            val ov = min(len / 4, max(1, (OVERLAP / s).roundToInt()))
            return Triple(len, ov, max(1, len - ov))
        }
        /** 计算覆盖整条长轴所需的切片数，至少为 1，按相邻重叠后的有效步长向上取整。
         * @param geo 由 [geometry] 得到的切片长边、重叠与步长
         * @return 需要的切片数量
         */
        fun neededOf(geo: Triple<Int, Int, Int>): Int =
            max(1, ceil((long - geo.second).toFloat() / geo.third.toFloat()).toInt())

        var scale = initialScale
        val ideal = geometry(scale)
        if (neededOf(ideal) > MAX_SLICES) {
            // 理想分辨率需要超过 6 片：不再直接截断尾部，而是自适应缩放让 6 片盖住全图。
            // 输出坐标里每片长 1536、相邻重叠 128，6 片最多覆盖 8576 输出像素；
            // 同时把短边压到 ADAPT_MAX_SHORT_EDGE 以内，守住当前轮 1.5MB 图片预算。
            val coverageOut = MAX_SLICES * MAX_SLICE_EDGE - (MAX_SLICES - 1) * OVERLAP
            val fitScale = min(
                min(1f, coverageOut.toFloat() / long.toFloat()),
                ADAPT_MAX_SHORT_EDGE.toFloat() / short.toFloat(),
            )
            // 只有缩小后短边仍不低于触发阈值才自适应；极端长图（ratio >30）才保留截断兜底。
            if (fitScale * short >= MIN_SLICE_SHORT_EDGE) scale = fitScale
        }

        val (sliceLen, overlap, step) = geometry(scale)
        val needed = neededOf(Triple(sliceLen, overlap, step))
        val count = min(needed, MAX_SLICES)
        val truncated = needed > MAX_SLICES

        val boxes = ArrayList<Box>(count)
        for (i in 0 until count) {
            val start = i * step
            val end = min(long, start + sliceLen)
            val length = max(1, end - start)
            val (bw, bh) = if (vertical) w to length else length to h
            boxes += Box(
                x = if (vertical) 0 else start,
                y = if (vertical) start else 0,
                width = bw,
                height = bh,
                outWidth = clampEdge((bw * scale).roundToInt()),
                outHeight = clampEdge((bh * scale).roundToInt()),
            )
        }
        return Plan(w, h, boxes, axis, true, truncated)
    }

    /** 把输出边长收敛到 1 到 [MAX_SLICE_EDGE] 之间，避免零尺寸或过大画布。 */
    private fun clampEdge(v: Int): Int = max(1, min(MAX_SLICE_EDGE, v))

    /**
     * 从 JPEG APP1 Exif 段解析 Orientation（TIFF IFD0 tag 0x0112）。
     *
     * 竖拍手机照片的 EXIF 常把 90° 写在元数据里而不改像素，若先按原始宽高判断，
     * 会把一张竖图误当成横向长图切错方向。解析失败一律返回 1（正常）。
     */
    fun exifOrientation(bytes: ByteArray): Int {
        if (bytes.size < 12 || bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()) return 1
        var pos = 2
        while (pos + 4 <= bytes.size) {
            if (bytes[pos] != 0xFF.toByte()) { pos++; continue }
            while (pos < bytes.size && bytes[pos] == 0xFF.toByte()) pos++
            if (pos >= bytes.size) return 1
            val marker = bytes[pos++].toInt() and 0xFF
            if (marker == 0xD9 || marker == 0xDA) return 1 // SOS / EOI：EXIF 只可能在之前
            if (marker == 0x01 || marker in 0xD0..0xD7) continue
            if (pos + 2 > bytes.size) return 1
            val len = ((bytes[pos].toInt() and 0xFF) shl 8) or (bytes[pos + 1].toInt() and 0xFF)
            if (len < 2 || pos + len > bytes.size) return 1
            val segStart = pos + 2
            val segLen = len - 2
            if (marker == 0xE1 && segLen >= 14 &&
                bytes[segStart] == 0x45.toByte() && bytes[segStart + 1] == 0x78.toByte() &&
                bytes[segStart + 2] == 0x69.toByte() && bytes[segStart + 3] == 0x66.toByte() &&
                bytes[segStart + 4] == 0.toByte() && bytes[segStart + 5] == 0.toByte()
            ) {
                return parseTiffOrientation(bytes, segStart + 6, segStart + segLen)
            }
            pos += len
        }
        return 1
    }

    /** TIFF 头 + IFD0 里找 Orientation；字节序按 II / MM 判定。 */
    private fun parseTiffOrientation(bytes: ByteArray, start: Int, limit: Int): Int {
        if (start + 8 > limit) return 1
        val little = bytes[start] == 0x49.toByte() && bytes[start + 1] == 0x49.toByte()
        if (!little && !(bytes[start] == 0x4D.toByte() && bytes[start + 1] == 0x4D.toByte())) return 1
        /** 按 TIFF 字节序读取 16 位无符号整数，越界返回 0。 */
        fun u16(at: Int): Int {
            if (at + 2 > limit) return 0
            val a = bytes[at].toInt() and 0xFF
            val b = bytes[at + 1].toInt() and 0xFF
            return if (little) a or (b shl 8) else (a shl 8) or b
        }
        /** 按 TIFF 字节序读取 32 位无符号整数，越界返回 0。 */
        fun u32(at: Int): Long {
            if (at + 4 > limit) return 0L
            val v0 = u16(at).toLong()
            val v1 = u16(at + 2).toLong()
            return if (little) v0 or (v1 shl 16) else (v0 shl 16) or v1
        }
        if (u16(start + 2) != 0x002A) return 1
        val ifd = start + u32(start + 4).toInt()
        if (ifd + 2 > limit) return 1
        val entries = u16(ifd)
        for (i in 0 until min(entries, 128)) {
            val at = ifd + 2 + i * 12
            if (at + 12 > limit) break
            if (u16(at) == 0x0112 && u16(at + 2) == 3) {
                val value = u16(at + 8)
                return if (value in 1..8) value else 1
            }
        }
        return 1
    }

    // ---- Android Bitmap 处理 ----

    /**
     * 从相册 URI 读取原图 → EXIF 校正 → 切分 / 压缩 → 切片落盘并返回 data-url 列表。
     *
     * 原图保留在 `filesDir/attachments/img_<ts>_<uuid>.<ext>`，切片写进同名子目录。
     * 任何解码 / 编码失败都返回 null，调用方退回直接复制原图的旧路径，不让选图失败卡住发送。
     */
    fun process(context: Context, uri: Uri): Processed? = runCatching {
        val dir = File(context.filesDir, "attachments").apply { mkdirs() }
        val stem = "img_${System.currentTimeMillis()}_${UUID.randomUUID()}"
        val header = ByteArray(32)
        var headerLen = 0
        val original = File(dir, "$stem.jpg")
        context.contentResolver.openInputStream(uri)?.use { input ->
            original.outputStream().use { out ->
                val buf = ByteArray(8192)
                var read: Int
                while (input.read(buf).also { read = it } != -1) {
                    if (headerLen < header.size) {
                        val take = min(header.size - headerLen, read)
                        System.arraycopy(buf, 0, header, headerLen, take)
                        headerLen += take
                    }
                    out.write(buf, 0, read)
                }
            }
        } ?: return null
        if (original.length() == 0L) return null

        val head = header.copyOf(headerLen)
        val mime = sniffMime(head)
        val ext = mime.substringAfter('/')
        val named = if (ext == "jpeg") original else File(dir, "$stem.$ext").also {
            if (!original.renameTo(it)) return null
        }
        val rawBytes = named.readBytes()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val orientation = exifOrientation(rawBytes)
        val oriented = applyOrientation(
            BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size) ?: return null,
            orientation,
        )
        val plan = plan(bounds.outWidth, bounds.outHeight, orientation)
        val sliceDir = File(dir, named.nameWithoutExtension).apply { mkdirs() }
        val paths = ArrayList<String>(plan.boxes.size)
        val urls = ArrayList<String>(plan.boxes.size)
        plan.boxes.forEachIndexed { index, box ->
            val slice = cropAndEncode(oriented, box) ?: return null
            val file = File(sliceDir, "slice_%02d.jpg".format(index))
            FileOutputStream(file).use { it.write(slice) }
            paths += file.absolutePath
            urls += "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(slice)
        }
        oriented.recycle()
        Processed(
            originalPath = named.absolutePath,
            mimeType = mime,
            width = plan.width,
            height = plan.height,
            slicePaths = paths,
            dataUrls = urls,
            note = plan.note,
        )
    }.getOrNull()

    /** 按 EXIF 方向旋转 / 镜像，返回新 Bitmap（调用方负责回收原图）。 */
    private fun applyOrientation(src: Bitmap, orientation: Int): Bitmap {
        if (orientation == 1) return src
        val m = Matrix()
        when (orientation) {
            2 -> m.setValues(floatArrayOf(-1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f))
            3 -> m.setValues(floatArrayOf(-1f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 1f))
            4 -> m.setValues(floatArrayOf(1f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 1f))
            5 -> m.setValues(floatArrayOf(0f, 1f, 0f, 1f, 0f, 0f, 0f, 0f, 1f))
            6 -> m.setValues(floatArrayOf(0f, -1f, 0f, 1f, 0f, 0f, 0f, 0f, 1f))
            7 -> m.setValues(floatArrayOf(0f, -1f, 0f, -1f, 0f, 0f, 0f, 0f, 1f))
            8 -> m.setValues(floatArrayOf(0f, 1f, 0f, -1f, 0f, 0f, 0f, 0f, 1f))
            else -> return src
        }
        val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        if (out !== src) src.recycle()
        return out
    }

    /** 裁剪一个切片，必要时缩放，透明通道合成白底后压成 JPEG q80。 */
    private fun cropAndEncode(src: Bitmap, box: Box): ByteArray? {
        val cropped = Bitmap.createBitmap(src, box.x, box.y, box.width, box.height)
        val scaled = if (cropped.width != box.outWidth || cropped.height != box.outHeight) {
            val s = Bitmap.createScaledBitmap(cropped, box.outWidth, box.outHeight, true)
            cropped.recycle()
            s
        } else cropped
        val opaque = if (scaled.hasAlpha()) {
            val white = Bitmap.createBitmap(scaled.width, scaled.height, Bitmap.Config.ARGB_8888)
            white.eraseColor(Color.WHITE)
            Canvas(white).drawBitmap(scaled, 0f, 0f, null)
            scaled.recycle()
            white
        } else scaled
        val bos = ByteArrayOutputStream()
        val ok = opaque.compress(Bitmap.CompressFormat.JPEG, QUALITY, bos)
        opaque.recycle()
        return if (ok) bos.toByteArray() else null
    }

    /** 按魔数识别图片 MIME；未知一律按 JPEG 落盘（下游解码器按字节判断）。 */
    internal fun sniffMime(head: ByteArray): String = when {
        head.size >= 4 && head[0] == 0x89.toByte() && head[1] == 0x50.toByte() &&
            head[2] == 0x4E.toByte() && head[3] == 0x47.toByte() -> "image/png"
        head.size >= 3 && head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() &&
            head[2] == 0xFF.toByte() -> "image/jpeg"
        head.size >= 6 && (head.sliceArray(0..5).contentEquals("GIF87a".toByteArray()) ||
            head.sliceArray(0..5).contentEquals("GIF89a".toByteArray())) -> "image/gif"
        head.size >= 12 && head.sliceArray(0..3).contentEquals("RIFF".toByteArray()) &&
            head.sliceArray(8..11).contentEquals("WEBP".toByteArray()) -> "image/webp"
        else -> "image/jpeg"
    }

    /** 把磁盘上的切片文件编码为 data-url；读不到就跳过，不让坏文件炸掉整轮请求。 */
    fun encodeDataUrl(path: String): String? = runCatching {
        val bytes = File(path).readBytes()
        if (bytes.isEmpty()) null
        else "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(bytes)
    }.getOrNull()
}
