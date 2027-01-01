package com.rabbitc.hanbao.core.user

import android.content.Context

/**
 * 我的资料：头像文件路径、昵称、性别。
 *
 * 为什么不进数据库：这三样描述的是**用户本人**，不属于某段关系、某个角色，
 * 也不该跟着备份/分享到处走（分享角色时不能把我叫什么也发出去）。
 *
 * 存在 `local_ui` 这一组偏好里（[com.rabbitc.hanbao.ui.avatar.UserAvatarStore] 用的同一组）。
 *
 * 昵称是**全局**的：所有角色都这么叫我。真要做每个角色一个专属称呼，
 * 那属于关系档案（`RelationProfile`）而不是这里。
 */
object UserPrefs {

    // ---- 偏好键与长度限制 ----
    /** 和 [com.rabbitc.hanbao.ui.avatar.UserAvatarStore] 共用一个 prefs 文件。 */
    const val PREFS = "local_ui"

    const val KEY_NICKNAME = "user_nickname"
    const val KEY_GENDER = "user_gender"

    /** 聊天设置页是否展示 Ta 的心情卡；默认关闭，由用户主动打开。 */
    const val KEY_SHOW_CHAT_MOOD = "show_chat_mood"

    /**
     * 称呼最多 12 个字。
     *
     * 这个值要进 prompt，而 prompt 是按 token 花钱的：叫 Ta 宝宝是设定，
     * 叫 Ta 亲爱的老婆大人我的小公主就变成让模型念句子了。
     */
    const val NICKNAME_MAX = 12

    // ---- 初始化与读写 ----
    /**
     * 后台任务（Worker）没有 Context，走这个全局实例。
     */
    private var app: Context? = null

    // 只保存 applicationContext，避免后台 Worker 间接持有 Activity。
    /**
     * 初始化。
     * @param context 上下文
     */
    fun init(context: Context) {
        app = context.applicationContext
    }

    /** 当前称呼；没设过（或 JVM 单测里没初始化）时是空串，调用方按没设处理。 */
    fun nickname(context: Context? = app): String =
        context?.let { prefs(it).getString(KEY_NICKNAME, "").orEmpty() }.orEmpty()

    /** 写称呼。空串 = 恢复默认（角色就叫你）。 */
    fun setNickname(context: Context, value: String) {
        prefs(context).edit().putString(KEY_NICKNAME, sanitize(value)).apply()
    }

    /** 当前性别（[com.rabbitc.hanbao.ui.avatar.Gender] 的 name）；没设过是空串。 */
    fun gender(context: Context?): String =
        context?.let { prefs(it).getString(KEY_GENDER, "").orEmpty() }.orEmpty()

    /**
     * 聊天设置页是否显示 Ta 的心情卡。
     *
     * 只是本机界面显示偏好，默认 false：用户主动打开开关才渲染心情档位与曲线，
     * 且打开时会先弹确认框；无论开关状态如何，情绪系统本身照常运行，
     * 不影响 prompt 里的 `mood_volatile.tmpl`。
     */
    fun showChatMood(context: Context? = app): Boolean =
        context?.let { prefs(it).getBoolean(KEY_SHOW_CHAT_MOOD, false) } ?: false

    /** 写聊天设置显示 Ta 的心情开关。 */
    fun setShowChatMood(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_SHOW_CHAT_MOOD, value).apply()
    }

    // ---- 称呼归一化 ----
    /**
     * 去掉首尾空白、把中间的换行和连续空格压成一个空格。
     *
     * 用户在输入框里敲回车/连打空格很常见，这些字符进 prompt 会变成模型模仿的对象
     * （回复里冒出莫名其妙的换行）。
     */
    fun sanitize(value: String): String =
        value.replace(Regex("[\\s\\u3000]+"), " ").trim().take(NICKNAME_MAX)

    // ---- 偏好实例 ----
    // 始终从 applicationContext 取 SharedPreferences，调用方传 Activity 也不会泄漏界面。
    /**
     * 读取偏好设置。
     * @param context 上下文
     */
    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
