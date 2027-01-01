package com.rabbitc.hanbao.core.files

import com.rabbitc.hanbao.core.data.db.AttachmentEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64

/**
 * 附件媒体读取口径：只有图片附件能进 image_url 通道。
 *
 * 历史上下文回挂附件时，语音（m4a）/ 文档（pdf、md 等）若被编码成 data:image/jpeg，
 * 服务商会回 400 "You have uploaded an unsupported image"，整轮带图请求都会失败。
 */
class AttachmentMediaTest {

    /** 写一个临时文件并登记退出时清理。 */
    private fun tempFile(name: String, content: ByteArray): File {
        val dir = Files.createTempDirectory("attachment-media-test").toFile()
        dir.deleteOnExit()
        val file = File(dir, name)
        file.writeBytes(content)
        file.deleteOnExit()
        return file
    }

    @Test
    fun 非图片附件不返回图片dataUrl() {
        val voice = AttachmentEntity(
            localPath = tempFile("voice_7628.m4a", byteArrayOf(1, 2, 3, 4)).absolutePath,
            mimeType = "audio/mp4",
        )
        val pdf = AttachmentEntity(
            localPath = tempFile("doc.pdf", byteArrayOf(5, 6)).absolutePath,
            mimeType = "application/pdf",
        )
        val text = AttachmentEntity(
            localPath = tempFile("note.md", "hello".toByteArray()).absolutePath,
            mimeType = "text/plain",
        )
        assertFalse(AttachmentMedia.isImage(voice))
        assertFalse(AttachmentMedia.isImage(pdf))
        assertFalse(AttachmentMedia.isImage(text))
        assertTrue(AttachmentMedia.imageDataUrls(voice).isEmpty())
        assertTrue(AttachmentMedia.imageDataUrls(pdf).isEmpty())
        assertTrue(AttachmentMedia.imageDataUrls(text).isEmpty())
    }

    @Test
    fun 图片附件按切片顺序返回dataUrl() {
        val one = tempFile("slice_00.jpg", byteArrayOf(0x11, 0x22))
        val two = tempFile("slice_01.jpg", byteArrayOf(0x33, 0x44))
        val entity = AttachmentEntity(
            localPath = tempFile("origin.jpg", byteArrayOf(0x00)).absolutePath,
            mimeType = "image/jpeg",
            slicePaths = AttachmentMedia.encodeSlicePaths(listOf(one.absolutePath, two.absolutePath)),
        )
        assertTrue(AttachmentMedia.isImage(entity))
        val urls = AttachmentMedia.imageDataUrls(entity)
        assertEquals(2, urls.size)
        assertTrue(urls[0].startsWith("data:image/jpeg;base64,"))
        assertEquals(
            Base64.getEncoder().encodeToString(byteArrayOf(0x11, 0x22)),
            urls[0].substringAfter("base64,"),
        )
        assertEquals(
            Base64.getEncoder().encodeToString(byteArrayOf(0x33, 0x44)),
            urls[1].substringAfter("base64,"),
        )
    }

    @Test
    fun mime为空的历史附件按扩展名识别() {
        val oldImage = AttachmentEntity(
            localPath = tempFile("img_old.jpg", byteArrayOf(0x77)).absolutePath,
            mimeType = "",
        )
        val oldAudio = AttachmentEntity(
            localPath = tempFile("voice_old.m4a", byteArrayOf(0x88.toByte())).absolutePath,
            mimeType = "",
        )
        assertTrue(AttachmentMedia.isImage(oldImage))
        assertEquals(1, AttachmentMedia.imageDataUrls(oldImage).size)
        assertFalse(AttachmentMedia.isImage(oldAudio))
        assertTrue(AttachmentMedia.imageDataUrls(oldAudio).isEmpty())
    }
}
