package com.timelock.im.uikit.conversation

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.timelock.im.sdk.TLIMClient
import com.timelock.im.sdk.listener.TLIMConversationListener
import com.timelock.im.sdk.manager.TLIMUserInfoManager
import com.timelock.im.sdk.model.TLIMConversation
import com.timelock.im.uikit.R
import com.timelock.im.uikit.TLIMUIKit
import com.timelock.im.uikit.conversation.adapter.TLIMConversationAdapter

/**
 * 陌生人/临时会话列表 Activity（对齐 iOS `TLIMTempConversationListViewController`）。
 */
class TLIMTempConversationListActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.tlim_activity_container)

        findViewById<TextView>(R.id.tlim_tv_title).setText(R.string.tlim_stranger_title)
        findViewById<ImageButton>(R.id.tlim_btn_back).setOnClickListener { finish() }

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.tlim_fragment_container, TLIMTempConversationListFragment())
                .commit()
        }
    }

    companion object {
        @JvmStatic
        fun actionStart(context: Context) {
            context.startActivity(Intent(context, TLIMTempConversationListActivity::class.java))
        }
    }
}

class TLIMTempConversationListFragment : Fragment(), TLIMConversationListener {

    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var recyclerView: RecyclerView
    private lateinit var emptyView: View
    private lateinit var tvEmpty: TextView
    private lateinit var adapter: TLIMConversationAdapter

    private val mainHandler = Handler(Looper.getMainLooper())
    private var reloadGeneration = 0L

    private val userInfoListener = TLIMUserInfoManager.OnUserInfoUpdateListener {
        if (isAdded) adapter.notifyDataSetChanged()
    }

    private val debouncedReloadRunnable = Runnable {
        if (isAdded) reloadData(forceRefresh = false)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        return inflater.inflate(R.layout.tlim_fragment_conversation_list, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        swipeRefresh = view.findViewById(R.id.tlim_swipe_refresh)
        recyclerView = view.findViewById(R.id.tlim_recycler_conversations)
        emptyView = view.findViewById(R.id.tlim_empty_view)
        tvEmpty = view.findViewById(R.id.tlim_tv_empty)
        tvEmpty.setText(R.string.tlim_empty_strangers)

        adapter = TLIMConversationAdapter(
            isStrangerListMode = true,
            onConversationClick = { conv ->
                val userInfo = TLIMUIKit.userProvider.getUserInfo(conv.peerUserId)
                val name = userInfo?.nickname?.takeIf { it.isNotEmpty() } ?: conv.peerUserName
                val avatar = userInfo?.avatarUrl?.takeIf { it.isNotEmpty() } ?: conv.peerUserAvatar
                TLIMUIKit.startSingleChat(requireContext(), conv.peerUserId, name, avatar)
            },
            onConversationLongClick = { conv -> showActionDialog(conv) }
        )
        recyclerView.layoutManager = LinearLayoutManager(requireContext())
        recyclerView.adapter = adapter

        swipeRefresh.setColorSchemeResources(R.color.tlim_accent_sky)
        swipeRefresh.setOnRefreshListener { reloadData(forceRefresh = true) }

        if (TLIMClient.getInstance().isSdkInited) {
            TLIMClient.getInstance().chatManager().addConversationListener(this)
            TLIMClient.getInstance().userInfoManager().addUpdateListener(userInfoListener)
        }
        reloadData(forceRefresh = true)
    }

    override fun onResume() {
        super.onResume()
        reloadData(forceRefresh = false)
    }

    override fun onDestroyView() {
        mainHandler.removeCallbacks(debouncedReloadRunnable)
        if (TLIMClient.getInstance().isSdkInited) {
            TLIMClient.getInstance().chatManager().removeConversationListener(this)
            TLIMClient.getInstance().userInfoManager().removeUpdateListener(userInfoListener)
        }
        super.onDestroyView()
    }

    override fun onConversationUpdate() {
        mainHandler.removeCallbacks(debouncedReloadRunnable)
        mainHandler.postDelayed(debouncedReloadRunnable, 150L)
    }

    fun reloadData(forceRefresh: Boolean = false) {
        if (!isAdded || !TLIMClient.getInstance().isSdkInited) {
            swipeRefresh.isRefreshing = false
            return
        }
        val gen = ++reloadGeneration
        TLIMUIKit.friendProvider.fetchFriendIds(forceRefresh) { friendIds ->
            mainHandler.post {
                if (!isAdded || gen != reloadGeneration) return@post
                swipeRefresh.isRefreshing = false
                val allConvs = TLIMClient.getInstance().chatManager().getAllConversations()
                val strangers = allConvs.filter { conv ->
                    !conv.isSystemConversation() &&
                        !friendIds.contains(conv.conversationId) &&
                        !friendIds.contains(conv.peerUserId)
                }
                val rows = strangers.map { TLIMConversationAdapter.ListItem.ConversationRow(it) }
                adapter.submitList(rows)
                emptyView.visibility = if (strangers.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    private fun showActionDialog(conv: TLIMConversation) {
        val pinTitle = getString(if (conv.isPinned) R.string.tlim_action_unpin else R.string.tlim_action_pin)
        val deleteTitle = getString(R.string.tlim_action_delete)
        AlertDialog.Builder(requireContext())
            .setItems(arrayOf(pinTitle, deleteTitle)) { _, which ->
                when (which) {
                    0 -> {
                        TLIMClient.getInstance().chatManager().pinConversation(conv.conversationId, !conv.isPinned)
                        reloadData(forceRefresh = false)
                    }
                    1 -> {
                        AlertDialog.Builder(requireContext())
                            .setMessage(R.string.tlim_confirm_delete_msg)
                            .setNegativeButton(R.string.tlim_action_cancel, null)
                            .setPositiveButton(R.string.tlim_action_delete) { _, _ ->
                                TLIMClient.getInstance().chatManager().deleteConversation(conv.conversationId)
                                reloadData(forceRefresh = false)
                            }
                            .show()
                    }
                }
            }
            .show()
    }
}
