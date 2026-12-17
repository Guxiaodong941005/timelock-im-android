package com.timelock.im.uikit.provider

import android.content.Context
import com.timelock.im.sdk.model.TLIMMessage
import com.timelock.im.sdk.model.TLIMUserInfo

/**
 * 好友关系枚举（与 iOS `TLChatFirendDeleteType` 对应）。
 */
enum class TLIMFriendRelation {
    /** 已是好友（隐藏加好友横幅） */
    FRIEND,
    /** 非好友 / 陌生人 */
    STRANGER,
    /** 主动删除对方 */
    DELETED_BY_ME,
    /** 被对方删除 */
    DELETED_BY_PEER
}

/**
 * 计划卡片详情摘要（供发送与点击卡片交互使用）。
 */
data class TLIMPlanCardInfo(
    val planId: String,
    val title: String,
    val planType: String,
    val statusDesc: String,
    val shareCode: String
)

/**
 * 用户资料提供者（对标环信 EaseUserProfileProvider）。
 * 若宿主不自定义，UIKit 默认使用 `TLIMClient.getInstance().userInfoManager()`。
 */
interface TLIMUserProvider {
    fun getUserInfo(userId: String): TLIMUserInfo?
    fun fetchUserInfos(userIds: Collection<String>)
}

/**
 * 好友关系与分组提供者（对齐 iOS `TLChatManager` 好友分组、加好友、删好友、拉黑）。
 */
interface TLIMFriendProvider {
    fun fetchFriendIds(forceRefresh: Boolean, callback: (friendIds: Set<String>) -> Unit)
    fun checkFriendRelation(peerUserId: String, callback: (success: Boolean, relation: TLIMFriendRelation) -> Unit)
    fun sendFriendApply(peerUserId: String, callback: (success: Boolean, message: String?) -> Unit)
    fun deleteFriend(peerUserId: String, callback: (success: Boolean, message: String?) -> Unit) {}
    fun addToBlacklist(peerUserId: String, callback: (success: Boolean, message: String?) -> Unit) {}
}

/**
 * 锁计划卡片查询与点击跳转提供者。
 */
interface TLIMPlanCardProvider {
    fun fetchPlanByShareCode(shareCode: String, callback: (success: Boolean, info: TLIMPlanCardInfo?, errorMsg: String?) -> Unit)
    fun openPlanDetail(context: Context, message: TLIMMessage)
}

/**
 * 聊天页扩展业务事件回调（点击头像/查看主页/投诉等由宿主接管）。
 */
interface TLIMChatEventListener {
    fun onAvatarClick(context: Context, userId: String) {}
    fun onViewUserProfile(context: Context, userId: String) {}
    fun onReportUser(context: Context, userId: String) {}
    fun onConversationDeletedOrBlocked(peerUserId: String) {}
}
