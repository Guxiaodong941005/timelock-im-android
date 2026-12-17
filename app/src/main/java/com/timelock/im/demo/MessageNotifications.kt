package com.timelock.im.demo

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.timelock.im.demo.ui.LoginActivity
import com.timelock.im.demo.ui.MainActivity
import com.timelock.im.sdk.TLIMClient
import com.timelock.im.sdk.model.TLIMMessage
import com.timelock.im.uikit.TLIMUIKit

/** 只在应用不可见期间提醒。Activity 计数可覆盖 ProcessLifecycleOwner 延迟分发 STOP 的窗口。 */
internal class MessageNotifications(private val app: Application) : Application.ActivityLifecycleCallbacks {
    private val client = TLIMClient.getInstance()
    private var started = 0
    private var backgroundSince = 0L

    fun register() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            app.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "聊天消息", NotificationManager.IMPORTANCE_HIGH)
            )
        }
        app.registerActivityLifecycleCallbacks(this)
        client.chatManager().incomingMessageHandler = ::notifyIncoming
    }

    private fun notifyIncoming(message: TLIMMessage, realtime: Boolean) {
        if (started != 0 || backgroundSince == 0L || DemoSessionStore.isOfflineMockMode(app)) return
        // 后台重连会回扫历史，只提醒本次退到后台后到达的消息。
        if (!realtime && message.timestamp < backgroundSince) return
        val owner = client.currentUser ?: return
        if (owner != message.receiverId || owner != DemoSessionStore.getUserId(app)) return
        val peer = message.conversationId
        val conversation = client.chatManager().getConversation(peer) ?: return
        if (conversation.isMuted || conversation.unreadCount <= 0 || !enabled(app)) return
        val target = Intent(app, MainActivity::class.java).apply {
            data = Uri.Builder().scheme("timelock").authority("chat").appendPath(owner).appendPath(peer).build()
        }
        val tap = PendingIntent.getActivity(
            app, 0, target, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(app, CHANNEL)
            .setSmallIcon(R.drawable.demo_ic_tab_chat)
            .setContentTitle(conversation.peerUserName.ifBlank { "新消息" })
            .setContentText("收到 ${conversation.unreadCount} 条未读消息")
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(tap)
            .setAutoCancel(true)
            .build()
        try {
            app.getSystemService(NotificationManager::class.java).notify(peer, NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // 权限在检查后被关闭，仍要完成消息的送达回执。
        }
    }

    override fun onActivityStarted(activity: Activity) {
        if (++started != 1) return
        val returning = backgroundSince != 0L
        backgroundSince = 0L
        clearDisplayed(app)
        if (returning && client.isAuthed) client.chatManager().performSyncPull(force = true)
    }

    override fun onActivityStopped(activity: Activity) {
        if (--started == 0 && !activity.isChangingConfigurations) backgroundSince = System.currentTimeMillis()
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        // 系统回收进程后可能直接恢复栈顶的聊天页，绕过启动页的自动登录。
        if (savedInstanceState != null && !client.isLoggedIn &&
            activity !is LoginActivity && activity !is MainActivity
        ) {
            activity.startActivity(Intent(activity, LoginActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            })
            activity.finish()
        }
    }

    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit

    companion object {
        const val CHANNEL = "im_messages"
        private const val NOTIFICATION_ID = 2003

        // 只从未导出的 MainActivity 接收通知目标。进程重建时先经过登录，再按账号校验。
        private var pendingChat: Uri? = null

        fun openChat(activity: MainActivity, intent: Intent) {
            val target = intent.data ?: pendingChat ?: return
            intent.data = null
            pendingChat = null
            val client = TLIMClient.getInstance()
            if (!client.isLoggedIn) {
                pendingChat = target
                return
            }
            val path = target.pathSegments
            if (path.size != 2 || path[0] != client.currentUser || DemoSessionStore.isOfflineMockMode(activity)) return
            val chat = client.chatManager().getConversation(path[1]) ?: return
            TLIMUIKit.startSingleChat(activity, path[1], chat.peerUserName, chat.peerUserAvatar)
        }

        fun enabled(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return false
            val manager = NotificationManagerCompat.from(context)
            return manager.areNotificationsEnabled() && (Build.VERSION.SDK_INT < 26 ||
                manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE)
        }

        fun clear(context: Context) {
            pendingChat = null
            clearDisplayed(context)
        }

        private fun clearDisplayed(context: Context) {
            val manager = context.getSystemService(NotificationManager::class.java)
            for (item in manager.activeNotifications) {
                if (item.id == NOTIFICATION_ID) manager.cancel(item.tag, item.id)
            }
        }
    }
}
