package com.rabbitc.hanbao.core.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 会话列表预览：纯附件消息正文为空时按附件兜底，不能让人误以为还没聊过。 */
class ChatListPreviewTest {

    @Test
    fun `正文非空时直接返回正文`() {
        assertEquals(
            "写好了，文档发你了",
            ChatListPreview.of("写好了，文档发你了", "text/plain", "/data/out/a.md"),
        )
    }

    @Test
    fun `正文为空但带图片附件时兜底为图片占位`() {
        assertEquals("[图片]", ChatListPreview.of("", "image/jpeg", "/data/img/a.jpg"))
        assertEquals("[图片]", ChatListPreview.of("   ", "", "/data/img/a.JPG"))
    }

    @Test
    fun `正文为空但带语音附件时兜底为语音占位`() {
        assertEquals("[语音]", ChatListPreview.of("", "audio/mp4", "/data/voice/a.m4a"))
    }

    @Test
    fun `正文为空但带文件附件时兜底为文件名`() {
        assertEquals(
            "[文件: 数字客服罗生门_形式化.md]",
            ChatListPreview.of("", "text/plain", "/data/files/out_1/数字客服罗生门_形式化.md"),
        )
        assertEquals("[文件]", ChatListPreview.of("", "application/pdf", "/data/files/out_1/"))
    }

    @Test
    fun `正文为空且没有附件时返回null`() {
        assertNull(ChatListPreview.of("", null, null))
        assertNull(ChatListPreview.of(null, "", ""))
    }
}
