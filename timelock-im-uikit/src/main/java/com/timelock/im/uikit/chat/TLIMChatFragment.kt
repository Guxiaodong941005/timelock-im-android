package com.timelock.im.uikit.chat

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Patterns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.timelock.im.sdk.TLIMCallback
import com.timelock.im.sdk.TLIMClient
import com.timelock.im.sdk.TLIMValueCallback
import com.timelock.im.sdk.listener.TLIMMessageListener
import com.timelock.im.sdk.manager.TLIMUserInfoManager
import com.timelock.im.sdk.model.TLIMConversation
import com.timelock.im.sdk.model.TLIMMessage
import com.timelock.im.sdk.model.TLIMMessageStatus
import com.timelock.im.sdk.model.TLIMMessageType
import com.timelock.im.sdk.network.TLIMMediaUploader
import com.timelock.im.uikit.R
import com.timelock.im.uikit.TLIMUIKit
import com.timelock.im.uikit.audio.TLIMAudioManager
import com.timelock.im.uikit.chat.adapter.TLIMMessageAdapter
import com.timelock.im.uikit.chat.widget.TLIMChatInputBar
import com.timelock.im.uikit.chat.widget.TLIMRecordHudOverlay
import com.timelock.im.uikit.preview.TLIMImagePreviewActivity
import com.timelock.im.uikit.preview.TLIMVideoPlayerActivity
import com.timelock.im.uikit.provider.TLIMFriendRelation
import java.io.File

/**
 * 单聊主 Fragment（对标环信 `EaseChatFragment`，视觉与全部交互对齐最新 iOS `TLIMChatViewController`）。
 */
open class TLIMChatFragment : Fragment(),
    TLIMMessageListener,
    TLIMMessageAdapter.MessageActionListener,
    TLIMChatInputBar.Listener {

    interface TitleCallback {
        fun onTitleChanged(title: String)
    }

    var titleCallback: TitleCallback? = null

    protected var peerUserId: String = ""
        private set
    protected var peerUserName: String = ""
        private set
    protected var peerUserAvatar: String = ""
        private set

    private var ownerUserId: String? = null
    private var friendRelation: TLIMFriendRelation = TLIMFriendRelation.FRIEND
    private var conversationVisible = false
    private var hasPendingMarkAsRead = false
    private var cameraOutputUri: Uri? = null

    private lateinit var friendBanner: View
    private lateinit var btnAddFriend: View
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var recyclerView: RecyclerView
    private lateinit var inputBar: TLIMChatInputBar
    private lateinit var recordHud: TLIMRecordHudOverlay
    private lateinit var adapter: TLIMMessageAdapter
    private lateinit var layoutManager: LinearLayoutManager

    private val mainHandler = Handler(Looper.getMainLooper())
    private val flushReadRunnable = Runnable {
        if (hasPendingMarkAsRead && conversationVisible && isResumed) {
            hasPendingMarkAsRead = false
            if (TLIMClient.getInstance().isSdkInited) {
                TLIMClient.getInstance().chatManager().markConversationAsRead(peerUserId)
            }
        }
    }

    private val userInfoListener = TLIMUserInfoManager.OnUserInfoUpdateListener { info ->
        if (!isAdded || info.userId != peerUserId) return@OnUserInfoUpdateListener
        if (info.nickname.isNotEmpty()) {
            peerUserName = info.nickname
            titleCallback?.onTitleChanged(peerUserName)
        }
        if (info.avatarUrl.isNotEmpty()) {
            peerUserAvatar = info.avatarUrl
            adapter.peerAvatarUrl = peerUserAvatar
            adapter.notifyDataSetChanged()
        }
    }

    private val pickImagesLauncher = registerForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        uris.take(4).forEach { uri -> sendPickedImageUri(uri) }
    }

    private val takePictureLauncher = registerForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { success ->
        val uri = cameraOutputUri
        if (success && uri != null) {
            sendPickedImageUri(uri)
        }
    }

    private val requestAudioPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted && isAdded) {
            Toast.makeText(requireContext(), "请在系统设置中允许麦克风权限后再发送语音", Toast.LENGTH_SHORT).show()
        }
    }

    private val requestCameraPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchCameraCapture()
        } else if (isAdded) {
            Toast.makeText(requireContext(), "请允许相机权限后再拍摄照片", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        peerUserId = arguments?.getString(ARG_PEER_USER_ID).orEmpty()
        peerUserName = arguments?.getString(ARG_PEER_USER_NAME).orEmpty()
        peerUserAvatar = arguments?.getString(ARG_PEER_USER_AVATAR).orEmpty()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        return inflater.inflate(R.layout.tlim_fragment_chat, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        friendBanner = view.findViewById(R.id.tlim_friend_banner)
        btnAddFriend = view.findViewById(R.id.tlim_btn_add_friend)
        swipeRefresh = view.findViewById(R.id.tlim_chat_swipe_refresh)
        recyclerView = view.findViewById(R.id.tlim_recycler_messages)
        inputBar = view.findViewById(R.id.tlim_input_bar)
        recordHud = view.findViewById(R.id.tlim_record_hud)

        val client = TLIMClient.getInstance()
        ownerUserId = if (client.isSdkInited) client.currentUser else null

        val isSystem = isSystemConversation()
        val resolvedTitle = when {
            peerUserName.isNotEmpty() -> peerUserName
            isSystem -> getString(R.string.tlim_system_notice)
            else -> peerUserId.ifEmpty { getString(R.string.tlim_chat_default_title) }
        }
        titleCallback?.onTitleChanged(resolvedTitle)

        adapter = TLIMMessageAdapter(isSystem, this).apply {
            peerAvatarUrl = peerUserAvatar
            if (client.isSdkInited) {
                peerReadSeq = client.chatManager().peerReadSeqForConversation(peerUserId)
                myAvatarUrl = ownerUserId?.let { TLIMUIKit.userProvider.getUserInfo(it)?.avatarUrl }.orEmpty()
            }
        }
        layoutManager = LinearLayoutManager(requireContext()).apply { stackFromEnd = true }
        recyclerView.layoutManager = layoutManager
        recyclerView.adapter = adapter

        recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING && !isSystem) {
                    inputBar.dismissKeyboardAndPanels()
                }
            }
        })

        swipeRefresh.setColorSchemeResources(R.color.tlim_accent_sky)
        swipeRefresh.setOnRefreshListener { loadEarlierMessages() }

        if (isSystem) {
            inputBar.visibility = View.GONE
            friendBanner.visibility = View.GONE
        } else {
            inputBar.visibility = View.VISIBLE
            inputBar.listener = this
            inputBar.recordHudOverlay = recordHud
            inputBar.currentUserIdProvider = { ownerUserId }
            btnAddFriend.setOnClickListener { handleAddFriendClick() }
        }

        if (client.isSdkInited) {
            client.chatManager().addMessageListener(this)
            client.userInfoManager().addUpdateListener(userInfoListener)

            // 恢复草稿
            val draft = client.chatManager().getConversation(peerUserId)?.draftText
            if (!draft.isNullOrEmpty() && !isSystem) {
                inputBar.inputEditText.setText(draft)
                inputBar.inputEditText.setSelection(draft.length)
                inputBar.updateEmojiSendButtonState()
            }
        }

        fetchPeerInfoIfNeeded()
        checkFriendshipIfNeeded()
        loadInitialMessages()
    }

    override fun onResume() {
        super.onResume()
        conversationVisible = true
        if (TLIMClient.getInstance().isSdkInited) {
            val cm = TLIMClient.getInstance().chatManager()
            cm.setActiveChatPeerUserId(peerUserId, this)
            adapter.peerReadSeq = maxOf(adapter.peerReadSeq, cm.peerReadSeqForConversation(peerUserId))
            cm.markConversationAsRead(peerUserId)
        }
    }

    override fun onPause() {
        super.onPause()
        conversationVisible = false
        mainHandler.removeCallbacks(flushReadRunnable)
        if (TLIMClient.getInstance().isSdkInited) {
            val cm = TLIMClient.getInstance().chatManager()
            if (hasPendingMarkAsRead) {
                hasPendingMarkAsRead = false
                cm.markConversationAsRead(peerUserId)
            }
            cm.clearActiveChatPeerUserId(this)
            saveDraft()
        }
        TLIMAudioManager.getInstance().stopPlaying()
        if (!isSystemConversation()) {
            inputBar.dismissKeyboardAndPanels()
        }
    }

    override fun onDestroyView() {
        mainHandler.removeCallbacksAndMessages(null)
        if (TLIMClient.getInstance().isSdkInited) {
            TLIMClient.getInstance().chatManager().clearActiveChatPeerUserId(this)
            TLIMClient.getInstance().chatManager().removeMessageListener(this)
            TLIMClient.getInstance().userInfoManager().removeUpdateListener(userInfoListener)
        }
        TLIMAudioManager.getInstance().stopPlaying()
        super.onDestroyView()
    }

    fun isSystemConversation(): Boolean = TLIMConversation.isSystemConversationId(peerUserId)

    /**
     * 供顶部栏「更多」按钮触发（查看主页、删除好友、拉黑、用户投诉，对齐 iOS `chatInfoAction`）。
     */
    fun showChatMoreMenu() {
        if (isSystemConversation() || peerUserId.isEmpty() || !isAdded) return
        inputBar.dismissKeyboardAndPanels()

        val items = ArrayList<String>()
        items.add("查看主页")
        if (friendRelation == TLIMFriendRelation.FRIEND || friendRelation == TLIMFriendRelation.DELETED_BY_PEER) {
            items.add("删除好友")
        }
        items.add("拉黑")
        items.add("用户投诉")

        AlertDialog.Builder(requireContext())
            .setItems(items.toTypedArray()) { _, which ->
                when (items[which]) {
                    "查看主页" -> TLIMUIKit.chatEventListener?.onViewUserProfile(requireContext(), peerUserId)
                    "删除好友" -> performDeleteFriend()
                    "拉黑" -> performAddToBlacklist()
                    "用户投诉" -> TLIMUIKit.chatEventListener?.onReportUser(requireContext(), peerUserId)
                }
            }
            .show()
    }

    private fun saveDraft() {
        if (isSystemConversation() || !TLIMClient.getInstance().isSdkInited) return
        if (ownerUserId != TLIMClient.getInstance().currentUser) return
        val draft = inputBar.inputEditText.text?.toString().orEmpty()
        TLIMClient.getInstance().chatManager().saveDraft(peerUserId, draft, peerUserName, peerUserAvatar)
    }

    private fun fetchPeerInfoIfNeeded() {
        if (peerUserId.isEmpty() || isSystemConversation()) return
        TLIMUIKit.userProvider.getUserInfo(peerUserId)?.let { info ->
            if (info.nickname.isNotEmpty()) {
                peerUserName = info.nickname
                titleCallback?.onTitleChanged(peerUserName)
            }
            if (info.avatarUrl.isNotEmpty()) {
                peerUserAvatar = info.avatarUrl
                adapter.peerAvatarUrl = peerUserAvatar
            }
        }
        TLIMUIKit.userProvider.fetchUserInfos(listOf(peerUserId))
    }

    private fun checkFriendshipIfNeeded() {
        if (isSystemConversation() || peerUserId.isEmpty()) return
        TLIMUIKit.friendProvider.checkFriendRelation(peerUserId) { success, relation ->
            mainHandler.post {
                if (!isAdded || !success) return@post
                friendRelation = relation
                friendBanner.visibility = if (relation != TLIMFriendRelation.FRIEND) View.VISIBLE else View.GONE
            }
        }
    }

    private fun handleAddFriendClick() {
        TLIMUIKit.friendProvider.sendFriendApply(peerUserId) { success, msg ->
            mainHandler.post {
                if (!isAdded) return@post
                if (success) {
                    friendBanner.visibility = View.GONE
                    Toast.makeText(requireContext(), "好友申请已发送", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(requireContext(), msg ?: "操作失败，请重试", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun performDeleteFriend() {
        TLIMUIKit.friendProvider.deleteFriend(peerUserId) { success, msg ->
            mainHandler.post {
                if (!isAdded) return@post
                if (success) {
                    Toast.makeText(requireContext(), "删除成功", Toast.LENGTH_SHORT).show()
                    TLIMUIKit.chatEventListener?.onConversationDeletedOrBlocked(peerUserId)
                    activity?.finish()
                } else {
                    Toast.makeText(requireContext(), msg ?: "删除失败", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun performAddToBlacklist() {
        TLIMUIKit.friendProvider.addToBlacklist(peerUserId) { success, msg ->
            mainHandler.post {
                if (!isAdded) return@post
                if (success) {
                    Toast.makeText(requireContext(), "已拉黑", Toast.LENGTH_SHORT).show()
                    TLIMUIKit.chatEventListener?.onConversationDeletedOrBlocked(peerUserId)
                    activity?.finish()
                } else {
                    Toast.makeText(requireContext(), msg ?: "操作失败", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // region 消息加载与滚动

    private fun loadInitialMessages() {
        if (!TLIMClient.getInstance().isSdkInited) return
        val msgs = TLIMClient.getInstance().chatManager().getMessagesForConversation(peerUserId, 0L, PAGE_SIZE)
        adapter.setMessages(msgs)
        scrollToBottom(smooth = false)
    }

    private fun loadEarlierMessages() {
        if (!TLIMClient.getInstance().isSdkInited) {
            swipeRefresh.isRefreshing = false
            return
        }
        val cm = TLIMClient.getInstance().chatManager()
        val anchor = adapter.getMessages().firstOrNull()
        val localEarlier = cm.getMessagesBefore(peerUserId, anchor, PAGE_SIZE)
        val addedCount = adapter.prependMessages(localEarlier)
        if (addedCount > 0) {
            swipeRefresh.isRefreshing = false
            layoutManager.scrollToPositionWithOffset(addedCount, 0)
            return
        }

        // 本地已到头，尝试从远端 REST 接口拉取兜底历史
        val earliestSeq = adapter.getMessages()
            .filter { it.serverSeq > 0L }
            .minOfOrNull { it.serverSeq } ?: 0L

        cm.fetchRemoteHistory(peerUserId, earliestSeq, PAGE_SIZE, object : TLIMValueCallback<List<TLIMMessage>> {
            override fun onSuccess(value: List<TLIMMessage>) {
                if (!isAdded) return
                swipeRefresh.isRefreshing = false
                val inserted = adapter.prependMessages(value)
                if (inserted > 0) {
                    layoutManager.scrollToPositionWithOffset(inserted, 0)
                } else {
                    Toast.makeText(requireContext(), "没有更多历史消息", Toast.LENGTH_SHORT).show()
                }
            }

            override fun onError(code: Int, error: String) {
                if (!isAdded) return
                swipeRefresh.isRefreshing = false
                Toast.makeText(requireContext(), error.ifEmpty { "历史消息加载失败，请重试" }, Toast.LENGTH_SHORT).show()
            }
        })
    }

    private fun isNearBottom(): Boolean {
        val total = adapter.itemCount
        if (total <= 1) return true
        val lastVisible = layoutManager.findLastVisibleItemPosition()
        return lastVisible >= total - 3
    }

    private fun scrollToBottom(smooth: Boolean) {
        val count = adapter.itemCount
        if (count <= 0) return
        recyclerView.post {
            if (!isAdded || adapter.itemCount <= 0) return@post
            if (smooth) {
                recyclerView.smoothScrollToPosition(adapter.itemCount - 1)
            } else {
                recyclerView.scrollToPosition(adapter.itemCount - 1)
            }
        }
    }

    // endregion

    // region TLIMChatInputBar.Listener

    override fun onSendText(text: String) {
        if (!TLIMClient.getInstance().isSdkInited) return
        val msg = TLIMClient.getInstance().chatManager().sendTextMessage(
            text = text,
            toUserId = peerUserId,
            callback = object : TLIMValueCallback<TLIMMessage> {
                override fun onSuccess(value: TLIMMessage) {
                    if (isAdded) adapter.upsertMessage(value)
                }

                override fun onError(code: Int, error: String) {
                    if (isAdded) {
                        showSendError(error)
                        adapter.notifyDataSetChanged()
                    }
                }
            }
        )
        adapter.upsertMessage(msg)
        scrollToBottom(smooth = true)
    }

    override fun onSendVoice(filePath: String, durationSeconds: Int) {
        if (!TLIMClient.getInstance().isSdkInited) return
        val msg = TLIMClient.getInstance().chatManager().sendVoiceMessage(
            audioFilePath = filePath,
            duration = durationSeconds,
            toUserId = peerUserId,
            callback = object : TLIMValueCallback<TLIMMessage> {
                override fun onSuccess(value: TLIMMessage) {
                    if (isAdded) adapter.upsertMessage(value)
                }

                override fun onError(code: Int, error: String) {
                    if (isAdded) {
                        showSendError(error)
                        adapter.notifyDataSetChanged()
                    }
                }
            }
        )
        adapter.upsertMessage(msg)
        scrollToBottom(smooth = true)
    }

    override fun onTapAlbum() {
        pickImagesLauncher.launch("image/*")
    }

    override fun onTapCamera() {
        val granted = ContextCompat.checkSelfPermission(
            requireContext(),
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            launchCameraCapture()
        } else {
            requestCameraPermLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun launchCameraCapture() {
        val file = File(requireContext().cacheDir, "tlim_cam_${System.currentTimeMillis()}.jpg")
        val uri = FileProvider.getUriForFile(
            requireContext(),
            "${requireContext().packageName}.tlim.fileprovider",
            file
        )
        cameraOutputUri = uri
        takePictureLauncher.launch(uri)
    }

    private fun sendPickedImageUri(uri: Uri) {
        if (!TLIMClient.getInstance().isSdkInited) return
        val msg = TLIMClient.getInstance().chatManager().sendImageMessage(
            imageUri = uri,
            toUserId = peerUserId,
            callback = object : TLIMValueCallback<TLIMMessage> {
                override fun onSuccess(value: TLIMMessage) {
                    if (isAdded) adapter.upsertMessage(value)
                }

                override fun onError(code: Int, error: String) {
                    if (isAdded) {
                        showSendError(error)
                        adapter.notifyDataSetChanged()
                    }
                }
            }
        )
        adapter.upsertMessage(msg)
        scrollToBottom(smooth = true)
    }

    override fun onTapPlanCard() {
        val editText = EditText(requireContext()).apply {
            hint = "计划分享码"
            setPadding(48, 32, 48, 24)
        }
        AlertDialog.Builder(requireContext())
            .setTitle("发送计划卡片")
            .setMessage("输入计划分享码，查看后发送给对方")
            .setView(editText)
            .setNegativeButton(R.string.tlim_action_cancel, null)
            .setPositiveButton("查看计划") { _, _ ->
                val code = editText.text?.toString()?.trim().orEmpty()
                if (code.isEmpty()) return@setPositiveButton
                TLIMUIKit.planCardProvider.fetchPlanByShareCode(code) { success, info, errorMsg ->
                    mainHandler.post {
                        if (!isAdded) return@post
                        if (!success || info == null) {
                            Toast.makeText(requireContext(), errorMsg ?: "未找到计划，请检查分享码", Toast.LENGTH_SHORT).show()
                            return@post
                        }
                        AlertDialog.Builder(requireContext())
                            .setTitle(info.title)
                            .setMessage("将此计划卡片发送给对方？")
                            .setNegativeButton(R.string.tlim_action_cancel, null)
                            .setPositiveButton(R.string.tlim_send) { _, _ ->
                                if (ownerUserId != TLIMClient.getInstance().currentUser) return@setPositiveButton
                                val msg = TLIMClient.getInstance().chatManager().sendPlanCardMessage(
                                    planId = info.planId,
                                    title = info.title,
                                    planType = info.planType,
                                    statusDesc = info.statusDesc,
                                    toUserId = peerUserId,
                                    shareCode = info.shareCode,
                                    callback = object : TLIMValueCallback<TLIMMessage> {
                                        override fun onSuccess(value: TLIMMessage) {
                                            if (isAdded) adapter.upsertMessage(value)
                                        }

                                        override fun onError(code: Int, error: String) {
                                            if (isAdded) {
                                                showSendError(error)
                                                adapter.notifyDataSetChanged()
                                            }
                                        }
                                    }
                                )
                                adapter.upsertMessage(msg)
                                scrollToBottom(smooth = true)
                            }
                            .show()
                    }
                }
            }
            .show()
    }

    override fun onRequestRecordAudioPermission(): Boolean {
        val granted = ContextCompat.checkSelfPermission(
            requireContext(),
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            requestAudioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
        return granted
    }

    override fun onRecordError(message: String) {
        if (isAdded) {
            Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onPanelVisibilityChanged() {
        scrollToBottom(smooth = true)
    }

    // endregion

    // region TLIMMessageAdapter.MessageActionListener

    override fun onAvatarClick(message: TLIMMessage) {
        if (isSystemConversation()) return
        if (message.isFromCurrentUser(ownerUserId)) return
        TLIMUIKit.chatEventListener?.onAvatarClick(requireContext(), peerUserId)
    }

    override fun onContentClick(message: TLIMMessage) {
        when (message.msgType) {
            TLIMMessageType.TEXT -> handleTextLinkClick(message.content)
            TLIMMessageType.VOICE -> handleVoiceClick(message)
            TLIMMessageType.IMAGE -> handleImageClick(message)
            TLIMMessageType.VIDEO -> handleVideoClick(message)
            TLIMMessageType.PLAN_CARD -> TLIMUIKit.planCardProvider.openPlanDetail(requireContext(), message)
            else -> Unit
        }
    }

    override fun onContentLongClick(message: TLIMMessage) {
        val isFromMe = message.isFromCurrentUser(ownerUserId)
        val canRevoke = message.msgType != TLIMMessageType.REVOKED &&
            isFromMe &&
            message.status == TLIMMessageStatus.SUCCESS &&
            (System.currentTimeMillis() - message.timestamp <= 120_000L)

        val actions = ArrayList<String>()
        if (message.msgType == TLIMMessageType.TEXT && message.content.isNotEmpty()) {
            actions.add(getString(R.string.tlim_action_copy))
        }
        if (canRevoke) {
            actions.add(getString(R.string.tlim_action_recall))
        }
        actions.add(getString(R.string.tlim_action_delete))

        AlertDialog.Builder(requireContext())
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    getString(R.string.tlim_action_copy) -> {
                        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("msg", message.content))
                        Toast.makeText(requireContext(), "已复制", Toast.LENGTH_SHORT).show()
                    }
                    getString(R.string.tlim_action_recall) -> performRecall(message)
                    getString(R.string.tlim_action_delete) -> confirmDeleteMessage(message)
                }
            }
            .show()
    }

    override fun onRetryClick(message: TLIMMessage) {
        if (!TLIMClient.getInstance().isSdkInited) return
        message.status = TLIMMessageStatus.SENDING
        adapter.upsertMessage(message)
        TLIMClient.getInstance().chatManager().resendMessage(message, object : TLIMCallback {
            override fun onSuccess() {
                if (isAdded) adapter.upsertMessage(message)
            }

            override fun onError(code: Int, error: String) {
                if (isAdded) {
                    adapter.upsertMessage(message)
                    showSendError(error)
                }
            }
        })
    }

    private fun handleTextLinkClick(text: String) {
        val matcher = Patterns.WEB_URL.matcher(text)
        val urls = LinkedHashSet<String>()
        while (matcher.find()) {
            var u = matcher.group().orEmpty()
            if (u.isNotEmpty()) {
                if (!u.startsWith("http://", ignoreCase = true) && !u.startsWith("https://", ignoreCase = true)) {
                    u = "https://$u"
                }
                urls.add(u)
            }
        }
        if (urls.isEmpty()) return
        val list = urls.toList()
        if (list.size == 1) {
            openExternalUrl(list.first())
        } else {
            AlertDialog.Builder(requireContext())
                .setTitle("选择要打开的链接")
                .setItems(list.toTypedArray()) { _, i -> openExternalUrl(list[i]) }
                .show()
        }
    }

    private fun openExternalUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Throwable) {
        }
    }

    private fun handleVoiceClick(message: TLIMMessage) {
        if (!message.isFromCurrentUser(ownerUserId) && !message.isVoiceListened && TLIMClient.getInstance().isSdkInited) {
            TLIMClient.getInstance().chatManager().markVoiceMessageListened(message)
        }
        val audioMgr = TLIMAudioManager.getInstance()
        if (audioMgr.currentPlayingClientMsgId == message.clientMsgId) {
            audioMgr.stopPlaying()
            adapter.notifyDataSetChanged()
        } else {
            audioMgr.playVoiceMessage(requireContext(), message) { finished ->
                if (!isAdded) return@playVoiceMessage
                adapter.notifyDataSetChanged()
                if (!finished && conversationVisible) {
                    Toast.makeText(requireContext(), "语音播放失败，请重试", Toast.LENGTH_SHORT).show()
                }
            }
            adapter.notifyDataSetChanged()
        }
    }

    private fun handleImageClick(message: TLIMMessage) {
        val sources = ArrayList<String>()
        var currentIndex = 0
        for (m in adapter.getMessages()) {
            if (m.msgType != TLIMMessageType.IMAGE) continue
            val src = previewSourceForImage(m) ?: continue
            if (m.clientMsgId == message.clientMsgId) {
                currentIndex = sources.size
            }
            sources.add(src)
        }
        if (sources.isNotEmpty()) {
            TLIMImagePreviewActivity.actionStart(requireContext(), sources, currentIndex)
        } else {
            Toast.makeText(requireContext(), "图片正在处理中，请稍候", Toast.LENGTH_SHORT).show()
        }
    }

    private fun previewSourceForImage(m: TLIMMessage): String? {
        if (TLIMMediaUploader.isRemoteHttpUrl(m.mediaUrl)) return m.mediaUrl
        val lp = m.localPath
        if (!lp.isNullOrEmpty() && File(lp).exists()) return lp
        return null
    }

    private fun handleVideoClick(message: TLIMMessage) {
        val lp = message.localPath
        val source = when {
            !lp.isNullOrEmpty() && File(lp).exists() -> lp
            TLIMMediaUploader.isRemoteHttpUrl(message.mediaUrl) -> message.mediaUrl
            else -> null
        }
        if (source.isNullOrEmpty()) {
            Toast.makeText(requireContext(), "[视频消息] 视频地址暂不可用", Toast.LENGTH_SHORT).show()
            return
        }
        TLIMAudioManager.getInstance().stopPlaying()
        TLIMVideoPlayerActivity.actionStart(requireContext(), source)
    }

    private fun performRecall(message: TLIMMessage) {
        if (!TLIMClient.getInstance().isSdkInited) return
        TLIMClient.getInstance().chatManager().recallMessage(message, object : TLIMCallback {
            override fun onSuccess() {
                if (isAdded) adapter.upsertMessage(message)
            }

            override fun onError(code: Int, error: String) {
                if (isAdded) Toast.makeText(requireContext(), error, Toast.LENGTH_SHORT).show()
            }
        })
    }

    private fun confirmDeleteMessage(message: TLIMMessage) {
        AlertDialog.Builder(requireContext())
            .setMessage(R.string.tlim_confirm_delete_msg)
            .setNegativeButton(R.string.tlim_action_cancel, null)
            .setPositiveButton(R.string.tlim_action_delete) { _, _ ->
                if (TLIMAudioManager.getInstance().currentPlayingClientMsgId == message.clientMsgId) {
                    TLIMAudioManager.getInstance().stopPlaying()
                }
                if (TLIMClient.getInstance().isSdkInited) {
                    TLIMClient.getInstance().chatManager().deleteMessage(message)
                }
                adapter.removeMessage(message)
            }
            .show()
    }

    private fun showSendError(errorMsg: String?) {
        if (!conversationVisible || !isAdded) return
        if (TLIMClient.getInstance().isSdkInited && ownerUserId != TLIMClient.getInstance().currentUser) return
        Toast.makeText(requireContext(), errorMsg?.takeIf { it.isNotEmpty() } ?: "消息发送失败，请重试", Toast.LENGTH_SHORT).show()
    }

    // endregion

    // region TLIMMessageListener

    override fun onMessageReceived(messages: List<TLIMMessage>) {
        if (!isAdded) return
        if (TLIMClient.getInstance().isSdkInited && ownerUserId != TLIMClient.getInstance().currentUser) return
        val relevant = messages.filter { it.conversationId == peerUserId }
        if (relevant.isEmpty()) return

        val nearBottom = isNearBottom()
        var hasFromMe = false
        for (m in relevant) {
            if (m.isFromCurrentUser(ownerUserId)) hasFromMe = true
            adapter.upsertMessage(m)
        }
        if (nearBottom || hasFromMe) {
            scrollToBottom(smooth = true)
        }
        if (conversationVisible && isResumed) {
            hasPendingMarkAsRead = true
            mainHandler.removeCallbacks(flushReadRunnable)
            mainHandler.postDelayed(flushReadRunnable, 300L)
        }
    }

    override fun onMessageStatusChanged(message: TLIMMessage, status: TLIMMessageStatus) {
        if (!isAdded || message.conversationId != peerUserId) return
        message.status = status
        if (message.msgType == TLIMMessageType.REVOKED &&
            TLIMAudioManager.getInstance().currentPlayingClientMsgId == message.clientMsgId
        ) {
            TLIMAudioManager.getInstance().stopPlaying()
        }
        adapter.upsertMessage(message)
    }

    override fun onMessageRecalled(messages: List<TLIMMessage>) {
        if (!isAdded) return
        for (m in messages) {
            if (m.conversationId == peerUserId) {
                if (TLIMAudioManager.getInstance().currentPlayingClientMsgId == m.clientMsgId) {
                    TLIMAudioManager.getInstance().stopPlaying()
                }
                adapter.upsertMessage(m)
            }
        }
    }

    override fun onConversationRead(conversationId: String, readSeq: Long) {
        if (!isAdded || conversationId != peerUserId || readSeq <= adapter.peerReadSeq) return
        adapter.peerReadSeq = readSeq
        adapter.notifyDataSetChanged()
    }

    // endregion

    companion object {
        private const val PAGE_SIZE = 20
        const val ARG_PEER_USER_ID = "peer_user_id"
        const val ARG_PEER_USER_NAME = "peer_user_name"
        const val ARG_PEER_USER_AVATAR = "peer_user_avatar"

        @JvmStatic
        @JvmOverloads
        fun newInstance(
            peerUserId: String,
            peerUserName: String? = null,
            peerUserAvatar: String? = null
        ): TLIMChatFragment {
            return TLIMChatFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_PEER_USER_ID, peerUserId)
                    putString(ARG_PEER_USER_NAME, peerUserName.orEmpty())
                    putString(ARG_PEER_USER_AVATAR, peerUserAvatar.orEmpty())
                }
            }
        }
    }
}
