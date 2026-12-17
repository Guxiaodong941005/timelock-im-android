package com.timelock.im.demo

import android.app.Application
import android.content.Context
import android.widget.Toast
import com.timelock.im.demo.ui.UserProfileActivity
import com.timelock.im.sdk.model.TLIMMessage
import com.timelock.im.uikit.TLIMUIKit
import com.timelock.im.uikit.provider.TLIMChatEventListener
import com.timelock.im.uikit.provider.TLIMFriendProvider
import com.timelock.im.uikit.provider.TLIMFriendRelation
import com.timelock.im.uikit.provider.TLIMPlanCardInfo
import com.timelock.im.uikit.provider.TLIMPlanCardProvider

/**
 * Demo Application：演示如何像环信 EaseIM 一样初始化 SDK 与 UIKit，并注入业务扩展 Provider。
 */
class DemoApplication : Application() {

    private val defaultFriendProvider by lazy { TLIMUIKit.friendProvider }
    private val defaultPlanCardProvider by lazy { TLIMUIKit.planCardProvider }

    override fun onCreate() {
        super.onCreate()
        val options = DemoSessionStore.buildOptions(this)
        TLIMUIKit.init(this, options)
        MessageNotifications(this).register()

        val originFriendProvider = defaultFriendProvider
        val originPlanProvider = defaultPlanCardProvider

        // 离线演示模式走本地好友/卡片桩；真实联调模式自动透传给 UIKit 默认服务端实现
        TLIMUIKit.friendProvider = object : TLIMFriendProvider {
            override fun fetchFriendIds(forceRefresh: Boolean, callback: (Set<String>) -> Unit) {
                if (DemoSessionStore.isOfflineMockMode(this@DemoApplication)) {
                    callback(DemoSessionStore.DEMO_FRIEND_IDS)
                } else {
                    originFriendProvider.fetchFriendIds(forceRefresh, callback)
                }
            }

            override fun checkFriendRelation(
                peerUserId: String,
                callback: (Boolean, TLIMFriendRelation) -> Unit
            ) {
                if (DemoSessionStore.isOfflineMockMode(this@DemoApplication)) {
                    val relation = if (peerUserId in DemoSessionStore.DEMO_FRIEND_IDS) {
                        TLIMFriendRelation.FRIEND
                    } else {
                        TLIMFriendRelation.STRANGER
                    }
                    callback(true, relation)
                } else {
                    originFriendProvider.checkFriendRelation(peerUserId, callback)
                }
            }

            override fun sendFriendApply(peerUserId: String, callback: (Boolean, String?) -> Unit) {
                if (DemoSessionStore.isOfflineMockMode(this@DemoApplication)) {
                    callback(true, null)
                } else {
                    originFriendProvider.sendFriendApply(peerUserId, callback)
                }
            }

            override fun deleteFriend(peerUserId: String, callback: (Boolean, String?) -> Unit) {
                if (DemoSessionStore.isOfflineMockMode(this@DemoApplication)) {
                    callback(true, null)
                } else {
                    originFriendProvider.deleteFriend(peerUserId, callback)
                }
            }

            override fun addToBlacklist(peerUserId: String, callback: (Boolean, String?) -> Unit) {
                if (DemoSessionStore.isOfflineMockMode(this@DemoApplication)) {
                    callback(true, null)
                } else {
                    originFriendProvider.addToBlacklist(peerUserId, callback)
                }
            }
        }

        TLIMUIKit.planCardProvider = object : TLIMPlanCardProvider {
            override fun fetchPlanByShareCode(
                shareCode: String,
                callback: (Boolean, TLIMPlanCardInfo?, String?) -> Unit
            ) {
                if (DemoSessionStore.isOfflineMockMode(this@DemoApplication)) {
                    callback(
                        true,
                        TLIMPlanCardInfo(
                            planId = "PLAN_${shareCode.uppercase()}",
                            title = "演示时间计划 ($shareCode)",
                            planType = "时间计划",
                            statusDesc = "点击查看计划",
                            shareCode = shareCode
                        ),
                        null
                    )
                } else {
                    originPlanProvider.fetchPlanByShareCode(shareCode, callback)
                }
            }

            override fun openPlanDetail(context: Context, message: TLIMMessage) {
                originPlanProvider.openPlanDetail(context, message)
            }
        }

        TLIMUIKit.chatEventListener = object : TLIMChatEventListener {
            override fun onAvatarClick(context: Context, userId: String) {
                UserProfileActivity.actionStart(context, userId)
            }

            override fun onViewUserProfile(context: Context, userId: String) {
                UserProfileActivity.actionStart(context, userId)
            }

            override fun onReportUser(context: Context, userId: String) {
                Toast.makeText(context, "已打开用户投诉入口: $userId", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
