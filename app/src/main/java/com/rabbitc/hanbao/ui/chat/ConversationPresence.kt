package com.rabbitc.hanbao.ui.chat

/**
 * 当前用户正在看的会话。
 *
 * 只用来决定这条新消息要不要算未读 / 要不要发通知，不落库。
 * 聊天页 onResume 置位、onPause 清空；后台 Worker 和 ChatViewModel 都读它。
 */
object ConversationPresence {

    // 聊天页与后台 Worker 分属不同线程，volatile 保证可见性；0 表示当前无单聊在前台。
    @Volatile
    private var singleCompanionId: Long = 0L

    /**
     * 进入Single。
     *
     * @param companionId 角色标识
     */
    fun enterSingle(companionId: Long) {
        singleCompanionId = companionId
    }

    /**
     * 清空状态或数据。
     */
    fun clear() {
        singleCompanionId = 0L
    }

    /**
     * 是否为ShowingSingle。
     *
     * @param companionId 角色标识
     * @return Boolean 类型结果
     */
    fun isShowingSingle(companionId: Long): Boolean =
        singleCompanionId != 0L && singleCompanionId == companionId
}
