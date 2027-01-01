package com.rabbitc.hanbao.core.files

import com.rabbitc.hanbao.core.data.db.AttachmentEntity
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.Base64

/**
 * 附件的持久化切片读取口径（Android 与 CLI 对齐）。
 *
 * 切片是**可重建的派生物**：原图仍在 [AttachmentEntity.localPath]，
 * 老附件没有切片时按需从原图现场重建，不需要额外数据迁移。
 * 文件文字识别只走服务商，这里不做本地抽取。
 */
object AttachmentMedia {

    private val lenientJson = Json { ignoreUnknownKeys = true }

    // ---- 切片路径编解码 ----
    /** 切片路径 JSON 数组 → 路径列表；老数据 / 坏数据一律当空。 */
    fun decodeSlicePaths(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            lenientJson.decodeFromString<List<String>>(raw).filter { it.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    /** 路径列表 → JSON 数组。 */
    fun encodeSlicePaths(paths: List<String>): String =
        if (paths.isEmpty()) "" else lenientJson.encodeToString(paths)

    // ---- 图片判定与编码 ----
    /** 把磁盘路径编码为 data-url；读不到就跳过。 */
    fun encodeFile(path: String, mime: String = "image/jpeg"): String? = runCatching {
        val bytes = File(path).readBytes()
        if (bytes.isEmpty()) null else "data:$mime;base64," + Base64.getEncoder().encodeToString(bytes)
    }.getOrNull()

    private val IMAGE_EXTS = listOf(".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp")

    /**
     * 是否图片附件。
     *
     * mime 以 `image/` 为准；mime 为空的历史数据退回看文件扩展名。
     * 语音（m4a）/ 文档（pdf、md 等）都必须排除：把它们当 image_url 发给服务商会
     * 直接 400 "You have uploaded an unsupported image"，整轮带图请求随之失败。
     */
    fun isImage(entity: AttachmentEntity): Boolean {
        val mime = entity.mimeType.trim().lowercase()
        if (mime.isNotEmpty()) return mime.startsWith("image/")
        val path = entity.localPath.lowercase()
        return IMAGE_EXTS.any { path.endsWith(it) }
    }

    /**
     * 一个附件对应的图片 data-url 列表（切片原序，绝不返回半张长图）。
     *
     * 非图片附件一律返回空：历史上下文里的语音、文档不能进 image_url 通道。
     * 有 [AttachmentEntity.slicePaths] 时只读切片，不重复解码原图；
     * 老附件没有切片则退回读 localPath（单张）。
     */
    fun imageDataUrls(entity: AttachmentEntity): List<String> {
        if (!isImage(entity)) return emptyList()
        val paths = decodeSlicePaths(entity.slicePaths)
        val src = if (paths.isNotEmpty()) paths else listOf(entity.localPath)
        return src.mapNotNull { encodeFile(it) }
    }

    // ---- 长图阅读说明 ----
    /** 长图的阅读顺序说明；普通图为空。 */
    fun imageNote(entity: AttachmentEntity): String {
        val count = decodeSlicePaths(entity.slicePaths).size
        if (count <= 1) return ""
        val plan = LongImageSlicer.plan(entity.width, entity.height)
        return when {
            entity.width > 0 && entity.height > 0 && !plan.coversLongAxis() ->
                "【长图过长，仅展示前 $count 段，完整内容可按需读取】"
            LongImageSlicer.Axis.HORIZONTAL == plan.axis ->
                "【长图，共 $count 段，按从左到右顺序拼接】"
            else -> "【长图，共 $count 段，按从上到下顺序拼接】"
        }
    }
}
