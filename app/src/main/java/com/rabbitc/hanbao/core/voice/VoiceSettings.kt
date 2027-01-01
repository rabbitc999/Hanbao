package com.rabbitc.hanbao.core.voice

import android.content.Context

/**
 * 语音播报总开关。TTS 默认关闭：用户不点聊天页的声音图标，AI 永远不会出声。
 *
 * 具体用哪一路合成由角色嘴巴（语音合成）决定：系统默认合成或角色选定的在线 AI 服务，
 * 这里只管出不出声，不管谁发声。
 */
object VoiceSettings {

    private const val PREFS = "voice"
    private const val KEY_TTS = "tts_enabled"
    private const val DEFAULT_TTS = false

    /**
     * 是否启用语音播报。
     * @param context 上下文
     */
    fun isTtsEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_TTS, DEFAULT_TTS)

    /**
     * 设置语音播报开关。
     * @param context 上下文
     * @param enabled 是否启用
     */
    fun setTtsEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_TTS, enabled).apply()
    }
}
