package com.timelock.im.sdk

import android.os.Looper
import com.timelock.im.sdk.listener.TLIMConnectionListener
import com.timelock.im.sdk.listener.TLIMMessageListener
import com.timelock.im.sdk.model.TLIMCmd
import com.timelock.im.sdk.model.TLIMMessage
import com.timelock.im.sdk.model.TLIMMessageStatus
import com.timelock.im.sdk.model.TLIMMessageType
import com.timelock.im.sdk.model.TLIMPacket
import com.timelock.im.sdk.model.TLIMUserInfo
import com.timelock.im.sdk.network.TLIMSocketState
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class TLIMSessionTest {
    private val client = TLIMClient.getInstance()
    private val chat get() = client.chatManager()
    private val server = MockWebServer()

    @Before
    fun setUp() {
        // 默认禁用真实长连接，所有 HTTP 请求仅能到达本地测试服务。
        client.init(RuntimeEnvironment.getApplication(), TLIMOptions(
            baseUrl = server.url("/").toString(), enableSelfIM = false
        ))
    }

    @After
    fun tearDown() {
        client.logout()
        server.shutdown()
    }

    @Test
    fun refreshFromPreviousLoginCannotReplaceAnotherAccountsCredentials() {
        lateinit var finishRefresh: (Boolean, String?) -> Unit
        client.updateOptions(client.getOptions().copy(
            tokenRefreshHandler = TLIMTokenRefreshHandler { finishRefresh = it }
        ))
        client.login("a", "token-a")
        var refreshed: Boolean? = null
        client.onSocketRequireTokenRefresh { ok, _ -> refreshed = ok }
        client.login("b", "token-b")
        finishRefresh(true, "new-token-a")
        assertEquals(false, refreshed)
        server.enqueue(MockResponse().setBody("{}"))
        client.restClient().getRaw("/test") { _, _, _ -> }
        val request = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        assertEquals("b", request.getHeader("userId"))
        assertEquals("token-b", request.getHeader("token"))
    }

    @Test
    fun reauthWhileFirstPullIsPendingStillFetchesMissingInboxMessages() {
        val requests = java.util.concurrent.LinkedBlockingQueue<Pair<WebSocket, TLIMPacket>>()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val packet = requireNotNull(TLIMPacket.fromJsonString(text))
                when (packet.cmd) {
                    TLIMCmd.AUTH -> webSocket.send(TLIMPacket(TLIMCmd.AUTH_ACK, packet.seq).toJsonString()!!)
                    TLIMCmd.SYNC_PULL -> requests.add(webSocket to packet)
                    else -> Unit
                }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }
        }))
        repeat(2) { server.enqueue(MockResponse().setBody("{}")) }
        fun awaitMain(condition: () -> Boolean) {
            for (attempt in 1..500) {
                shadowOf(Looper.getMainLooper()).idle()
                if (condition()) return
                Thread.sleep(10)
            }
            fail("未收到预期的同步请求或消息")
        }
        client.clearLocalDataAndLogout("restore")
        client.updateOptions(client.getOptions().copy(enableSelfIM = true, disconnectInBackground = false))
        client.login("restore", "fixture")
        awaitMain { requests.isNotEmpty() }
        val (socket, first) = requests.remove()
        chat.onSocketStateChanged(TLIMSocketState.AUTHED)
        socket.send(TLIMPacket(TLIMCmd.SYNC_PULL_ACK, first.seq, data = JSONArray()).toJsonString()!!)
        awaitMain { requests.isNotEmpty() }
        val second = requests.remove().second
        val message = JSONObject().put("msgId", "missed").put("senderId", "peer")
            .put("receiverId", "restore").put("serverSeq", 9).put("timestamp", System.currentTimeMillis())
        socket.send(TLIMPacket(TLIMCmd.SYNC_PULL_ACK, second.seq, data = JSONArray().put(message)).toJsonString()!!)
        awaitMain { chat.getConversation("peer")?.unreadCount == 1 }
        assertEquals("missed", chat.getMessagesForConversation("peer").single().msgId)
    }

    @Test
    fun secondAuthRejectionAfterRefreshEndsTheLoginAttempt() {
        val rejected = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val packet = requireNotNull(TLIMPacket.fromJsonString(text))
                if (packet.cmd == TLIMCmd.AUTH) {
                    webSocket.send(TLIMPacket(TLIMCmd.AUTH_ACK, packet.seq, code = 1004).toJsonString()!!)
                }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }
        }
        repeat(2) { server.enqueue(MockResponse().withWebSocketUpgrade(rejected)) }
        var refreshCount = 0
        client.updateOptions(client.getOptions().copy(
            enableSelfIM = true,
            tokenRefreshHandler = TLIMTokenRefreshHandler {
                refreshCount++
                it(true, "new-token")
            }
        ))
        var failure: Int? = null
        client.addConnectionListener(object : TLIMConnectionListener {
            override fun onTokenExpired(code: Int, message: String?) { failure = code }
        })
        client.login("a", "old-token")
        // OkHttp 在后台线程收包，Robolectric 的主线程队列需要由测试驱动。
        for (attempt in 1..500) {
            shadowOf(Looper.getMainLooper()).idle()
            if (failure != null) break
            Thread.sleep(10)
        }
        assertEquals(1004, failure)
        assertEquals(1, refreshCount)
        assertEquals(2, server.requestCount)
        assertEquals("old-token", server.takeRequest().getHeader("Authorization"))
        assertEquals("new-token", server.takeRequest().getHeader("Authorization"))
        assertFalse(client.isAuthed)
    }

    @Test
    fun unverifiedLoginCannotReadExistingHistoryUntilAuthenticated() {
        client.login("a", "token-a")
        chat.insertLocalMessage(TLIMMessage(conversationId = "peer", clientMsgId = "msg"))
        client.logout()
        // 无 URL 时不会建立网络连接，直接注入 Socket 代理事件。
        client.updateOptions(TLIMOptions(baseUrl = ""))
        val results = mutableListOf<Int>()
        val callback = object : TLIMCallback {
            override fun onSuccess() { results.add(0) }
            override fun onError(code: Int, error: String) { results.add(code) }
        }
        client.loginAndWaitForAuth("a", "invalid", "a", callback)
        assertFalse(client.isLoggedIn)
        assertTrue(chat.getMessagesForConversation("peer").isEmpty())
        assertTrue(results.isEmpty())
        client.onSocketAuthFailed(1004, "rejected")
        assertEquals(listOf(1004), results)
        assertFalse(client.isLoggedIn)
        assertTrue(chat.getMessagesForConversation("peer").isEmpty())

        client.loginAndWaitForAuth("a", "timeout", "a", callback)
        shadowOf(Looper.getMainLooper()).idleFor(21, TimeUnit.SECONDS)
        assertEquals(TLIMError.REQUEST_TIMEOUT, results.last())
        assertFalse(client.isLoggedIn)
        client.loginAndWaitForAuth("a", "valid", "a", callback)
        client.onSocketStateChanged(TLIMSocketState.AUTHED)
        assertEquals(listOf(1004, TLIMError.REQUEST_TIMEOUT, 0), results)
        assertEquals("msg", chat.getMessagesForConversation("peer").single().clientMsgId)
    }

    @Test
    fun sameMillisecondCursorUsesNumericSequenceAndClientId() {
        client.login("a", "", connectSocket = false)
        for (i in 1L..40L) {
            assertTrue(chat.insertLocalMessage(TLIMMessage(
                conversationId = "peer", clientMsgId = "m$i", timestamp = 1000L, serverSeq = i
            ), notify = false))
        }
        val anchor = chat.getMessagesForConversation("peer").first()
        assertEquals(21L, anchor.serverSeq)
        assertEquals((1L..20L).toList(), chat.getMessagesBefore("peer", anchor).map { it.serverSeq })

        val first = anchor.copy(clientMsgId = "pending1", serverSeq = 0L)
        val last = first.copy(clientMsgId = "pending2")
        chat.insertLocalMessage(first)
        chat.insertLocalMessage(last)
        assertEquals("pending1", chat.getMessagesBefore("peer", last, 1).single().clientMsgId)
    }

    @Test
    fun reconcileAndLiveReceiptNotifyOnlyWhenReadSequenceAdvances() {
        client.login("a", "", connectSocket = false)
        val reads = mutableListOf<Pair<String, Long>>()
        chat.addMessageListener(object : TLIMMessageListener {
            override fun onConversationRead(conversationId: String, readSeq: Long) {
                reads += conversationId to readSeq
            }
        })
        chat.applyServerConversationRecords(JSONArray("""[{"peerUserId":"peer","peerReadSeq":8}]"""))
        chat.handleIncomingPacket(TLIMPacket.create(TLIMCmd.MSG_READ_NOTIFY, null,
            JSONObject().put("readerId", "peer").put("readSeq", 8L)))
        chat.applyServerConversationRecords(JSONArray("""[{"peerUserId":"peer","otherReadSeq":7}]"""))
        assertEquals(listOf("peer" to 8L), reads)
        assertEquals(8L, chat.peerReadSeqForConversation("peer"))
    }

    @Test
    fun clearingOneUsersDataRemovesPersistedProfilesAndPreservesOthers() {
        for (id in listOf("a", "b")) {
            client.login(id, "", connectSocket = false)
            client.userInfoManager().putUserInfo(TLIMUserInfo("peer", nickname = id, phone = "123"))
        }
        client.clearLocalDataAndLogout(userId = "a", shouldLogout = false)
        assertEquals("b", client.userInfoManager().getUserInfo("peer")?.nickname)
        client.login("a", "", connectSocket = false)
        assertNull(client.userInfoManager().getUserInfo("peer"))
        client.login("b", "", connectSocket = false)
        assertEquals("b", client.userInfoManager().getUserInfo("peer")?.nickname)
        client.clearLocalDataAndLogout()
        client.login("b", "", connectSocket = false)
        assertNull(client.userInfoManager().getUserInfo("peer"))
    }

    @Test
    fun offlineMediaAndConversationOperationsRemainLocal() {
        client.login("demo", "", connectSocket = false)
        val file = File(RuntimeEnvironment.getApplication().cacheDir, "test.bin")
        file.writeText("test")
        for (type in listOf(TLIMMessageType.IMAGE, TLIMMessageType.VOICE)) {
            val msg = TLIMMessage(receiverId = "peer", msgType = type, localPath = file.path)
            chat.sendMessage(msg)
            assertEquals(TLIMMessageStatus.SUCCESS, msg.status)
            assertNull(msg.mediaUrl)
            assertEquals(file.path, chat.getMessagesForConversation("peer").last().localPath)
            chat.recallMessage(msg)
            assertEquals(TLIMMessageType.REVOKED, msg.msgType)
        }
        chat.pinConversation("peer", true)
        chat.fetchRemoteHistory("peer", 0L)
        client.userInfoManager().fetchUserInfosFromServer(listOf("peer"))
        chat.deleteConversation("peer")
        assertEquals(0, server.requestCount)
        assertEquals(0, client.restClient().okHttpClient.dispatcher.runningCallsCount())
    }
}
