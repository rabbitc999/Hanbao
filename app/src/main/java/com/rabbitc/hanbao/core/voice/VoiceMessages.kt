package com.rabbitc.hanbao.core.voice

import android.speech.SpeechRecognizer
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

/**
 * 语音消息的文件命名、时长反解与手势方向口径。
 *
 * 语音音频落在应用私有目录 `filesDir/voice/`，文件名带上录制毫秒时长：
 * `voice_<durationMs>_<uuid>.m4a`。时长不新开数据库列，附件表沿用既有 schema，
 * 从文件名反解即可；备份 / 导出仍按附件里的 localPath 搬运原音频。
 *
 * 按住说话的左右滑判定集中在这里，改方向只动 [classifySlide] 一处。
 */
object VoiceMessages {

    // ---- 文件与 MIME 口径 ----
    /** 语音附件在 filesDir 下的子目录。 */
    const val DIR = "voice"

    /** 语音附件的 MIME；AAC 封装在 MP4 容器里，Android 系统播放器可直接播。 */
    const val MIME = "audio/mp4"

    /** 单条语音上限，避免误按住不放产生超大文件。 */
    const val MAX_DURATION_MS = 60_000L

    private const val PREFIX = "voice_"
    private val NAME_RE = Regex("^voice_(\\d+)_[A-Za-z0-9-]+\\.(m4a|mp4|aac)$")

    /**
     * 生成语音文件名。
     *
     * @param durationMs 录制时长（毫秒）；录制前先写 0，录完再按真实时长重命名。
     * @param uuid 唯一串，避免同一毫秒连续录制撞名。
     */
    fun fileName(durationMs: Long, uuid: String = UUID.randomUUID().toString()): String =
        "${PREFIX}${durationMs.coerceAtLeast(0)}_$uuid.m4a"

    /** 路径是否为语音附件：靠文件名约定识别，不依赖数据库增删列。 */
    fun isVoicePath(path: String): Boolean = NAME_RE.matches(File(path).name)

    /** 从文件名反解语音时长（毫秒）；不是语音文件或名字不合法时返回 0。 */
    fun durationMsOf(path: String): Long =
        NAME_RE.find(File(path).name)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L

    /**
     * 气泡上的时长文案：不足半秒也按 1 秒显示，四舍五入到整秒。
     *
     * @param durationMs 时长毫秒
     */
    fun formatDuration(durationMs: Long): String {
        val seconds = ((durationMs.coerceAtLeast(0) + 500) / 1000).coerceAtLeast(1)
        return "${seconds}\""
    }

    // ---- 按住说话的滑动意图 ----
    /** 按住说话松手时的三种去向。 */
    enum class SlideIntent {
        /** 原地松手：发送语音消息。 */
        SEND,
        /** 滑到取消区：丢掉本次录音。 */
        CANCEL,
        /** 滑到转文字区：识别文字回填输入框，不发送语音。 */
        TO_TEXT,
    }

    /**
     * 按位移判定滑动意图。
     *
     * 横向位移必须同时超过阈值且大于纵向位移，避免轻微手抖误触；
     * 方向按用户口径：右滑取消，左滑转文字到输入框。
     *
     * @param dx 当前触点相对按下点的水平位移（px）
     * @param dy 当前触点相对按下点的垂直位移（px）
     * @param thresholdPx 触发滑动的阈值（px）
     */
    fun classifySlide(dx: Int, dy: Int, thresholdPx: Int): SlideIntent = when {
        abs(dx) < thresholdPx || abs(dx) < abs(dy) -> SlideIntent.SEND
        dx > 0 -> SlideIntent.CANCEL
        else -> SlideIntent.TO_TEXT
    }

    /**
     * 把系统识别的错误码分成给用户看的一句话。
     *
     * 只用于提示，不把错误码或技术词直接摆到聊天页。
     *
     * @param error [android.speech.SpeechRecognizer] 错误码
     */
    fun describeRecognizeError(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
        SpeechRecognizer.ERROR_NETWORK,
        SpeechRecognizer.ERROR_SERVER,
        -> "网络不稳定，语音转文字暂时不可用"

        SpeechRecognizer.ERROR_AUDIO -> "没听到声音，或麦克风被其他应用占用"
        SpeechRecognizer.ERROR_CLIENT -> "语音识别启动失败，请稍后重试"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
        SpeechRecognizer.ERROR_NO_MATCH,
        -> "没有听清，再试一次"

        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "语音识别正忙，请稍后再按住说话"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "没有录音权限，无法语音输入"
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "说得太频繁了，歇一下再试"
        else -> "语音识别失败，请稍后重试"
    }

    /** 语音转写文本：不换行、不并字，只把不间断空白归一并折叠连续空格后再去掉首尾。 */
    fun cleanTranscript(raw: String): String =
        raw.replace('\u00A0', ' ')
            .replace(Regex("[ \\t]{2,}"), " ")
            .trim()

    // ---- 发给 AI 的语音标记 ----
    /** 语音消息发给 AI 时的前缀：说明这段文字是语音转写，不是用户打字。 */
    const val PROMPT_TAG = "[语音]"

    /**
     * 语音消息发给 AI 的正文：在转写文字前加 [PROMPT_TAG]。
     *
     * 只作用于传给模型的上下文副本，落库正文与聊天气泡保持纯转写文字；
     * 已经带前缀时不再重复添加。
     *
     * @param content 消息正文（语音转写文本）
     * @param isVoice 该消息是否带语音附件
     */
    fun forPrompt(content: String, isVoice: Boolean): String =
        if (!isVoice || content.startsWith(PROMPT_TAG)) content else PROMPT_TAG + content

    /** 小写语言标签，用于识别意图；跟随系统语言，中文环境走 zh-CN。 */
    fun languageTag(locale: Locale = Locale.getDefault()): String = locale.toLanguageTag()
}
