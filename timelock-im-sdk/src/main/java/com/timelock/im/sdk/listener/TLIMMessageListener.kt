package com.timelock.im.sdk.listener

import com.timelock.im.sdk.model.TLIMMessage
import com.timelock.im.sdk.model.TLIMMessageStatus

/**
 * 消息事件监听（对标环信 EMMessageListener）。
 */
interface TLIMMessageListener {
    /** 收到新消息或离线同步消息 */
    fun onMessageReceived(messages: List<TLIMMessage>) {}

    /** 单条消息发送状态或内容更新（含 ACK 确认、失败、撤回） */
    fun onMessageStatusChanged(message: TLIMMessage, status: TLIMMessageStatus) {}

    /** 消息被撤回 */
    fun onMessageRecalled(messages: List<TLIMMessage>) {}

    /** 单聊对端已读回执通知（对端已读至 readSeq） */
    fun onConversationRead(conversationId: String, readSeq: Long) {}
}
