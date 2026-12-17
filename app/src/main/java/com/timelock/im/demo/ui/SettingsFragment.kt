package com.timelock.im.demo.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.fragment.app.Fragment
import com.timelock.im.demo.DemoSessionStore
import com.timelock.im.demo.MessageNotifications
import com.timelock.im.demo.R
import com.timelock.im.sdk.TLIMClient
import com.timelock.im.sdk.listener.TLIMConnectionListener
import com.timelock.im.sdk.network.TLIMSocketState

/**
 * 我的 / 调试与连接设置 Tab。
 */
class SettingsFragment : Fragment(), TLIMConnectionListener {

    private lateinit var tvUserSummary: TextView
    private lateinit var tvEnvSummary: TextView
    private lateinit var tvSocketStatus: TextView

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        return inflater.inflate(R.layout.fragment_settings, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        tvUserSummary = view.findViewById(R.id.tv_user_summary)
        tvEnvSummary = view.findViewById(R.id.tv_env_summary)
        tvSocketStatus = view.findViewById(R.id.tv_socket_status)

        val client = TLIMClient.getInstance()
        val opts = client.getOptions()
        tvUserSummary.text = "当前账号: ${client.currentUser ?: "未登录"}"
        tvEnvSummary.text = "REST: ${opts.baseUrl}\nWS: ${opts.resolveWebSocketUrl()}"
        renderSocketStatus(client.socketState)

        view.findViewById<Button>(R.id.btn_notifications).apply {
            if (DemoSessionStore.isOfflineMockMode(context)) visibility = View.GONE
            setOnClickListener {
                val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.packageName))
                val settings = if (Build.VERSION.SDK_INT >= 26) {
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                } else details
                startActivity(if (settings.resolveActivity(context.packageManager) != null) settings else details)
            }
        }

        view.findViewById<Button>(R.id.btn_sync_now).setOnClickListener {
            if (DemoSessionStore.isOfflineMockMode(requireContext())) {
                Toast.makeText(requireContext(), "离线演示模式不发起网络同步", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            client.chatManager().syncOfflineMessages { ok ->
                if (isAdded) {
                    Toast.makeText(requireContext(), if (ok) "增量同步成功" else "同步失败（请检查连接）", Toast.LENGTH_SHORT).show()
                }
            }
        }

        view.findViewById<Button>(R.id.btn_clear_unread).setOnClickListener {
            client.chatManager().clearAllUnreadMessages()
            Toast.makeText(requireContext(), "已清空所有未读消息", Toast.LENGTH_SHORT).show()
        }

        view.findViewById<Button>(R.id.btn_clear_local_data).setOnClickListener {
            client.clearLocalDataAndLogout()
            DemoSessionStore.clearSession(requireContext())
            goLogin()
        }

        view.findViewById<Button>(R.id.btn_logout).setOnClickListener {
            client.logout()
            DemoSessionStore.clearSession(requireContext())
            goLogin()
        }

        client.addConnectionListener(this)
    }

    override fun onResume() {
        super.onResume()
        requireView().findViewById<Button>(R.id.btn_notifications).text =
            if (MessageNotifications.enabled(requireContext())) "消息通知已开启 · 去设置" else "消息通知已关闭 · 去开启"
    }

    override fun onDestroyView() {
        TLIMClient.getInstance().removeConnectionListener(this)
        super.onDestroyView()
    }

    override fun onSocketStateChanged(state: TLIMSocketState) {
        if (isAdded) renderSocketStatus(state)
    }

    private fun renderSocketStatus(state: TLIMSocketState) {
        tvSocketStatus.text = if (DemoSessionStore.isOfflineMockMode(requireContext())) {
            "运行模式: 离线 UI 体验模式"
        } else {
            "长连接状态: $state"
        }
    }

    private fun goLogin() {
        startActivity(Intent(requireContext(), LoginActivity::class.java))
        activity?.finish()
    }
}
