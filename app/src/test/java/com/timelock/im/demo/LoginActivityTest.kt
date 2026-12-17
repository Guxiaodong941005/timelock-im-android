package com.timelock.im.demo

import android.widget.Button
import android.widget.EditText
import com.timelock.im.demo.ui.LoginActivity
import com.timelock.im.demo.ui.MainActivity
import com.timelock.im.sdk.TLIMClient
import com.timelock.im.sdk.model.TLIMMessage
import com.timelock.im.sdk.network.TLIMSocketState
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LoginActivityTest {
    private val client = TLIMClient.getInstance()
    private val app get() = RuntimeEnvironment.getApplication()

    @After
    fun tearDown() {
        client.logout()
        DemoSessionStore.clearSession(app)
    }

    @Test
    fun manualTokenIsSavedAndMainPageOpenedOnlyAfterAuth() {
        val activity = Robolectric.buildActivity(LoginActivity::class.java).setup().get()
        // 禁用真实网络连接，手动派发鉴权结果。
        activity.findViewById<EditText>(R.id.et_custom_ws).setText("ws://127.0.0.1:0")
        activity.findViewById<EditText>(R.id.et_user_id).setText("10086")
        val token = activity.findViewById<EditText>(R.id.et_token)
        val login = activity.findViewById<Button>(R.id.btn_login)
        token.setText("rejected")
        login.performClick()
        assertTrue(DemoSessionStore.getToken(app).isEmpty())
        assertNull(shadowOf(activity).nextStartedActivity)
        client.onSocketAuthFailed(1004, "拒绝")
        assertTrue(login.isEnabled)
        assertTrue(DemoSessionStore.getUserId(app).isEmpty())
        assertNull(shadowOf(activity).nextStartedActivity)
        token.setText("valid")
        login.performClick()
        client.onSocketStateChanged(TLIMSocketState.AUTHED)
        assertFalse(client.getOptions().disconnectInBackground)
        assertEquals("valid", DemoSessionStore.getToken(app))
        assertEquals(MainActivity::class.java.name, shadowOf(activity).nextStartedActivity.component?.className)
    }

    @Test
    fun networkTimeoutKeepsCredentialsUntilRetryAndRejectionClearsThem() {
        DemoSessionStore.saveSession(app, "", "", "test", "saved", "test", false)
        client.updateOptions(DemoSessionStore.buildOptions(app))
        val activity = Robolectric.buildActivity(LoginActivity::class.java).setup()
        shadowOf(android.os.Looper.getMainLooper()).idleFor(21, java.util.concurrent.TimeUnit.SECONDS)
        assertFalse(client.isLoggedIn)
        assertEquals("saved", DemoSessionStore.getToken(app))
        activity.pause().stop().destroy()
        Robolectric.buildActivity(LoginActivity::class.java).setup()
        client.onSocketAuthFailed(1004, "rejected")
        assertTrue(DemoSessionStore.getToken(app).isEmpty())
    }

    @Test
    fun restoringLegacyOfflineDemoNeverOpensTheNumericAccountsDatabase() {
        client.login("10086", "", connectSocket = false)
        client.chatManager().insertLocalMessage(TLIMMessage(conversationId = "private", clientMsgId = "m"))
        client.logout()
        DemoSessionStore.saveSession(app, "", "", "10086", "demo_token", "旧版演示", true)
        Robolectric.buildActivity(LoginActivity::class.java).setup()
        assertEquals(DemoSessionStore.OFFLINE_USER_ID, client.currentUser)
        assertEquals(client.currentUser, DemoSessionStore.getUserId(app))
        assertNull(client.chatManager().getConversation("private"))
        assertNotNull(client.chatManager().getConversation("20001"))
        client.logout()
        client.login("10086", "", connectSocket = false)
        assertNotNull(client.chatManager().getConversation("private"))
        assertNull(client.chatManager().getConversation("20001"))
    }
}
