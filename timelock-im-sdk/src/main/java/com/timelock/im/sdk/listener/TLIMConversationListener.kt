package com.timelock.im.sdk.listener

/**
 * 会话与未读数监听（对标环信 EMConversationListener）。
 */
interface TLIMConversationListener {
    /** 会话列表有变化（新消息、置顶、删除、已读、草稿等） */
    fun onConversationUpdate() {}

    /** 全局总未读数变化 */
    fun onUnreadCountChanged(totalUnread: Int) {}
}
