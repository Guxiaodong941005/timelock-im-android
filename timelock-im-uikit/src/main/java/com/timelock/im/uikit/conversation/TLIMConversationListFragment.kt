package com.timelock.im.uikit.conversation

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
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
 * 会话列表 Fragment（对标环信 `EaseConversationListFragment`，视觉与分组逻辑对齐最新 iOS `TLIMConversationListViewController`）。
 *
 * - 支持顶部「陌生人消息」聚合入口（可由 `TLIMUIKit.showStrangerEntryInConversationList` 开关控制）
 * - 系统通知置顶展示，好友会话紧随其后
 * - 支持下拉刷新、长按置顶/取消置顶、二次确认删除并清空记录
 */
open class TLIMConversationListFragment : Fragment(), TLIMConversationListener {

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
        tvEmpty.setText(R.string.tlim_empty_messages)

        adapter = TLIMConversationAdapter(
            isStrangerListMode = false,
            onStrangerEntryClick = { onStrangerEntryClicked() },
            onConversationClick = { conv -> onConversationClicked(conv) },
            onConversationLongClick = { conv -> showConversationActionSheet(conv) }
        )

        recyclerView.layoutManager = LinearLayoutManager(requireContext())
        recyclerView.adapter = adapter

        swipeRefresh.setColorSchemeResources(R.color.tlim_accent_sky)
        swipeRefresh.setOnRefreshListener {
            if (TLIMClient.getInstance().isSdkInited) {
                TLIMClient.getInstance().chatManager().performSyncPull(force = true)
            }
            reloadData(forceRefresh = true)
        }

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
        val allConvs = TLIMClient.getInstance().chatManager().getAllConversations()
        val showStrangerEntry = TLIMUIKit.showStrangerEntryInConversationList

        if (!showStrangerEntry) {
            bindFlatConversations(allConvs)
            return
        }

        TLIMUIKit.friendProvider.fetchFriendIds(forceRefresh) { friendIds ->
            mainHandler.post {
                if (!isAdded || gen != reloadGeneration) return@post
                swipeRefresh.isRefreshing = false

                val latestConvs = TLIMClient.getInstance().chatManager().getAllConversations()
                val systems = ArrayList<TLIMConversation>()
                val friends = ArrayList<TLIMConversation>()
                val strangers = ArrayList<TLIMConversation>()
                val userIdsToFetch = ArrayList<String>()

                for (conv in latestConvs) {
                    when {
                        conv.isSystemConversation() -> systems.add(conv)
                        friendIds.contains(conv.conversationId) || friendIds.contains(conv.peerUserId) -> friends.add(conv)
                        else -> strangers.add(conv)
                    }
                    if (conv.peerUserId.isNotEmpty() && !conv.isSystemConversation()) {
                        userIdsToFetch.add(conv.peerUserId)
                    }
                }
                if (userIdsToFetch.isNotEmpty()) {
                    TLIMUIKit.userProvider.fetchUserInfos(userIdsToFetch)
                }

                var unreadStrangerConvCount = 0
                var latestStranger: TLIMConversation? = null
                for (s in strangers) {
                    if (s.unreadCount > 0) unreadStrangerConvCount++
                    if (latestStranger == null || s.lastMsgTime > latestStranger.lastMsgTime) {
                        latestStranger = s
                    }
                }

                val rows = ArrayList<TLIMConversationAdapter.ListItem>()
                rows.add(
                    TLIMConversationAdapter.ListItem.StrangerHeader(
                        strangerCount = strangers.size,
                        unreadConvCount = unreadStrangerConvCount,
                        latestTimeText = latestStranger?.formattedTimeString().orEmpty()
                    )
                )
                systems.forEach { rows.add(TLIMConversationAdapter.ListItem.ConversationRow(it)) }
                friends.forEach { rows.add(TLIMConversationAdapter.ListItem.ConversationRow(it)) }

                adapter.submitList(rows)
                emptyView.visibility = if (systems.isEmpty() && friends.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    private fun bindFlatConversations(convs: List<TLIMConversation>) {
        swipeRefresh.isRefreshing = false
        val rows = convs.map { TLIMConversationAdapter.ListItem.ConversationRow(it) }
        adapter.submitList(rows)
        emptyView.visibility = if (convs.isEmpty()) View.VISIBLE else View.GONE
    }

    protected open fun onStrangerEntryClicked() {
        TLIMUIKit.startStrangerConversationList(requireContext())
    }

    protected open fun onConversationClicked(conversation: TLIMConversation) {
        val userInfo = TLIMUIKit.userProvider.getUserInfo(conversation.peerUserId)
        val name = userInfo?.nickname?.takeIf { it.isNotEmpty() } ?: conversation.peerUserName
        val avatar = userInfo?.avatarUrl?.takeIf { it.isNotEmpty() } ?: conversation.peerUserAvatar
        TLIMUIKit.startSingleChat(requireContext(), conversation.peerUserId, name, avatar)
    }

    private fun showConversationActionSheet(conv: TLIMConversation) {
        val pinTitle = getString(if (conv.isPinned) R.string.tlim_action_unpin else R.string.tlim_action_pin)
        val deleteTitle = getString(R.string.tlim_action_delete)
        val options = arrayOf(pinTitle, deleteTitle)
        AlertDialog.Builder(requireContext())
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        TLIMClient.getInstance().chatManager().pinConversation(conv.conversationId, !conv.isPinned)
                        reloadData(forceRefresh = false)
                    }
                    1 -> confirmDeleteConversation(conv.conversationId)
                }
            }
            .show()
    }

    private fun confirmDeleteConversation(conversationId: String) {
        AlertDialog.Builder(requireContext())
            .setMessage(R.string.tlim_confirm_delete_conv)
            .setNegativeButton(R.string.tlim_action_cancel, null)
            .setPositiveButton(R.string.tlim_action_delete) { _, _ ->
                TLIMClient.getInstance().chatManager().deleteConversation(conversationId)
                reloadData(forceRefresh = false)
            }
            .show()
    }
}
