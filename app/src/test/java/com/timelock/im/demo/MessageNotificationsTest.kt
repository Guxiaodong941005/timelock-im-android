package com.timelock.im.demo

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
import com.timelock.im.demo.ui.LoginActivity
import com.timelock.im.demo.ui.MainActivity
import com.timelock.im.sdk.TLIMClient
import com.timelock.im.sdk.model.TLIMCmd
import com.timelock.im.sdk.model.TLIMPacket
import com.timelock.im.sdk.network.TLIMSocketState
import com.timelock.im.uikit.chat.TLIMChatActivity
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MessageNotificationsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val client = TLIMClient.getInstance()
    private val manager get() = app.getSystemService(NotificationManager::class.java)
    private val screen by lazy { Robolectric.buildActivity(Activity::class.java).setup() }

    @Before
    fun setUp() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertFalse(client.getOptions().disconnectInBackground)
        client.clearLocalDataAndLogout("me")
        client.login("me", "", connectSocket = false)
        DemoSessionStore.saveSession(app, "", "", "me", "fixture", "我", false)
        screen.get()
    }

    @After
    fun tearDown() {
        client.logout()
        DemoSessionStore.clearSession(app)
    }

    private fun receive(id: String, peer: String = "peer", sync: Boolean = false,
                        time: Long = System.currentTimeMillis(), type: Int = 1,
                        read: Boolean = false, outgoing: Boolean = false) {
        val data = JSONObject().put("msgId", id).put("timestamp", time)
            .put("senderId", if (outgoing) "me" else peer).put("receiverId", if (outgoing) peer else "me")
            .put("msgType", type).put("isRead", read).put("content", "private text")
        client.onSocketReceivePacket(if (sync) TLIMPacket(TLIMCmd.SYNC_PULL_ACK, "1", data = JSONArray().put(data))
            else TLIMPacket(TLIMCmd.MSG_PUSH, "0", data = data))
    }

    @Test
    fun websocketSurvivesBackgroundGraceAndAcknowledgesAfterNotification() {
        client.logout()
        MockWebServer().use { server ->
            val connected = LinkedBlockingQueue<WebSocket>()
            val closed = CountDownLatch(1)
            val acknowledgements = LinkedBlockingQueue<String>()
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val packet = requireNotNull(TLIMPacket.fromJsonString(text))
                    when (packet.cmd) {
                        TLIMCmd.AUTH -> webSocket.send(TLIMPacket(TLIMCmd.AUTH_ACK, packet.seq).toJsonString()!!)
                        TLIMCmd.SYNC_PULL -> {
                            webSocket.send(TLIMPacket(TLIMCmd.SYNC_PULL_ACK, packet.seq, data = JSONArray()).toJsonString()!!)
                            connected.add(webSocket)
                        }
                        TLIMCmd.MSG_PUSH_ACK -> acknowledgements.add(packet.dataAsJsonObject()!!.getString("msgId"))
                        else -> Unit
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    closed.countDown()
                    webSocket.close(code, reason)
                }
            }))
            server.enqueue(MockResponse().setBody("{}"))
            client.updateOptions(DemoSessionStore.buildOptions(app, server.url("/").toString()))
            client.login("me", "fixture")
            val main = shadowOf(Looper.getMainLooper())
            for (attempt in 1..500) {
                main.idle()
                if (connected.isNotEmpty()) break
                Thread.sleep(10)
            }
            val socket = connected.remove()
            screen.pause().stop()
            main.idleFor(1, TimeUnit.SECONDS)
            // 连接的宽限定时器使用真实的 ScheduledExecutor。
            assertFalse(closed.await(3500, TimeUnit.MILLISECONDS))
            assertTrue(client.isAuthed)
            val data = JSONObject().put("msgId", "after-grace").put("senderId", "peer").put("receiverId", "me")
            assertTrue(socket.send(TLIMPacket(TLIMCmd.MSG_PUSH, "0", data = data).toJsonString()!!))
            for (attempt in 1..500) {
                main.idle()
                if (acknowledgements.isNotEmpty()) break
                Thread.sleep(10)
            }
            assertEquals("after-grace", acknowledgements.poll())
            assertEquals(1, client.chatManager().getConversation("peer")?.unreadCount)
            assertEquals("peer", manager.activeNotifications.single().tag)
            client.logout()
        }
    }

    @Test
    fun backgroundNotifiesOncePerConversationAndOpensTheCorrectChat() {
        receive("foreground")
        assertEquals(0, manager.activeNotifications.size)
        screen.pause().stop()
        receive("first")
        val first = manager.activeNotifications.single()
        assertEquals(NotificationManager.IMPORTANCE_HIGH, manager.getNotificationChannel(first.notification.channelId).importance)
        assertFalse(first.notification.extras.toString().contains("private text"))
        manager.cancel(first.tag, first.id)
        receive("first", time = 1L)
        assertEquals(0, manager.activeNotifications.size)
        receive("next")
        receive("newest")
        receive("another", peer = "other")
        assertEquals(2, manager.activeNotifications.size)
        val tap = manager.activeNotifications.single { it.tag == "peer" }.notification.contentIntent
        val target = shadowOf(tap).savedIntent
        assertEquals(MainActivity::class.java.name, target.component?.className)
        val activity = Robolectric.buildActivity(MainActivity::class.java, target).create().get()
        val opened = shadowOf(activity).nextStartedActivity
        assertEquals(TLIMChatActivity::class.java.name, opened.component?.className)
        assertEquals("peer", opened.getStringExtra(TLIMChatActivity.EXTRA_PEER_USER_ID))
        screen.restart().start().resume()
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test
    fun historyRecallOutgoingAndReadAreSilentAndBackgroundReconnectNotifies() {
        screen.pause().stop()
        receive("history", sync = true, time = 10L)
        receive("recall", type = 7)
        receive("sent", outgoing = true)
        receive("read", read = true)
        assertEquals(0, manager.activeNotifications.size)
        receive("reconnected", sync = true)
        assertEquals(1, manager.activeNotifications.size)
        DemoSessionStore.clearSession(app)
        assertEquals(0, manager.activeNotifications.size)
    }

    @Test
    fun permissionDeniedStillStoresMessageAndReopeningRestoresUnread() {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        screen.pause().stop()
        receive("quiet")
        assertEquals(0, manager.activeNotifications.size)
        client.logout()
        client.login("me", "", connectSocket = false)
        assertEquals(1, client.chatManager().getConversation("peer")?.unreadCount)
        assertEquals("quiet", client.chatManager().getMessagesForConversation("peer").single().msgId)
    }

    @Test
    fun tappingNotificationAfterProcessLossWaitsForAuthentication() {
        screen.pause().stop()
        receive("cold-start")
        val target = Intent(shadowOf(manager.activeNotifications.single().notification.contentIntent).savedIntent)
        client.logout()
        // 使用空地址禁用网络，保留上次登录的凭据，模拟系统恢复进程。
        client.updateOptions(DemoSessionStore.buildOptions(app))
        val entry = Robolectric.buildActivity(MainActivity::class.java, target).create().get()
        val toLogin = shadowOf(entry).nextStartedActivity
        assertEquals(LoginActivity::class.java.name, toLogin.component?.className)
        val login = Robolectric.buildActivity(LoginActivity::class.java, toLogin).setup().get()
        assertFalse(client.isLoggedIn)
        assertNull(shadowOf(login).nextStartedActivity)
        client.onSocketStateChanged(TLIMSocketState.AUTHED)
        val toMain = shadowOf(login).nextStartedActivity
        val restored = Robolectric.buildActivity(MainActivity::class.java, toMain).create().get()
        val opened = shadowOf(restored).nextStartedActivity
        assertEquals(TLIMChatActivity::class.java.name, opened.component?.className)
        assertEquals("peer", opened.getStringExtra(TLIMChatActivity.EXTRA_PEER_USER_ID))
    }

    @Test
    fun staleNotificationCannotOpenAnotherAccountsChat() {
        screen.pause().stop()
        receive("old")
        val target = Intent(shadowOf(manager.activeNotifications.single().notification.contentIntent).savedIntent)
        client.logout()
        client.login("other", "", connectSocket = false)
        client.chatManager().saveDraft("peer", "draft")
        val activity = Robolectric.buildActivity(MainActivity::class.java, target).create().get()
        assertNull(shadowOf(activity).nextStartedActivity)
    }
}
