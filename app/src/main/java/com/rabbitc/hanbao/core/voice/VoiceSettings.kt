package com.rabbitc.hanbao.core.voice

import android.content.Context

/**
 * 角色级语音播报开关。TTS 默认关闭：用户不点当前聊天页的声音图标，这个角色永远不会出声。
 *
 * 为什么按角色存而不是全局：不同角色有各自的嘴巴（语音合成服务与音色），
 * 一个角色想听有声回复不应该让另一个角色也跟着出声。按 companionId 分键落 SharedPreferences，
 * 不碰数据库 schema，聊天页喇叭图标切换只影响当前角色。
 *
 * 具体用哪一路合成由角色嘴巴（语音合成）决定：系统默认合成或角色选定的在线 AI 服务，
 * 这里只管出不出声，不管谁发声。
 */
object VoiceSettings {

    // ---- 角色级开关读写 ----
    private const val PREFS = "voice"
    private const val KEY_TTS_PREFIX = "tts_enabled_"
    private const val DEFAULT_TTS = false

    /**
     * 某个角色是否启用语音播报；缺省关闭。
     * @param context 上下文
     * @param companionId 角色 id
     */
    fun isTtsEnabled(context: Context, companionId: Long): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean("$KEY_TTS_PREFIX$companionId", DEFAULT_TTS)

    /**
     * 设置某个角色的语音播报开关。
     * @param context 上下文
     * @param companionId 角色 id
     * @param enabled 是否启用
     */
    fun setTtsEnabled(context: Context, companionId: Long, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("$KEY_TTS_PREFIX$companionId", enabled).apply()
    }
}
