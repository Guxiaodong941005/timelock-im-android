package com.timelock.im.demo.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.timelock.im.demo.DemoSessionStore
import com.timelock.im.demo.MessageNotifications
import com.timelock.im.demo.R
import com.timelock.im.sdk.TLIMClient
import com.timelock.im.sdk.listener.TLIMConnectionListener
import com.timelock.im.sdk.listener.TLIMConversationListener
import com.timelock.im.sdk.network.TLIMSocketState
import com.timelock.im.uikit.conversation.TLIMConversationListFragment

/**
 * Demo 主界面（对标环信 EaseIM Demo：底部消息/通讯录/我的 3 Tab + 全局未读角标 + 连接状态）。
 */
class MainActivity : AppCompatActivity(), TLIMConnectionListener, TLIMConversationListener {

    private lateinit var tvTitle: TextView
    private lateinit var tvConnBadge: TextView
    private lateinit var bottomNav: BottomNavigationView

    private val conversationFragment by lazy { TLIMConversationListFragment() }
    private val contactsFragment by lazy { ContactsFragment() }
    private val settingsFragment by lazy { SettingsFragment() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!TLIMClient.getInstance().isLoggedIn) {
            MessageNotifications.openChat(this, intent)
            goLogin()
            return
        }
        setContentView(R.layout.activity_main)

        tvTitle = findViewById(R.id.tv_main_title)
        tvConnBadge = findViewById(R.id.tv_conn_badge)
        bottomNav = findViewById(R.id.bottom_navigation)

        bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_messages -> {
                    tvTitle.setText(R.string.tab_messages)
                    switchFragment(conversationFragment)
                    true
                }
                R.id.nav_contacts -> {
                    tvTitle.setText(R.string.tab_contacts)
                    switchFragment(contactsFragment)
                    true
                }
                R.id.nav_me -> {
                    tvTitle.setText(R.string.tab_me)
                    switchFragment(settingsFragment)
                    true
                }
                else -> false
            }
        }

        if (savedInstanceState == null) {
            bottomNav.selectedItemId = R.id.nav_messages
        }

        val client = TLIMClient.getInstance()
        client.addConnectionListener(this)
        client.chatManager().addConversationListener(this)
        updateConnectionBadge(client.socketState)
        updateUnreadBadge(client.chatManager().getTotalUnreadCount())
        MessageNotifications.openChat(this, intent)
        requestNotificationPermission()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        MessageNotifications.openChat(this, intent)
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33 || DemoSessionStore.isOfflineMockMode(this)) return
        val permission = Manifest.permission.POST_NOTIFICATIONS
        val prefs = getPreferences(MODE_PRIVATE)
        if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED ||
            prefs.getBoolean("notifications_requested", false)
        ) return
        prefs.edit().putBoolean("notifications_requested", true).apply()
        requestPermissions(arrayOf(permission), 2003)
    }

    override fun onDestroy() {
        val client = TLIMClient.getInstance()
        client.removeConnectionListener(this)
        client.chatManager().removeConversationListener(this)
        super.onDestroy()
    }

    private fun switchFragment(target: Fragment) {
        supportFragmentManager.beginTransaction()
            .replace(R.id.main_fragment_container, target)
            .commit()
    }

    override fun onSocketStateChanged(state: TLIMSocketState) {
        updateConnectionBadge(state)
    }

    override fun onTokenExpired(code: Int, message: String?) {
        DemoSessionStore.clearSession(this)
        TLIMClient.getInstance().logout()
        Toast.makeText(this, message ?: "消息服务鉴权失败，请重新登录", Toast.LENGTH_LONG).show()
        goLogin()
    }

    private fun goLogin() {
        startActivity(Intent(this, LoginActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        })
        finish()
    }

    override fun onKickedByOtherDevice(message: String?) {
        DemoSessionStore.clearSession(this)
        AlertDialog.Builder(this)
            .setTitle("下线通知")
            .setMessage(message ?: "账号已在其他设备登录")
            .setCancelable(false)
            .setPositiveButton("重新登录") { _, _ ->
                goLogin()
            }
            .show()
    }

    override fun onUnreadCountChanged(totalUnread: Int) {
        updateUnreadBadge(totalUnread)
    }

    private fun updateConnectionBadge(state: TLIMSocketState) {
        if (DemoSessionStore.isOfflineMockMode(this)) {
            tvConnBadge.text = "● 离线演示"
            return
        }
        tvConnBadge.text = when (state) {
            TLIMSocketState.AUTHED -> "● 已连接"
            TLIMSocketState.CONNECTING, TLIMSocketState.CONNECTED -> "◌ 连接中..."
            TLIMSocketState.DISCONNECTED -> "○ 未连接"
        }
    }

    private fun updateUnreadBadge(totalUnread: Int) {
        val badge = bottomNav.getOrCreateBadge(R.id.nav_messages)
        if (totalUnread > 0) {
            badge.isVisible = true
            badge.number = totalUnread
        } else {
            badge.isVisible = false
        }
    }
}
