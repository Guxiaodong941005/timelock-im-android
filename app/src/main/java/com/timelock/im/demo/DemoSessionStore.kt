package com.timelock.im.demo

import android.content.Context
import android.content.SharedPreferences
import com.timelock.im.sdk.TLIMClient
import com.timelock.im.sdk.TLIMOptions
import com.timelock.im.sdk.model.TLIMMessage
import com.timelock.im.sdk.model.TLIMMessageDirection
import com.timelock.im.sdk.model.TLIMMessageStatus
import com.timelock.im.sdk.model.TLIMMessageType
import com.timelock.im.sdk.model.TLIMUserInfo

/**
 * Demo 登录态与环境配置持久化，同时提供「离线 UI 演示模式」的全场景示例数据灌入。
 */
object DemoSessionStore {

    // 使用独立的库、资料和媒体目录，旧版离线会话也不再打开真实账号 10086 的存储。
    const val OFFLINE_USER_ID = "TimeLockOfflineDemo"

    private const val PREFS = "tlim_demo_prefs"
    private const val KEY_BASE_URL = "base_url"
    private const val KEY_CUSTOM_WS = "custom_ws"
    private const val KEY_USER_ID = "user_id"
    private const val KEY_TOKEN = "token"
    private const val KEY_NICKNAME = "nickname"
    private const val KEY_OFFLINE_MOCK = "offline_mock"

    private fun prefs(context: Context): SharedPreferences {
        return context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    }

    fun getBaseUrl(context: Context): String {
        return prefs(context).getString(KEY_BASE_URL, TLIMOptions.DEFAULT_DEV_BASE_URL)
            ?: TLIMOptions.DEFAULT_DEV_BASE_URL
    }

    fun getCustomWsUrl(context: Context): String {
        return prefs(context).getString(KEY_CUSTOM_WS, "").orEmpty()
    }

    fun getUserId(context: Context): String = prefs(context).getString(KEY_USER_ID, "").orEmpty()
    fun getToken(context: Context): String = prefs(context).getString(KEY_TOKEN, "").orEmpty()
    fun getNickname(context: Context): String = prefs(context).getString(KEY_NICKNAME, "").orEmpty()
    fun isOfflineMockMode(context: Context): Boolean = prefs(context).getBoolean(KEY_OFFLINE_MOCK, false)

    fun saveSession(
        context: Context,
        baseUrl: String,
        customWsUrl: String,
        userId: String,
        token: String,
        nickname: String,
        offlineMock: Boolean
    ) {
        prefs(context).edit()
            .putString(KEY_BASE_URL, baseUrl)
            .putString(KEY_CUSTOM_WS, customWsUrl)
            .putString(KEY_USER_ID, userId)
            .putString(KEY_TOKEN, token)
            .putString(KEY_NICKNAME, nickname)
            .putBoolean(KEY_OFFLINE_MOCK, offlineMock)
            .apply()
    }

    fun clearSession(context: Context) {
        MessageNotifications.clear(context)
        prefs(context).edit()
            .remove(KEY_USER_ID)
            .remove(KEY_TOKEN)
            .remove(KEY_NICKNAME)
            .putBoolean(KEY_OFFLINE_MOCK, false)
            .apply()
    }

    fun buildOptions(
        context: Context,
        baseUrl: String = getBaseUrl(context),
        customWsUrl: String = getCustomWsUrl(context)
    ): TLIMOptions {
        return TLIMOptions(
            baseUrl = baseUrl,
            customWsUrl = customWsUrl.ifEmpty { null },
            // Demo 尚未接入厂商推送，进程可运行时继续通过 WebSocket 收消息。
            disconnectInBackground = false,
            enableSelfIM = true,
            enableDebugLog = true
        )
    }

    /**
     * 离线 UI 演示模式内置好友 ID 集合（便于直观验证主列表好友 + 顶部陌生人聚合入口 + 系统通知置顶）。
     */
    val DEMO_FRIEND_IDS = setOf("20001", "20002")

    fun seedDemoConversationsIfEmpty() {
        val client = TLIMClient.getInstance()
        val myUid = client.currentUser ?: return
        val cm = client.chatManager()
        val um = client.userInfoManager()

        // 注入示例用户资料（含超级 VIP、普通 VIP、星标好友、陌生人）
        um.putUserInfo(TLIMUserInfo(userId = myUid, nickname = "我 (Demo)"))
        um.putUserInfo(
            TLIMUserInfo(
                userId = "20001",
                nickname = "林晓晴",
                vipType = TLIMUserInfo.VIP_SUPER,
                isStarFriend = true
            )
        )
        um.putUserInfo(
            TLIMUserInfo(
                userId = "20002",
                nickname = "陈墨",
                vipType = TLIMUserInfo.VIP_NORMAL,
                isStarFriend = false
            )
        )
        um.putUserInfo(
            TLIMUserInfo(
                userId = "30001",
                nickname = "漂流信陌生人",
                vipType = TLIMUserInfo.VIP_NONE,
                isStarFriend = false
            )
        )

        if (cm.getAllConversations().isNotEmpty()) return

        val now = System.currentTimeMillis()

        // 1. 系统通知会话
        cm.insertLocalMessage(
            TLIMMessage(
                msgId = "demo_sys_1",
                clientMsgId = "demo_sys_1",
                conversationId = "SYSTEM",
                senderId = "SYSTEM",
                senderName = "系统通知",
                receiverId = myUid,
                msgType = TLIMMessageType.SYSTEM,
                content = "欢迎体验 TimeLock 自研 IM Android SDK 与最新 iOS 同款 UI！",
                status = TLIMMessageStatus.SUCCESS,
                direction = TLIMMessageDirection.RECEIVE,
                isRead = false,
                timestamp = now - 300_000L,
                serverSeq = 1L
            ),
            notify = false
        )

        // 2. 超级 VIP 星标好友会话（涵盖文本、Emoji、计划卡片、语音、撤回、已读状态）
        cm.insertLocalMessage(
            TLIMMessage(
                msgId = "demo_m1",
                clientMsgId = "demo_m1",
                conversationId = "20001",
                senderId = "20001",
                senderName = "林晓晴",
                receiverId = myUid,
                msgType = TLIMMessageType.TEXT,
                content = "嗨！新版 Android 聊天界面的天蓝气泡和圆角和 iOS 一模一样呀 [):]",
                status = TLIMMessageStatus.SUCCESS,
                direction = TLIMMessageDirection.RECEIVE,
                isRead = true,
                timestamp = now - 240_000L,
                serverSeq = 10L
            ),
            notify = false
        )
        cm.insertLocalMessage(
            TLIMMessage(
                msgId = "demo_m2",
                clientMsgId = "demo_m2",
                conversationId = "20001",
                senderId = myUid,
                senderName = "我",
                receiverId = "20001",
                msgType = TLIMMessageType.TEXT,
                content = "是的，协议层和数据库层也完全复刻了 iOS 自研 IM，支持双端实时互通 👍",
                status = TLIMMessageStatus.SUCCESS,
                direction = TLIMMessageDirection.SEND,
                isRead = true,
                timestamp = now - 180_000L,
                serverSeq = 11L
            ),
            notify = false
        )
        cm.insertLocalMessage(
            TLIMMessage(
                msgId = "demo_m3",
                clientMsgId = "demo_m3",
                conversationId = "20001",
                senderId = "20001",
                senderName = "林晓晴",
                receiverId = myUid,
                msgType = TLIMMessageType.PLAN_CARD,
                content = "[计划任务] 每日自律打卡计划",
                planId = "PLAN_8801",
                planTitle = "每日自律打卡计划",
                planType = "时间计划",
                planStatusDesc = "进行中 · 剩余 12 小时",
                ext = mutableMapOf("shareCode" to "DEMO2026"),
                status = TLIMMessageStatus.SUCCESS,
                direction = TLIMMessageDirection.RECEIVE,
                isRead = false,
                timestamp = now - 110_000L,
                serverSeq = 12L
            ),
            notify = false
        )
        cm.insertLocalMessage(
            TLIMMessage(
                msgId = "demo_m4",
                clientMsgId = "demo_m4",
                conversationId = "20001",
                senderId = "20001",
                senderName = "林晓晴",
                receiverId = myUid,
                msgType = TLIMMessageType.VOICE,
                content = "[语音] 8\"",
                mediaDuration = 8,
                status = TLIMMessageStatus.SUCCESS,
                direction = TLIMMessageDirection.RECEIVE,
                isRead = false,
                isVoiceListened = false,
                timestamp = now - 45_000L,
                serverSeq = 13L
            ),
            notify = false
        )
        cm.insertLocalMessage(
            TLIMMessage(
                msgId = "demo_m5",
                clientMsgId = "demo_m5",
                conversationId = "20001",
                senderId = myUid,
                senderName = "我",
                receiverId = "20001",
                msgType = TLIMMessageType.REVOKED,
                content = "你撤回了一条消息",
                status = TLIMMessageStatus.SUCCESS,
                direction = TLIMMessageDirection.SEND,
                isRead = true,
                timestamp = now - 30_000L,
                serverSeq = 14L
            ),
            notify = false
        )
        // 置顶并设置对方已读水位，便于看到「已读」角标
        cm.pinConversation("20001", true)
        cm.updatePeerReadSeqLocally("20001", 11L)

        // 3. 普通 VIP 好友会话 + 草稿展示
        cm.insertLocalMessage(
            TLIMMessage(
                msgId = "demo_m6",
                clientMsgId = "demo_m6",
                conversationId = "20002",
                senderId = "20002",
                senderName = "陈墨",
                receiverId = myUid,
                msgType = TLIMMessageType.TEXT,
                content = "今晚记得一起联调 WebSocket 断线重连和离线同步哦",
                status = TLIMMessageStatus.SUCCESS,
                direction = TLIMMessageDirection.RECEIVE,
                isRead = true,
                timestamp = now - 3_600_000L,
                serverSeq = 20L
            ),
            notify = false
        )
        cm.saveDraft("20002", "好的，马上打开测试服", "陈墨", "")

        // 4. 陌生人消息会话（归入顶部「陌生人消息」入口）
        cm.insertLocalMessage(
            TLIMMessage(
                msgId = "demo_s1",
                clientMsgId = "demo_s1",
                conversationId = "30001",
                senderId = "30001",
                senderName = "漂流信陌生人",
                receiverId = myUid,
                msgType = TLIMMessageType.TEXT,
                content = "你好，收到你的漂流信，可以加个好友吗？",
                status = TLIMMessageStatus.SUCCESS,
                direction = TLIMMessageDirection.RECEIVE,
                isRead = false,
                timestamp = now - 15_000L,
                serverSeq = 30L
            ),
            notify = true
        )
    }
}
