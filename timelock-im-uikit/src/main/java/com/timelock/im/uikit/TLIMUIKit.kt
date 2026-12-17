package com.timelock.im.uikit

import android.content.Context
import android.widget.Toast
import com.timelock.im.sdk.TLIMClient
import com.timelock.im.sdk.TLIMOptions
import com.timelock.im.sdk.model.TLIMMessage
import com.timelock.im.sdk.model.TLIMUserInfo
import com.timelock.im.uikit.chat.TLIMChatActivity
import com.timelock.im.uikit.conversation.TLIMTempConversationListActivity
import com.timelock.im.uikit.provider.TLIMChatEventListener
import com.timelock.im.uikit.provider.TLIMFriendProvider
import com.timelock.im.uikit.provider.TLIMFriendRelation
import com.timelock.im.uikit.provider.TLIMPlanCardInfo
import com.timelock.im.uikit.provider.TLIMPlanCardProvider
import com.timelock.im.uikit.provider.TLIMUserProvider
import org.json.JSONArray
import org.json.JSONObject

/**
 * TimeLock IM UIKit 全局门面（对标环信官方 Android `EaseIM` / `ChatUIKitClient`）。
 *
 * 开箱即用：调用 `TLIMUIKit.init(context, options)` 即可同时初始化底层 SDK 与 UIKit 默认业务桥接。
 */
object TLIMUIKit {

    @Volatile
    private var appContext: Context? = null

    @Volatile
    var userProvider: TLIMUserProvider = DefaultUserProvider()

    @Volatile
    var friendProvider: TLIMFriendProvider = DefaultFriendProvider()

    @Volatile
    var planCardProvider: TLIMPlanCardProvider = DefaultPlanCardProvider()

    @Volatile
    var chatEventListener: TLIMChatEventListener? = null

    /** 是否在主会话列表顶部展示“陌生人消息”聚合入口（对齐 iOS TLIMConversationListViewController） */
    @Volatile
    var showStrangerEntryInConversationList: Boolean = true

    @JvmStatic
    @JvmOverloads
    fun init(context: Context, options: TLIMOptions = TLIMOptions()) {
        appContext = context.applicationContext
        TLIMClient.getInstance().init(context.applicationContext, options)
    }

    @JvmStatic
    @JvmOverloads
    fun startSingleChat(
        context: Context,
        peerUserId: String,
        peerUserName: String? = null,
        peerUserAvatar: String? = null
    ) {
        TLIMChatActivity.actionStart(context, peerUserId, peerUserName, peerUserAvatar)
    }

    @JvmStatic
    fun startStrangerConversationList(context: Context) {
        TLIMTempConversationListActivity.actionStart(context)
    }

    private class DefaultUserProvider : TLIMUserProvider {
        override fun getUserInfo(userId: String): TLIMUserInfo? {
            if (!TLIMClient.getInstance().isSdkInited) return null
            return TLIMClient.getInstance().userInfoManager().getUserInfo(userId)
        }

        override fun fetchUserInfos(userIds: Collection<String>) {
            if (!TLIMClient.getInstance().isSdkInited) return
            TLIMClient.getInstance().userInfoManager().fetchUserInfosFromServer(userIds)
        }
    }

    private class DefaultFriendProvider : TLIMFriendProvider {
        private var cachedUserId: String? = null
        private var cachedFriendIds: Set<String> = emptySet()
        private var cachedAtMs: Long = 0L

        override fun fetchFriendIds(forceRefresh: Boolean, callback: (Set<String>) -> Unit) {
            val client = TLIMClient.getInstance()
            val uid = client.currentUser
            if (!client.isSdkInited || uid.isNullOrEmpty()) {
                callback(emptySet())
                return
            }
            val now = System.currentTimeMillis()
            if (!forceRefresh && cachedUserId == uid && cachedAtMs > 0L && (now - cachedAtMs) < 30_000L) {
                callback(cachedFriendIds)
                return
            }
            client.restClient().postJson(
                pathOrUrl = "/server/friend-manage/friend-page",
                params = mapOf("userId" to uid)
            ) { success, _, data, _ ->
                if (success && data is JSONArray) {
                    val set = HashSet<String>()
                    for (i in 0 until data.length()) {
                        val obj = data.optJSONObject(i) ?: continue
                        val fid = obj.optString("userId")
                        val status = obj.optInt("status", 0)
                        if (fid.isNotEmpty() && status == 0) {
                            set.add(fid)
                        }
                    }
                    cachedUserId = uid
                    cachedFriendIds = set
                    cachedAtMs = System.currentTimeMillis()
                    callback(set)
                } else {
                    callback(if (cachedUserId == uid) cachedFriendIds else emptySet())
                }
            }
        }

        override fun checkFriendRelation(
            peerUserId: String,
            callback: (Boolean, TLIMFriendRelation) -> Unit
        ) {
            val client = TLIMClient.getInstance()
            if (!client.isSdkInited || peerUserId.isEmpty()) {
                callback(false, TLIMFriendRelation.STRANGER)
                return
            }
            client.restClient().postJson(
                pathOrUrl = "/server/friend-manage/friend-check",
                params = mapOf("checkUserId" to peerUserId)
            ) { success, _, data, _ ->
                val obj = data as? JSONObject
                if (!success || obj == null) {
                    callback(false, TLIMFriendRelation.STRANGER)
                    return@postJson
                }
                val relation = when (obj.optString("friendFlag")) {
                    "1" -> TLIMFriendRelation.FRIEND
                    "2" -> TLIMFriendRelation.DELETED_BY_PEER
                    "3" -> TLIMFriendRelation.DELETED_BY_ME
                    else -> TLIMFriendRelation.STRANGER
                }
                callback(true, relation)
            }
        }

        override fun sendFriendApply(
            peerUserId: String,
            callback: (Boolean, String?) -> Unit
        ) {
            val client = TLIMClient.getInstance()
            if (!client.isSdkInited || peerUserId.isEmpty()) {
                callback(false, "参数异常")
                return
            }
            client.restClient().postJson(
                pathOrUrl = "/server/friend-manage/friend-apply",
                params = mapOf("userId" to peerUserId)
            ) { success, _, _, msg ->
                callback(success, msg)
            }
        }

        override fun deleteFriend(peerUserId: String, callback: (Boolean, String?) -> Unit) {
            val client = TLIMClient.getInstance()
            val uid = client.currentUser.orEmpty()
            if (!client.isSdkInited || uid.isEmpty() || peerUserId.isEmpty()) {
                callback(false, "参数异常")
                return
            }
            client.restClient().postJson(
                pathOrUrl = "/server/friend-manage/move-friend",
                params = mapOf("userId" to uid, "friendUserId" to peerUserId)
            ) { success, _, _, msg ->
                if (success) cachedAtMs = 0L
                callback(success, msg)
            }
        }

        override fun addToBlacklist(peerUserId: String, callback: (Boolean, String?) -> Unit) {
            val client = TLIMClient.getInstance()
            val uid = client.currentUser.orEmpty()
            if (!client.isSdkInited || uid.isEmpty() || peerUserId.isEmpty()) {
                callback(false, "参数异常")
                return
            }
            client.restClient().postJson(
                pathOrUrl = "/server/black-user-manage/black-user",
                params = mapOf("userId" to uid, "blackUserId" to peerUserId)
            ) { success, _, _, msg ->
                if (success) cachedAtMs = 0L
                callback(success, msg)
            }
        }
    }

    private class DefaultPlanCardProvider : TLIMPlanCardProvider {
        override fun fetchPlanByShareCode(
            shareCode: String,
            callback: (Boolean, TLIMPlanCardInfo?, String?) -> Unit
        ) {
            val client = TLIMClient.getInstance()
            if (!client.isSdkInited) {
                callback(false, null, "SDK 未初始化")
                return
            }
            client.restClient().postJson(
                pathOrUrl = "/server/plan-manage/planInfo",
                params = mapOf("shareCode" to shareCode)
            ) { success, _, data, msg ->
                val obj = data as? JSONObject
                val planId = obj?.optString("planId").orEmpty()
                if (!success || planId.isEmpty()) {
                    callback(false, null, msg ?: "未找到计划，请检查分享码")
                    return@postJson
                }
                val isCard = obj?.optString("planType") == "1"
                val typeTitle = if (isCard) "卡牌计划" else "时间计划"
                callback(
                    true,
                    TLIMPlanCardInfo(
                        planId = planId,
                        title = typeTitle,
                        planType = typeTitle,
                        statusDesc = "点击查看计划",
                        shareCode = shareCode
                    ),
                    null
                )
            }
        }

        override fun openPlanDetail(context: Context, message: TLIMMessage) {
            val shareCode = message.getExtString("shareCode")
            val text = if (shareCode.isNullOrEmpty()) {
                "锁计划: ${message.planTitle ?: "暂无计划详情"}"
            } else {
                "锁计划: ${message.planTitle ?: ""} (分享码: $shareCode)"
            }
            Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        }
    }
}
