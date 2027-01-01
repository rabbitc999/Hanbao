package com.rabbitc.hanbao.ui.chat

import android.view.View
import androidx.core.view.isVisible
import com.rabbitc.hanbao.core.forward.ForwardSnapshot
import com.rabbitc.hanbao.databinding.ViewForwardChatCardBinding

/**
 * 把转发快照画进聊天气泡里的卡片。
 *
 * 只负责转发卡片的文字和点击；气泡左右 / 多选勾选由 adapter 管。
 */
object ForwardCardBinder {
    // ---- 卡片绑定 ----
    // 多选态下点击与长按均切换选中，非多选态长按吞掉事件以免触发气泡长按菜单。
    /**
     * 把数据绑定到视图或控件。
     *
     * @param card card
     * @param snapshot snapshot
     * @param onClick onClick
     * @param selectable selectable
     * @param onToggleSelect onToggleSelect
     */
    fun bind(
        card: ViewForwardChatCardBinding,
        snapshot: ForwardSnapshot,
        onClick: () -> Unit,
        selectable: Boolean,
        onToggleSelect: () -> Unit,
    ) {
        card.root.isVisible = true
        card.forwardTitle.text = snapshot.title
        card.forwardPreview.text = snapshot.previewLines().joinToString("\n")
        card.forwardCount.text = "查看 ${snapshot.items.size} 条转发消息"
        card.root.setOnClickListener {
            if (selectable) onToggleSelect() else onClick()
        }
        card.root.setOnLongClickListener {
            if (selectable) onToggleSelect()
            true
        }
    }

    // ---- 复用清理 ----
    // 回收到缓存前清掉监听，避免旧回调在其它消息上误触发。
    /**
     * 隐藏界面。
     *
     * @param card card
     */
    fun hide(card: ViewForwardChatCardBinding) {
        card.root.isVisible = false
        card.root.setOnClickListener(null)
        card.root.setOnLongClickListener(null)
    }
}
