package com.rabbitc.hanbao.core.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/**
 * 语音消息文件名、时长、滑动意图与错误提示的纯逻辑测试。
 *
 * 这些规则不依赖 Android 运行时，都是聊天页与附件落库共同遵守的口径。
 */
class VoiceMessagesTest {

    // ---- 文件名与时长 ----
    @Test
    fun fileNameAndIsVoicePath() {
        val name = VoiceMessages.fileName(3_200L, "abc-123")
        assertEquals("voice_3200_abc-123.m4a", name)
        assertTrue(VoiceMessages.isVoicePath("/data/user/0/app/files/voice/$name"))
        assertFalse(VoiceMessages.isVoicePath("/data/user/0/app/files/voice/img_123.jpg"))
        assertFalse(VoiceMessages.isVoicePath("/data/user/0/app/files/voice/note.txt"))
    }

    @Test
    fun durationMsOfParsesValidAndRejectsInvalid() {
        assertEquals(3_200L, VoiceMessages.durationMsOf("/voice/voice_3200_abc-123.m4a"))
        assertEquals(0L, VoiceMessages.durationMsOf("/voice/voice_0_abc.m4a"))
        assertEquals(0L, VoiceMessages.durationMsOf("/voice/img_3200_abc.jpg"))
        assertEquals(0L, VoiceMessages.durationMsOf("/voice/voice_abc_123.m4a"))
    }

    @Test
    fun formatDurationRoundsToSeconds() {
        assertEquals("1\"", VoiceMessages.formatDuration(0L))
        assertEquals("1\"", VoiceMessages.formatDuration(499L))
        assertEquals("2\"", VoiceMessages.formatDuration(1_500L))
        assertEquals("60\"", VoiceMessages.formatDuration(59_900L))
    }

    // ---- 滑动意图 ----
    @Test
    fun classifySlideSendInsideThreshold() {
        assertEquals(
            VoiceMessages.SlideIntent.SEND,
            VoiceMessages.classifySlide(40, 10, 72),
        )
    }

    @Test
    fun classifySlideSendWhenVerticalDominates() {
        assertEquals(
            VoiceMessages.SlideIntent.SEND,
            VoiceMessages.classifySlide(90, 140, 72),
        )
    }

    @Test
    fun classifySlideCancelToRight() {
        assertEquals(
            VoiceMessages.SlideIntent.CANCEL,
            VoiceMessages.classifySlide(120, 20, 72),
        )
    }

    @Test
    fun classifySlideToTextToLeft() {
        assertEquals(
            VoiceMessages.SlideIntent.TO_TEXT,
            VoiceMessages.classifySlide(-120, 20, 72),
        )
    }

    // ---- 错误提示与文本清洗 ----
    @Test
    fun describeRecognizeErrorMapsCommonCodes() {
        assertEquals("没有听清，再试一次", VoiceMessages.describeRecognizeError(6))
        assertEquals("没有听清，再试一次", VoiceMessages.describeRecognizeError(7))
        assertEquals("没听到声音，或麦克风被其他应用占用", VoiceMessages.describeRecognizeError(3))
        assertEquals("没有录音权限，无法语音输入", VoiceMessages.describeRecognizeError(9))
        assertEquals("语音识别失败，请稍后重试", VoiceMessages.describeRecognizeError(-1))
    }

    @Test
    fun cleanTranscriptTrimsAndCollapsesSpaces() {
        assertEquals("今天 天气不错", VoiceMessages.cleanTranscript("  今天\u00A0 天气不错  "))
        assertEquals("你 好", VoiceMessages.cleanTranscript("你  好"))
        assertEquals("", VoiceMessages.cleanTranscript("  "))
    }

    @Test
    fun languageTagFollowsLocale() {
        assertEquals("zh-CN", VoiceMessages.languageTag(Locale.SIMPLIFIED_CHINESE))
        assertEquals("en-US", VoiceMessages.languageTag(Locale.US))
    }

    @Test
    fun forPrompt只在语音消息前加语音前缀且不重复() {
        assertEquals("[语音]我憧憬跨国山和大海", VoiceMessages.forPrompt("我憧憬跨国山和大海", true))
        assertEquals("我憧憬跨国山和大海", VoiceMessages.forPrompt("我憧憬跨国山和大海", false))
        assertEquals("[语音]已经在", VoiceMessages.forPrompt("[语音]已经在", true))
    }
}
