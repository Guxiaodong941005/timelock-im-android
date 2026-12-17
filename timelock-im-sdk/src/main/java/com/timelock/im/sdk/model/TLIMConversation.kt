package com.timelock.im.sdk.model

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 自研 IM 会话数据模型（对标环信 EMConversation，并与 iOS TLIMConversationModel 1:1 对齐）。
 */
data class TLIMConversation(
    var conversationId: String = "",
    var conversationType: TLIMConversationType = TLIMConversationType.SINGLE,
    var peerUserId: String = "",
    var peerUserName: String = "",
    var peerUserAvatar: String = "",
    var lastMsgContent: String = "",
    var lastMsgTime: Long = 0L,
    var unreadCount: Int = 0,
    var isPinned: Boolean = false,
    var isMuted: Boolean = false,
    var draftText: String? = null,
    var peerReadSeq: Long = 0L
) {
    /** 兼容 iOS 历史字段 isTop（与 isPinned 同步） */
    var isTop: Boolean
        get() = isPinned
        set(value) {
            isPinned = value
        }

    fun isSystemConversation(): Boolean {
        return isSystemConversationId(conversationId) || isSystemConversationId(peerUserId)
    }

    fun formattedTimeString(): String {
        if (lastMsgTime <= 0L) return ""
        val date = Date(lastMsgTime)
        val msgCal = Calendar.getInstance().apply { time = date }
        val nowCal = Calendar.getInstance()

        val sameYear = msgCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR)
        val sameDay = sameYear && msgCal.get(Calendar.DAY_OF_YEAR) == nowCal.get(Calendar.DAY_OF_YEAR)
        if (sameDay) {
            return SimpleDateFormat("HH:mm", Locale.CHINA).format(date)
        }

        val yesterdayCal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        val isYesterday = msgCal.get(Calendar.YEAR) == yesterdayCal.get(Calendar.YEAR) &&
            msgCal.get(Calendar.DAY_OF_YEAR) == yesterdayCal.get(Calendar.DAY_OF_YEAR)
        if (isYesterday) {
            return "昨天"
        }

        val pattern = if (sameYear) "MM-dd" else "yyyy-MM-dd"
        return SimpleDateFormat(pattern, Locale.CHINA).format(date)
    }

    fun displaySummaryString(): String {
        val draft = draftText
        if (!draft.isNullOrEmpty()) {
            return "[草稿] $draft"
        }
        if (lastMsgContent.isNotEmpty()) {
            return lastMsgContent
        }
        return if (lastMsgTime > 0L) "[消息]" else "暂无消息"
    }

    companion object {
        @JvmStatic
        fun isSystemConversationId(conversationId: String?): Boolean {
            if (conversationId.isNullOrEmpty()) return false
            val lower = conversationId.lowercase(Locale.ROOT)
            return lower == "system" || lower == "pbcustomer" || lower == "pbcustomertest"
        }
    }
}
