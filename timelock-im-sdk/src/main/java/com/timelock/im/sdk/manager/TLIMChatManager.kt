package com.timelock.im.sdk.manager

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.timelock.im.sdk.TLIMCallback
import com.timelock.im.sdk.TLIMError
import com.timelock.im.sdk.TLIMOptions
import com.timelock.im.sdk.TLIMValueCallback
import com.timelock.im.sdk.listener.TLIMConversationListener
import com.timelock.im.sdk.listener.TLIMMessageListener
import com.timelock.im.sdk.model.TLIMCmd
import com.timelock.im.sdk.model.TLIMConversation
import com.timelock.im.sdk.model.TLIMConversationType
import com.timelock.im.sdk.model.TLIMMessage
import com.timelock.im.sdk.model.TLIMMessageDirection
import com.timelock.im.sdk.model.TLIMMessageStatus
import com.timelock.im.sdk.model.TLIMMessageType
import com.timelock.im.sdk.model.TLIMPacket
import com.timelock.im.sdk.network.TLIMMediaUploader
import com.timelock.im.sdk.network.TLIMRestClient
import com.timelock.im.sdk.network.TLIMSocketClient
import com.timelock.im.sdk.network.TLIMSocketState
import com.timelock.im.sdk.storage.TLIMDatabaseManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 聊天与消息管理器（对标环信 EMChatManager，核心机制 1:1 复刻 iOS `TLIMManager.m`）。
 */
class TLIMChatManager internal constructor(
    context: Context,
    private var options: TLIMOptions,
    private val socketClient: TLIMSocketClient,
    private val restClient: TLIMRestClient,
    private val mediaUploader: TLIMMediaUploader,
    private val databaseManager: TLIMDatabaseManager,
    private val userInfoManager: TLIMUserInfoManager
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mediaPrepExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "TLIMMediaPrep").apply { isDaemon = true }
    }

    private val messageListeners = CopyOnWriteArraySet<TLIMMessageListener>()
    private val conversationListeners = CopyOnWriteArraySet<TLIMConversationListener>()

    private val inFlightOutboxIds = HashSet<String>()
    private val rejectedOutboxIds = HashSet<String>()
    private val syncCompletions = ArrayList<(Boolean) -> Unit>()
    private val inFlightReadSeqByConv = HashMap<String, Long>()

    @Volatile
    internal var currentUserId: String? = null

    @Volatile
    internal var currentUserName: String = ""

    @Volatile
    internal var currentUserAvatar: String = ""

    @Volatile
    internal var sessionGeneration: Long = 0L

    private var syncing = false
    private var pendingForceSync = false
    private var inboxMaxSeenTimestamp = 0L
    private var lastSyncSuccessTimeMs = 0L
    private var reconcilingReadState = false
    private var lastReadReconcileTimeMs = 0L

    @Volatile
    var activeChatPeerUserId: String? = null
        private set
    private var activeChatOwnerToken: Int = 0

    internal fun updateOptions(newOptions: TLIMOptions) {
        options = newOptions
    }

    // region 监听器注册（对标环信 addMessageListener / addConversationListener）

    /** 宿主通知入口。仅回调首次入库的对端未读消息，每批每个会话只取最新一条。 */
    var incomingMessageHandler: ((message: TLIMMessage, realtime: Boolean) -> Unit)? = null

    fun addMessageListener(listener: TLIMMessageListener) {
        messageListeners.add(listener)
    }

    fun removeMessageListener(listener: TLIMMessageListener) {
        messageListeners.remove(listener)
    }

    fun addConversationListener(listener: TLIMConversationListener) {
        conversationListeners.add(listener)
    }

    fun removeConversationListener(listener: TLIMConversationListener) {
        conversationListeners.remove(listener)
    }

    // endregion

    // region 活跃聊天页登记（用于前台免打扰与音效抑制）

    fun setActiveChatPeerUserId(peerUserId: String?, owner: Any) {
        activeChatOwnerToken = System.identityHashCode(owner)
        activeChatPeerUserId = peerUserId
    }

    fun clearActiveChatPeerUserId(owner: Any) {
        if (activeChatOwnerToken == System.identityHashCode(owner)) {
            activeChatOwnerToken = 0
            activeChatPeerUserId = null
        }
    }

    // endregion

    // region 内部会话生命周期控制

    internal fun onUserSessionStarted(userId: String, userName: String = "", userAvatar: String = "") {
        runOnMain {
            currentUserId = userId
            if (userName.isNotEmpty()) currentUserName = userName
            if (userAvatar.isNotEmpty()) currentUserAvatar = userAvatar
            lastReadReconcileTimeMs = 0L
            reconcilingReadState = false
            inFlightReadSeqByConv.clear()
            notifyTotalUnreadChanged()
        }
    }

    internal fun onUserSessionStopped() {
        runOnMain {
            sessionGeneration++
            syncing = false
            pendingForceSync = false
            reconcilingReadState = false
            lastReadReconcileTimeMs = 0L
            lastSyncSuccessTimeMs = 0L
            activeChatOwnerToken = 0
            activeChatPeerUserId = null

            val callbacks = ArrayList(syncCompletions)
            syncCompletions.clear()
            inFlightOutboxIds.clear()
            rejectedOutboxIds.clear()
            inFlightReadSeqByConv.clear()
            callbacks.forEach { it(false) }

            currentUserId = null
            currentUserName = ""
            currentUserAvatar = ""
            notifyTotalUnreadChanged()
        }
    }

    internal fun onSocketStateChanged(state: TLIMSocketState) {
        if (state == TLIMSocketState.AUTHED) {
            log("鉴权成功，触发离线增量同步、Outbox 检查及已读补报")
            performSyncPull(force = true)
            processOutboxQueue()
            reportPendingReadReceipts()
        }
    }

    // endregion

    // region 消息发送（对标环信 sendMessage 及便捷工厂方法）

    @JvmOverloads
    fun sendTextMessage(
        text: String,
        toUserId: String,
        callback: TLIMValueCallback<TLIMMessage>? = null
    ): TLIMMessage {
        val msg = TLIMMessage.createTextSendMessage(
            content = text,
            toUserId = toUserId,
            senderId = currentUserId.orEmpty(),
            senderName = currentUserName,
            senderAvatar = currentUserAvatar
        )
        sendMessage(msg, object : TLIMCallback {
            override fun onSuccess() {
                callback?.onSuccess(msg)
            }

            override fun onError(code: Int, error: String) {
                callback?.onError(code, error)
            }
        })
        return msg
    }

    /**
     * 发送本地图片（自动在后台线程等比缩放至 <= 1600px、透明通道铺白底并写入用户隔离缓存，
     * 立即乐观落库并回调 UI 渲染，随后上传媒体并发送协议包）。
     */
    @JvmOverloads
    fun sendImageMessage(
        imageUri: Uri? = null,
        imagePath: String? = null,
        toUserId: String,
        callback: TLIMValueCallback<TLIMMessage>? = null,
        progress: ((Int) -> Unit)? = null
    ): TLIMMessage {
        val uid = currentUserId.orEmpty()
        val msg = TLIMMessage.createImageSendMessage(
            localPath = imagePath.orEmpty(),
            width = 0f,
            height = 0f,
            toUserId = toUserId,
            senderId = uid,
            senderName = currentUserName,
            senderAvatar = currentUserAvatar
        )
        if (uid.isEmpty() || toUserId.isEmpty()) {
            msg.status = TLIMMessageStatus.FAILED
            callback?.onError(TLIMError.NOT_LOGGED_IN, "请登录后发送消息")
            return msg
        }

        val gen = sessionGeneration
        mediaPrepExecutor.execute {
            val prepared = TLIMMediaHelper.prepareImageForUpload(
                context = appContext,
                userId = uid,
                sourceUri = imageUri,
                sourcePath = imagePath
            )
            runOnMain {
                if (gen != sessionGeneration) {
                    msg.status = TLIMMessageStatus.FAILED
                    callback?.onError(TLIMError.SESSION_CHANGED, "登录状态已变化")
                    return@runOnMain
                }
                if (prepared == null) {
                    msg.status = TLIMMessageStatus.FAILED
                    callback?.onError(TLIMError.MEDIA_UPLOAD_ERROR, "图片处理失败")
                    return@runOnMain
                }
                msg.localPath = prepared.localPath
                msg.mediaWidth = prepared.width.toFloat()
                msg.mediaHeight = prepared.height.toFloat()
                sendMessage(msg, object : TLIMCallback {
                    override fun onSuccess() {
                        callback?.onSuccess(msg)
                    }

                    override fun onError(code: Int, error: String) {
                        callback?.onError(code, error)
                    }

                    override fun onProgress(p: Int, status: String?) {
                        progress?.invoke(p)
                    }
                })
            }
        }
        return msg
    }

    @JvmOverloads
    fun sendVoiceMessage(
        audioFilePath: String,
        duration: Int,
        toUserId: String,
        callback: TLIMValueCallback<TLIMMessage>? = null
    ): TLIMMessage {
        val msg = TLIMMessage.createVoiceSendMessage(
            localPath = audioFilePath,
            duration = duration,
            toUserId = toUserId,
            senderId = currentUserId.orEmpty(),
            senderName = currentUserName,
            senderAvatar = currentUserAvatar
        )
        sendMessage(msg, object : TLIMCallback {
            override fun onSuccess() {
                callback?.onSuccess(msg)
            }

            override fun onError(code: Int, error: String) {
                callback?.onError(code, error)
            }
        })
        return msg
    }

    @JvmOverloads
    fun sendPlanCardMessage(
        planId: String,
        title: String,
        planType: String,
        statusDesc: String,
        toUserId: String,
        shareCode: String? = null,
        callback: TLIMValueCallback<TLIMMessage>? = null
    ): TLIMMessage {
        val msg = TLIMMessage.createPlanCardSendMessage(
            planId = planId,
            title = title,
            planType = planType,
            statusDesc = statusDesc,
            toUserId = toUserId,
            shareCode = shareCode,
            senderId = currentUserId.orEmpty(),
            senderName = currentUserName,
            senderAvatar = currentUserAvatar
        )
        sendMessage(msg, object : TLIMCallback {
            override fun onSuccess() {
                callback?.onSuccess(msg)
            }

            override fun onError(code: Int, error: String) {
                callback?.onError(code, error)
            }
        })
        return msg
    }

    @JvmOverloads
    fun sendMessage(message: TLIMMessage, callback: TLIMCallback? = null) {
        runOnMain {
            val uid = currentUserId.orEmpty()
            if (uid.isEmpty() || message.receiverId.isEmpty() ||
                (message.senderId.isNotEmpty() && message.senderId != uid)
            ) {
                message.status = TLIMMessageStatus.FAILED
                callback?.onError(TLIMError.NOT_LOGGED_IN, "请登录后发送消息")
                return@runOnMain
            }

            if (message.clientMsgId.isNotEmpty() && inFlightOutboxIds.contains(message.clientMsgId)) {
                callback?.onError(TLIMError.MESSAGE_IN_FLIGHT, "消息正在发送中")
                return@runOnMain
            }

            message.direction = TLIMMessageDirection.SEND
            message.status = TLIMMessageStatus.SENDING
            if (message.clientMsgId.isEmpty()) {
                message.clientMsgId = UUID.randomUUID().toString().replace("-", "")
            }
            if (message.senderId.isEmpty()) {
                message.senderId = uid
            }
            if (message.conversationId.isEmpty()) {
                message.conversationId = message.receiverId
            }

            val existing = databaseManager.getMessageByClientMsgId(message.clientMsgId)
            if (existing == null) {
                ensureMonotonicTimestamp(message)
            } else if (message.timestamp <= 0L) {
                message.timestamp = System.currentTimeMillis()
            }

            // 离线演示仅保存本地媒体路径，消息不进入上传、发送或重试队列。
            val localOnly = restClient.localOnly
            if (localOnly) message.status = TLIMMessageStatus.SUCCESS
            if (!databaseManager.saveOrUpdateMessage(message)) {
                message.status = TLIMMessageStatus.FAILED
                callback?.onError(TLIMError.STORAGE_ERROR, "消息保存失败，请重试")
                return@runOnMain
            }

            updateConversationWithMessage(message, notify = true)
            notifyMessageStatusChanged(message)

            if (localOnly) {
                callback?.onSuccess()
                return@runOnMain
            }
            inFlightOutboxIds.add(message.clientMsgId)
            uploadMediaAndSendMessage(message, sessionGeneration, callback)
        }
    }

    @JvmOverloads
    fun resendMessage(message: TLIMMessage, callback: TLIMCallback? = null) {
        if (message.msgType == TLIMMessageType.REVOKED || message.status == TLIMMessageStatus.SUCCESS) {
            callback?.onError(TLIMError.GENERAL_ERROR, "消息无需重发")
            return
        }
        sendMessage(message, callback)
    }

    private fun uploadMediaAndSendMessage(
        message: TLIMMessage,
        generation: Long,
        callback: TLIMCallback?
    ) {
        val needsUpload = (message.msgType == TLIMMessageType.IMAGE || message.msgType == TLIMMessageType.VOICE) &&
            message.mediaUrl.isNullOrEmpty()
        if (!needsUpload) {
            sendPacketForMessage(message, generation, callback)
            return
        }

        val onUploaded: (Boolean, String?, String?) -> Unit = { success, url, error ->
            runOnMain {
                if (generation != sessionGeneration) {
                    callback?.onError(TLIMError.SESSION_CHANGED, "登录状态已变化")
                    return@runOnMain
                }
                if (databaseManager.getMessageByClientMsgId(message.clientMsgId) == null) {
                    inFlightOutboxIds.remove(message.clientMsgId)
                    callback?.onError(TLIMError.MESSAGE_DELETED, "消息已删除")
                    return@runOnMain
                }
                if (!success || url.isNullOrEmpty()) {
                    inFlightOutboxIds.remove(message.clientMsgId)
                    message.status = TLIMMessageStatus.FAILED
                    databaseManager.updateMessageSendStatus(TLIMMessageStatus.FAILED, message.clientMsgId)
                    notifyMessageStatusChanged(message)
                    callback?.onError(TLIMError.MEDIA_UPLOAD_ERROR, error ?: "媒体上传失败")
                    return@runOnMain
                }
                message.mediaUrl = url
                databaseManager.saveOrUpdateMessage(message)
                sendPacketForMessage(message, generation, callback)
            }
        }

        if (message.msgType == TLIMMessageType.IMAGE) {
            mediaUploader.uploadImageFile(
                imagePath = message.localPath,
                progress = { pct -> runOnMain { callback?.onProgress(pct, null) } },
                completion = onUploaded
            )
        } else {
            mediaUploader.uploadAudioFile(
                audioPath = message.localPath,
                duration = message.mediaDuration,
                completion = onUploaded
            )
        }
    }

    private fun sendPacketForMessage(
        message: TLIMMessage,
        generation: Long,
        callback: TLIMCallback?
    ) {
        if (message.clientMsgId.isNotEmpty()) {
            inFlightOutboxIds.add(message.clientMsgId)
        }

        val payload = JSONObject().apply {
            put("clientMsgId", message.clientMsgId)
            put("receiverId", message.receiverId)
            put("senderId", message.senderId)
            put("msgType", message.msgType.value)
            put("content", message.content)
            put("timestamp", message.timestamp)
            if (!message.mediaUrl.isNullOrEmpty()) put("mediaUrl", message.mediaUrl)
            if (message.mediaDuration > 0) put("mediaDuration", message.mediaDuration)
            if (message.mediaWidth > 0f) put("mediaWidth", message.mediaWidth.toDouble())
            if (message.mediaHeight > 0f) put("mediaHeight", message.mediaHeight.toDouble())
            if (!message.planId.isNullOrEmpty()) put("planId", message.planId)
            if (!message.planTitle.isNullOrEmpty()) put("planTitle", message.planTitle)
            if (!message.planType.isNullOrEmpty()) put("planType", message.planType)
            if (!message.planStatusDesc.isNullOrEmpty()) put("planStatusDesc", message.planStatusDesc)
            message.ext?.takeIf { it.isNotEmpty() }?.let { extMap ->
                put("ext", JSONObject(extMap))
            }
        }

        val packet = TLIMPacket.create(TLIMCmd.MSG_SEND, null, payload)
        socketClient.sendPacketWithResponse(packet) { success, responsePacket, errorMsg ->
            runOnMain {
                if (generation != sessionGeneration) {
                    callback?.onError(TLIMError.SESSION_CHANGED, "登录状态已变化")
                    return@runOnMain
                }
                inFlightOutboxIds.remove(message.clientMsgId)

                val stored = databaseManager.getMessageByClientMsgId(message.clientMsgId)
                if (stored == null) {
                    callback?.onError(TLIMError.MESSAGE_DELETED, "消息已删除")
                    return@runOnMain
                }
                if (stored.msgType == TLIMMessageType.REVOKED) {
                    callback?.onSuccess()
                    return@runOnMain
                }
                if (!success && stored.status == TLIMMessageStatus.SUCCESS) {
                    message.msgId = stored.msgId
                    message.serverSeq = stored.serverSeq
                    message.status = stored.status
                    notifyMessageStatusChanged(message)
                    callback?.onSuccess()
                    return@runOnMain
                }

                if (success && responsePacket != null && responsePacket.code == TLIMError.SUCCESS) {
                    val respData = responsePacket.dataAsJsonObject()
                    if (respData != null) {
                        val serverMsgId = respData.optString("msgId").ifEmpty { respData.optString("serverMsgId") }
                        val serverSeq = respData.optLong("serverSeq", 0L)
                        val serverTs = respData.optLong("timestamp", 0L)
                        val ackMediaUrl = respData.optString("mediaUrl")
                        if (serverTs > 0L) message.timestamp = serverTs
                        if (serverMsgId.isNotEmpty()) message.msgId = serverMsgId
                        if (serverSeq > 0L) message.serverSeq = serverSeq
                        if (ackMediaUrl.isNotEmpty()) message.mediaUrl = ackMediaUrl
                    }
                    message.status = TLIMMessageStatus.SUCCESS
                    databaseManager.saveOrUpdateMessage(message)
                    updateConversationWithMessage(message, notify = true)
                    notifyMessageStatusChanged(message)
                    callback?.onSuccess()
                } else {
                    message.status = TLIMMessageStatus.FAILED
                    val respCode = responsePacket?.code ?: TLIMError.GENERAL_ERROR
                    if (responsePacket != null && TLIMError.isPermanentServerReject(respCode)) {
                        rejectedOutboxIds.add(message.clientMsgId)
                    }
                    databaseManager.updateMessageStatus(
                        TLIMMessageStatus.FAILED,
                        message.clientMsgId,
                        null,
                        0L
                    )
                    updateConversationWithMessage(message, notify = true)
                    notifyMessageStatusChanged(message)
                    callback?.onError(respCode, errorMsg ?: responsePacket?.msg ?: "发送失败")
                }
            }
        }
    }

    /**
     * 撤回消息（限本人发送且 2 分钟内，与 iOS `revokeMessage:completion:` 一致）。
     */
    @JvmOverloads
    fun recallMessage(message: TLIMMessage, callback: TLIMCallback? = null) {
        val now = System.currentTimeMillis()
        if (message.senderId != currentUserId ||
            message.status != TLIMMessageStatus.SUCCESS ||
            message.msgType == TLIMMessageType.REVOKED ||
            now - message.timestamp > REVOKE_WINDOW_MS
        ) {
            callback?.onError(TLIMError.REVOKE_EXPIRED, "仅可撤回两分钟内发送成功的消息")
            return
        }

        val generation = sessionGeneration
        if (restClient.localOnly) {
            applyRecall(message, callback)
            return
        }
        val data = JSONObject().apply {
            if (message.msgId.isNotEmpty()) put("msgId", message.msgId)
            if (message.clientMsgId.isNotEmpty()) put("clientMsgId", message.clientMsgId)
            if (message.conversationId.isNotEmpty()) put("peerUserId", message.conversationId)
        }
        val packet = TLIMPacket.create(TLIMCmd.MSG_REVOKE, TLIMMessage.generateClientMsgId(), data)
        socketClient.sendPacketWithResponse(packet) { success, responsePacket, errorMsg ->
            runOnMain {
                if (generation != sessionGeneration) {
                    callback?.onError(TLIMError.SESSION_CHANGED, "登录状态已变化")
                    return@runOnMain
                }
                if (success && responsePacket != null && responsePacket.code == TLIMError.SUCCESS) {
                    applyRecall(message, callback)
                } else {
                    val failMsg = responsePacket?.msg?.takeIf { it.isNotEmpty() }
                        ?: errorMsg
                        ?: "撤回失败或已超过2分钟限制"
                    callback?.onError(responsePacket?.code ?: TLIMError.GENERAL_ERROR, failMsg)
                }
            }
        }
    }

    private fun applyRecall(message: TLIMMessage, callback: TLIMCallback?) {
        if (databaseManager.getMessageByClientMsgId(message.clientMsgId) != null) {
            message.msgType = TLIMMessageType.REVOKED
            message.content = "你撤回了一条消息"
            message.mediaUrl = null
            message.localPath = null
            databaseManager.saveOrUpdateMessage(message)
            updateConversationWithMessage(message, notify = true)
            notifyMessageStatusChanged(message)
            notifyMessageRecalled(listOf(message))
        }
        callback?.onSuccess()
    }

    // endregion

    // region Outbox 重试

    fun processOutboxQueue() {
        runOnMain {
            if (currentUserId.isNullOrEmpty() || !socketClient.isAuthed) return@runOnMain
            val nowMs = System.currentTimeMillis()
            for (msg in databaseManager.getPendingOutboxMessages()) {
                if (msg.clientMsgId.isEmpty() || inFlightOutboxIds.contains(msg.clientMsgId)) continue
                val fresh = (nowMs - msg.timestamp) <= OUTBOX_AUTO_RETRY_WINDOW_MS
                if (fresh && !rejectedOutboxIds.contains(msg.clientMsgId)) {
                    resendMessage(msg, null)
                } else if (msg.status == TLIMMessageStatus.SENDING) {
                    msg.status = TLIMMessageStatus.FAILED
                    databaseManager.updateMessageSendStatus(TLIMMessageStatus.FAILED, msg.clientMsgId)
                    notifyMessageStatusChanged(msg)
                }
            }
        }
    }

    // endregion

    // region 离线增量同步 (SYNC_PULL)

    @JvmOverloads
    fun performSyncPull(force: Boolean = false) {
        runOnMain {
            if (syncing) {
                if (force) pendingForceSync = true
                return@runOnMain
            }
            val now = System.currentTimeMillis()
            if (!force && lastSyncSuccessTimeMs > 0L && (now - lastSyncSuccessTimeMs) < SYNC_PULL_THROTTLE_MS) {
                return@runOnMain
            }
            syncOfflineMessages(null)
        }
    }

    fun syncOfflineMessages(completion: ((Boolean) -> Unit)? = null) {
        runOnMain {
            if (currentUserId.isNullOrEmpty() || !socketClient.isAuthed) {
                completion?.invoke(false)
                return@runOnMain
            }
            if (completion != null) syncCompletions.add(completion)
            if (syncing) return@runOnMain

            syncing = true
            pendingForceSync = false
            val generation = sessionGeneration
            val retentionStart = System.currentTimeMillis() - MESSAGE_RETENTION_PERIOD_MS

            val watermark = databaseManager.syncCursorForConversation(KEY_INBOX_WATERMARK)
            val stopBefore = if (watermark > 0L) {
                maxOf(watermark - REVOKE_SCAN_MARGIN_MS, retentionStart)
            } else {
                retentionStart
            }
            inboxMaxSeenTimestamp = watermark

            val pendingPeerIds = ArrayDeque<String>()
            val seenPeers = HashSet<String>()
            val recentConvs = databaseManager.getAllConversations().sortedByDescending { it.lastMsgTime }
            for (conv in recentConvs) {
                val peerId = conv.peerUserId.ifEmpty { conv.conversationId }
                if (peerId.isNotEmpty() && conv.lastMsgTime >= retentionStart && seenPeers.add(peerId)) {
                    pendingPeerIds.addLast(peerId)
                }
            }

            val overallSuccess = AtomicBoolean(true)
            val hasAnyNew = AtomicBoolean(false)
            val workerCount = minOf(MAX_CONCURRENT_CONVERSATION_SYNC, pendingPeerIds.size)
            val remainingTasks = AtomicInteger(workerCount + 1) // +1 为收件箱回扫

            val finishOneTask: () -> Unit = {
                if (remainingTasks.decrementAndGet() == 0) {
                    runOnMain {
                        if (generation != sessionGeneration) return@runOnMain
                        syncing = false
                        val ok = overallSuccess.get()
                        if (ok) {
                            lastSyncSuccessTimeMs = System.currentTimeMillis()
                            val newWatermark = maxOf(
                                maxOf(inboxMaxSeenTimestamp, databaseManager.maxServerTimestamp()),
                                watermark
                            )
                            if (newWatermark > 0L) {
                                databaseManager.setSyncCursor(newWatermark, KEY_INBOX_WATERMARK)
                            }
                            reconcileReadStateFromServerIfNeeded()
                        }
                        notifyConversationListUpdated()
                        notifyTotalUnreadChanged()
                        log("离线同步完成 overallSuccess=$ok hasAnyNew=${hasAnyNew.get()}")

                        val callbacks = ArrayList(syncCompletions)
                        syncCompletions.clear()
                        callbacks.forEach { it(ok) }

                        if (pendingForceSync) {
                            pendingForceSync = false
                            performSyncPull(force = true)
                        }
                    }
                }
            }

            // 1. 有界并发池逐会话按 seq 无缺口拉取
            for (i in 0 until workerCount) {
                drainConversationSyncWorker(
                    queue = pendingPeerIds,
                    generation = generation,
                    overallSuccess = overallSuccess,
                    hasAnyNew = hasAnyNew,
                    onWorkerFinished = finishOneTask
                )
            }

            // 2. 收件箱按时间回扫（发现新会话与离线期间撤回）
            pullInboxBeforeTime(
                beforeTime = 0L,
                stopBefore = stopBefore,
                generation = generation
            ) { success, hasNew ->
                if (!success) overallSuccess.set(false)
                if (hasNew) hasAnyNew.set(true)
                finishOneTask()
            }
        }
    }

    private fun drainConversationSyncWorker(
        queue: ArrayDeque<String>,
        generation: Long,
        overallSuccess: AtomicBoolean,
        hasAnyNew: AtomicBoolean,
        onWorkerFinished: () -> Unit
    ) {
        if (generation != sessionGeneration || queue.isEmpty()) {
            onWorkerFinished()
            return
        }
        val peerId = queue.removeFirst()
        val initialSeq = databaseManager.syncCursorForConversation(peerId)
        pullConversationIncrementally(peerId, initialSeq, generation) { success, hasNew ->
            runOnMain {
                if (!success) overallSuccess.set(false)
                if (hasNew) hasAnyNew.set(true)
                if (generation == sessionGeneration && queue.isNotEmpty()) {
                    drainConversationSyncWorker(queue, generation, overallSuccess, hasAnyNew, onWorkerFinished)
                } else {
                    onWorkerFinished()
                }
            }
        }
    }

    private fun pullConversationIncrementally(
        peerId: String,
        lastSeq: Long,
        generation: Long,
        completion: (Boolean, Boolean) -> Unit
    ) {
        val syncData = JSONObject().apply {
            put("userId", currentUserId.orEmpty())
            put("peerUserId", peerId)
            put("lastSeq", lastSeq)
            put("limit", 100)
        }
        val packet = TLIMPacket.create(TLIMCmd.SYNC_PULL, null, syncData)
        socketClient.sendPacketWithResponse(packet) { success, responsePacket, errorMsg ->
            runOnMain {
                if (generation != sessionGeneration) {
                    completion(false, false)
                    return@runOnMain
                }
                if (!success || responsePacket == null || responsePacket.code != TLIMError.SUCCESS) {
                    log("会话同步失败 peer=$peerId code=${responsePacket?.code} reason=$errorMsg")
                    completion(false, false)
                    return@runOnMain
                }

                val data = responsePacket.data
                val hasMore = (data as? JSONObject)?.optBoolean("hasMore", false) == true
                val hasNew = handleSyncPullAckData(data)

                var maxSeq = lastSeq
                val uid = currentUserId.orEmpty()
                for (item in TLIMPacket.extractMessageList(data)) {
                    val msg = TLIMMessage.parseFromJson(item, uid) ?: continue
                    if (msg.conversationId == peerId &&
                        (databaseManager.getMessageByMsgIdOrClientMsgId(msg.msgId, msg.clientMsgId) != null ||
                            databaseManager.isMessageLocallyDeleted(msg))
                    ) {
                        maxSeq = maxOf(maxSeq, msg.serverSeq)
                    }
                }
                databaseManager.setSyncCursor(maxSeq, peerId)

                if (hasMore && maxSeq > lastSeq) {
                    pullConversationIncrementally(peerId, maxSeq, generation) { nextSuccess, nextHasNew ->
                        completion(nextSuccess, hasNew || nextHasNew)
                    }
                } else {
                    completion(!hasMore, hasNew)
                }
            }
        }
    }

    private fun pullInboxBeforeTime(
        beforeTime: Long,
        stopBefore: Long,
        generation: Long,
        completion: (Boolean, Boolean) -> Unit
    ) {
        val syncData = JSONObject().apply {
            put("userId", currentUserId.orEmpty())
            put("limit", 100)
            if (beforeTime > 0L) put("beforeTime", beforeTime)
        }
        val packet = TLIMPacket.create(TLIMCmd.SYNC_PULL, null, syncData)
        socketClient.sendPacketWithResponse(packet) { success, responsePacket, errorMsg ->
            runOnMain {
                if (generation != sessionGeneration) {
                    completion(false, false)
                    return@runOnMain
                }
                if (!success || responsePacket == null || responsePacket.code != TLIMError.SUCCESS) {
                    log("Inbox 同步失败 code=${responsePacket?.code} reason=$errorMsg")
                    completion(false, false)
                    return@runOnMain
                }

                val data = responsePacket.data
                val hasMore = (data as? JSONObject)?.optBoolean("hasMore", false) == true
                val hasNew = handleSyncPullAckData(data)

                var earliestTime = 0L
                for (item in TLIMPacket.extractMessageList(data)) {
                    val t = item.optLong("timestamp", 0L).takeIf { it > 0L }
                        ?: item.optLong("createdAt", 0L)
                    if (t <= 0L) continue
                    if (earliestTime == 0L || t < earliestTime) earliestTime = t
                    inboxMaxSeenTimestamp = maxOf(inboxMaxSeenTimestamp, t)
                }

                if (!hasMore || (earliestTime > 0L && earliestTime <= stopBefore)) {
                    completion(true, hasNew)
                    return@runOnMain
                }

                val nextBeforeTime = nextInboxBeforeTime(earliestTime, beforeTime)
                if (nextBeforeTime <= 0L) {
                    log("Inbox 同步无法继续翻页 earliest=$earliestTime beforeTime=$beforeTime")
                    completion(false, hasNew)
                    return@runOnMain
                }

                pullInboxBeforeTime(nextBeforeTime, stopBefore, generation) { nextSuccess, nextHasNew ->
                    completion(nextSuccess, hasNew || nextHasNew)
                }
            }
        }
    }

    private fun handleSyncPullAckData(data: Any?, realtime: Boolean = false): Boolean {
        val uid = currentUserId ?: return false
        var hasNew = false
        val touchedConvs = LinkedHashMap<String, TLIMMessage>()
        val incoming = mutableMapOf<String, TLIMMessage>()
        val changedMessages = ArrayList<TLIMMessage>()
        val recalledMessages = ArrayList<TLIMMessage>()

        for (item in TLIMPacket.extractMessageList(data)) {
            val msg = TLIMMessage.parseFromJson(item, uid) ?: continue
            if (databaseManager.isMessageLocallyDeleted(msg)) continue

            val existing = databaseManager.getMessageByMsgIdOrClientMsgId(msg.msgId, msg.clientMsgId)
            val wasRevoked = existing?.msgType == TLIMMessageType.REVOKED
            if (existing != null) {
                if (wasRevoked) msg.msgType = TLIMMessageType.REVOKED
                if (isSyncedMessageUnchanged(msg, existing)) continue
                msg.clientMsgId = existing.clientMsgId
                msg.isRead = existing.isRead || msg.isRead
                msg.isVoiceListened = existing.isVoiceListened || msg.isVoiceListened
                msg.localPath = existing.localPath
                if (msg.mediaUrl.isNullOrEmpty()) msg.mediaUrl = existing.mediaUrl
                if (msg.ext == null) msg.ext = existing.ext
                if (msg.senderName.isEmpty()) msg.senderName = existing.senderName
                if (msg.senderAvatar.isEmpty()) msg.senderAvatar = existing.senderAvatar
                if (msg.msgId.isEmpty()) msg.msgId = existing.msgId
                msg.serverSeq = maxOf(msg.serverSeq, existing.serverSeq)
            }
            if (msg.direction == TLIMMessageDirection.SEND) {
                msg.isVoiceListened = true
            }
            if (msg.msgType == TLIMMessageType.REVOKED) {
                msg.content = if (msg.direction == TLIMMessageDirection.SEND) "你撤回了一条消息" else "对方撤回了一条消息"
                msg.mediaUrl = null
                msg.localPath = null
                msg.isRead = true
            }

            if (!databaseManager.saveOrUpdateMessage(msg)) continue
            if (existing == null) {
                hasNew = true
                if (!msg.isRead && msg.direction == TLIMMessageDirection.RECEIVE &&
                    msg.timestamp >= (incoming[msg.conversationId]?.timestamp ?: 0L)
                ) {
                    incoming[msg.conversationId] = msg
                }
            }
            changedMessages.add(msg)
            if (!wasRevoked && msg.msgType == TLIMMessageType.REVOKED) {
                recalledMessages.add(msg)
            }

            val carriesPeerProfile = !msg.isFromCurrentUser(uid) && msg.senderName.isNotEmpty()
            if (!touchedConvs.containsKey(msg.conversationId) || carriesPeerProfile) {
                touchedConvs[msg.conversationId] = msg
            }
        }

        for (msg in touchedConvs.values) {
            updateConversationWithMessage(msg, notify = false)
        }
        if (touchedConvs.isNotEmpty()) {
            notifyConversationListUpdated()
            notifyTotalUnreadChanged()
        }
        for (msg in incoming.values) {
            try {
                incomingMessageHandler?.invoke(msg, realtime)
            } catch (e: RuntimeException) {
                // 宿主通知异常不能阻断列表刷新、离线同步或 2004 送达回执。
                log("新消息通知失败 ${e.javaClass.simpleName}")
            }
        }
        if (changedMessages.isNotEmpty()) {
            notifyMessagesReceived(changedMessages)
        }
        if (recalledMessages.isNotEmpty()) {
            notifyMessageRecalled(recalledMessages)
        }
        return hasNew
    }

    private fun isSyncedMessageUnchanged(incoming: TLIMMessage, existing: TLIMMessage): Boolean {
        if (existing.status != TLIMMessageStatus.SUCCESS || existing.msgType != incoming.msgType) return false
        if (existing.msgType == TLIMMessageType.REVOKED) return true
        if (incoming.serverSeq > existing.serverSeq || incoming.timestamp != existing.timestamp) return false
        if (incoming.msgId.isNotEmpty() && incoming.msgId != existing.msgId) return false
        if (!incoming.mediaUrl.isNullOrEmpty() && incoming.mediaUrl != existing.mediaUrl) return false
        return true
    }

    // endregion

    // region 会话列表、历史查询、已读、置顶、删除

    fun getAllConversations(): List<TLIMConversation> {
        if (!options.enableSelfIM) return emptyList()
        return databaseManager.getAllConversations()
    }

    fun getConversation(conversationId: String): TLIMConversation? {
        return databaseManager.getConversationById(conversationId)
    }

    fun saveDraft(conversationId: String, draftText: String?, peerName: String = "", peerAvatar: String = "") {
        if (conversationId.isEmpty() || currentUserId.isNullOrEmpty()) return
        var conv = databaseManager.getConversationById(conversationId)
        if (conv == null && draftText.isNullOrEmpty()) return
        if (conv == null) {
            conv = TLIMConversation(
                conversationId = conversationId,
                conversationType = if (TLIMConversation.isSystemConversationId(conversationId)) {
                    TLIMConversationType.SYSTEM
                } else {
                    TLIMConversationType.SINGLE
                },
                peerUserId = conversationId,
                peerUserName = peerName,
                peerUserAvatar = peerAvatar
            )
        }
        conv.draftText = draftText.orEmpty()
        databaseManager.saveOrUpdateConversation(conv)
        notifyConversationListUpdated()
    }

    fun getTotalUnreadCount(): Int = databaseManager.getTotalUnreadCount()

    @JvmOverloads
    fun getMessagesForConversation(
        conversationId: String,
        beforeTimestamp: Long = 0L,
        limit: Int = 20
    ): List<TLIMMessage> {
        return databaseManager.getMessagesForConversation(conversationId, beforeTimestamp, limit)
    }

    fun getMessagesBefore(
        conversationId: String,
        beforeMessage: TLIMMessage?,
        limit: Int = 20
    ): List<TLIMMessage> {
        return databaseManager.getMessagesForConversationBefore(conversationId, beforeMessage, limit)
    }

    /**
     * 远端历史消息兜底拉取（POST /server/im-manage/history，整页命本地墓碑时自动续翻最多 5 页）。
     */
    @JvmOverloads
    fun fetchRemoteHistory(
        conversationId: String,
        beforeSeq: Long,
        limit: Int = 20,
        callback: TLIMValueCallback<List<TLIMMessage>>? = null
    ) {
        if (restClient.localOnly) {
            callback?.onSuccess(emptyList())
            return
        }
        fetchRemoteHistoryInternal(conversationId, beforeSeq, limit, pageBudget = 5, callback = callback)
    }

    private fun fetchRemoteHistoryInternal(
        conversationId: String,
        beforeSeq: Long,
        limit: Int,
        pageBudget: Int,
        callback: TLIMValueCallback<List<TLIMMessage>>?
    ) {
        if (conversationId.isEmpty()) {
            callback?.onError(TLIMError.BAD_REQUEST, "会话ID为空")
            return
        }
        val pageLimit = if (limit > 0) limit else 20
        val generation = sessionGeneration
        val curUid = currentUserId.orEmpty()

        restClient.postJson(
            pathOrUrl = PATH_IM_HISTORY,
            params = mapOf(
                "userId" to curUid,
                "peerUserId" to conversationId,
                "beforeSeq" to beforeSeq,
                "limit" to pageLimit
            )
        ) { success, code, data, message ->
            runOnMain {
                if (generation != sessionGeneration) {
                    callback?.onError(TLIMError.SESSION_CHANGED, "登录状态已变化")
                    return@runOnMain
                }
                if (!success) {
                    callback?.onError(code, message ?: "拉取历史记录失败")
                    return@runOnMain
                }

                val records = TLIMPacket.extractMessageList(data)
                val msgs = ArrayList<TLIMMessage>()
                var minServerSeq = 0L

                for (item in records) {
                    val m = TLIMMessage.parseFromJson(item, curUid) ?: continue
                    if (m.serverSeq > 0L && (minServerSeq == 0L || m.serverSeq < minServerSeq)) {
                        minServerSeq = m.serverSeq
                    }
                    if (databaseManager.isMessageLocallyDeleted(m)) continue

                    val isFromMe = curUid.isNotEmpty() && m.senderId == curUid
                    m.direction = if (isFromMe) TLIMMessageDirection.SEND else TLIMMessageDirection.RECEIVE
                    m.conversationId = conversationId

                    val existing = databaseManager.getMessageByMsgIdOrClientMsgId(m.msgId, m.clientMsgId)
                    if (existing != null) {
                        m.clientMsgId = existing.clientMsgId
                        if (m.msgId.isEmpty()) m.msgId = existing.msgId
                        m.serverSeq = maxOf(existing.serverSeq, m.serverSeq)
                        m.localPath = existing.localPath
                        m.isRead = existing.isRead || m.isRead
                        m.isVoiceListened = existing.isVoiceListened || m.isVoiceListened || isFromMe
                        if (m.mediaUrl.isNullOrEmpty()) m.mediaUrl = existing.mediaUrl
                        if (m.senderName.isEmpty()) m.senderName = existing.senderName
                        if (m.senderAvatar.isEmpty()) m.senderAvatar = existing.senderAvatar
                        if (m.ext == null) m.ext = existing.ext
                        if (existing.msgType == TLIMMessageType.REVOKED) m.msgType = TLIMMessageType.REVOKED
                    } else {
                        m.isRead = true
                        if (isFromMe) m.isVoiceListened = true
                    }

                    if (m.msgType == TLIMMessageType.REVOKED) {
                        m.content = if (isFromMe) "你撤回了一条消息" else "对方撤回了一条消息"
                        m.mediaUrl = null
                        m.localPath = null
                    }
                    databaseManager.saveOrUpdateMessage(m)
                    msgs.add(m)
                }

                val canAdvance = msgs.isEmpty() &&
                    records.size >= pageLimit &&
                    minServerSeq > 0L &&
                    (beforeSeq == 0L || minServerSeq < beforeSeq) &&
                    pageBudget > 1

                if (canAdvance) {
                    fetchRemoteHistoryInternal(conversationId, minServerSeq, pageLimit, pageBudget - 1, callback)
                    return@runOnMain
                }

                msgs.sortWith(TLIMMessage.STRICT_ORDER_COMPARATOR)
                callback?.onSuccess(msgs)
            }
        }
    }

    fun markConversationAsRead(conversationId: String) {
        if (conversationId.isEmpty()) return
        databaseManager.clearUnreadCountForConversation(conversationId)
        val maxSeq = databaseManager.getMaxServerSeqForConversation(conversationId)
        if (maxSeq > 0L) {
            sendReadReceipt(conversationId, maxSeq, sessionGeneration)
        }
        notifyConversationListUpdated()
        notifyTotalUnreadChanged()
    }

    fun markVoiceMessageListened(message: TLIMMessage): Boolean {
        if (message.clientMsgId.isEmpty()) return false
        message.isVoiceListened = true
        return databaseManager.markVoiceMessageListened(message.clientMsgId)
    }

    fun peerReadSeqForConversation(conversationId: String): Long {
        return databaseManager.peerReadSeqForConversation(conversationId)
    }

    fun pinConversation(conversationId: String, isPinned: Boolean): Boolean {
        if (conversationId.isEmpty()) return false
        val ok = databaseManager.pinConversation(conversationId, isPinned)
        notifyConversationListUpdated()
        if (restClient.localOnly) return ok

        // 服务端 pin 接口使用 @RequestParam，必须走查询串
        restClient.postQuery(
            pathOrUrl = PATH_IM_PIN,
            queryParams = mapOf(
                "peerUserId" to conversationId,
                "isPinned" to if (isPinned) "true" else "false"
            )
        ) { success, _, _, err ->
            log("会话置顶同步服务端 conv=$conversationId success=$success err=$err")
        }
        return ok
    }

    fun deleteConversation(conversationId: String) {
        if (conversationId.isEmpty()) return
        databaseManager.deleteConversationWithId(conversationId, clearMessages = true)
        notifyConversationListUpdated()
        notifyTotalUnreadChanged()
        if (restClient.localOnly) return

        restClient.postJson(
            pathOrUrl = PATH_IM_CLEAR_HISTORY,
            params = mapOf("peerUserId" to conversationId)
        ) { success, _, _, err ->
            log("会话删除同步服务端 conv=$conversationId success=$success err=$err")
        }
    }

    fun clearAllUnreadMessages() {
        for (conv in databaseManager.getAllConversations()) {
            markConversationAsRead(conv.conversationId)
        }
        databaseManager.clearAllUnreadMessages()
        notifyConversationListUpdated()
        notifyTotalUnreadChanged()
    }

    fun deleteMessage(message: TLIMMessage): Boolean {
        return deleteMessageByClientMsgId(message.clientMsgId)
    }

    fun deleteMessageByClientMsgId(clientMsgId: String): Boolean {
        if (clientMsgId.isEmpty()) return false
        val ok = databaseManager.deleteMessageWithClientMsgId(clientMsgId)
        notifyConversationListUpdated()
        notifyTotalUnreadChanged()
        return ok
    }

    /**
     * 供 Demo 离线体验模式或本地自定义系统提示插入消息（直接入库并刷新列表）。
     */
    fun insertLocalMessage(message: TLIMMessage, notify: Boolean = true): Boolean {
        val ok = databaseManager.saveOrUpdateMessage(message)
        if (ok) {
            updateConversationWithMessage(message, notify = notify)
            if (notify) {
                notifyMessagesReceived(listOf(message))
            }
        }
        return ok
    }

    fun updateLocalPath(clientMsgId: String, localPath: String): Boolean {
        return databaseManager.updateLocalPath(localPath, clientMsgId)
    }

    fun updatePeerReadSeqLocally(conversationId: String, peerReadSeq: Long): Boolean {
        return databaseManager.updatePeerReadSeq(peerReadSeq, conversationId)
    }

    // endregion

    // region 已读回执上报 & 服务端会话状态对齐

    private fun reportPendingReadReceipts() {
        val retentionStart = System.currentTimeMillis() - MESSAGE_RETENTION_PERIOD_MS
        val generation = sessionGeneration
        for (conv in databaseManager.getAllConversations()) {
            if (conv.lastMsgTime < retentionStart) continue
            val localReadSeq = databaseManager.readServerSeqForConversation(conv.conversationId)
            if (localReadSeq <= 0L) continue
            val synced = databaseManager.syncCursorForConversation(syncedReadCursorKey(conv.conversationId))
            if (localReadSeq > synced) {
                sendReadReceipt(conv.conversationId, localReadSeq, generation)
            }
        }
    }

    private fun sendReadReceipt(conversationId: String, readSeq: Long, generation: Long) {
        if (conversationId.isEmpty() || readSeq <= 0L || !socketClient.isAuthed) return
        val cursorKey = syncedReadCursorKey(conversationId)
        val syncedSeq = databaseManager.syncCursorForConversation(cursorKey)
        if (readSeq <= syncedSeq) return
        val inFlight = inFlightReadSeqByConv[conversationId] ?: 0L
        if (readSeq <= inFlight) return
        inFlightReadSeqByConv[conversationId] = readSeq

        val data = JSONObject().apply {
            put("peerUserId", conversationId)
            put("readSeq", readSeq)
        }
        val packet = TLIMPacket.create(TLIMCmd.MSG_READ, null, data)
        socketClient.sendPacket(packet) { success, _ ->
            runOnMain {
                if (generation != sessionGeneration) return@runOnMain
                if ((inFlightReadSeqByConv[conversationId] ?: 0L) <= readSeq) {
                    inFlightReadSeqByConv.remove(conversationId)
                }
                if (success) {
                    val cur = databaseManager.syncCursorForConversation(cursorKey)
                    if (readSeq > cur) {
                        databaseManager.setSyncCursor(readSeq, cursorKey)
                    }
                }
            }
        }
    }

    private fun reconcileReadStateFromServerIfNeeded() {
        if (currentUserId.isNullOrEmpty() || reconcilingReadState) return
        val now = System.currentTimeMillis()
        if (lastReadReconcileTimeMs > 0L && (now - lastReadReconcileTimeMs) < READ_STATE_RECONCILE_INTERVAL_MS) {
            return
        }
        reconcilingReadState = true
        val generation = sessionGeneration

        restClient.getRaw(PATH_IM_CONVERSATIONS) { success, json, err ->
            runOnMain {
                if (generation != sessionGeneration) return@runOnMain
                reconcilingReadState = false
                if (!success || json == null) {
                    log("拉取服务端会话列表失败: $err")
                    return@runOnMain
                }
                val records = parseServerConversationRecords(json) ?: return@runOnMain
                applyServerConversationRecords(records)
                lastReadReconcileTimeMs = System.currentTimeMillis()
            }
        }
    }

    private fun parseServerConversationRecords(response: JSONObject): JSONArray? {
        val code = if (response.has("code") && !response.isNull("code")) response.optInt("code", 0) else null
        if (!TLIMError.isRestSuccessCode(code)) return null
        if (!response.has("data") || response.isNull("data")) return JSONArray()
        val rawData = response.opt("data")
        return when (rawData) {
            is JSONArray -> rawData
            is String -> {
                val plain = restClient.decrypt(rawData) ?: rawData
                try {
                    JSONArray(plain)
                } catch (_: Throwable) {
                    null
                }
            }
            else -> null
        }
    }

    internal fun applyServerConversationRecords(records: JSONArray) {
        var changed = false
        for (i in 0 until records.length()) {
            val rec = records.optJSONObject(i) ?: continue
            val peerId = rec.optString("peerUserId")
            if (peerId.isEmpty()) continue

            val readSeq = rec.optLong("readSeq", 0L)
            if (readSeq > 0L) {
                if (databaseManager.markReceivedMessagesReadUpToSeq(readSeq, peerId)) {
                    changed = true
                }
                val cursorKey = syncedReadCursorKey(peerId)
                if (readSeq > databaseManager.syncCursorForConversation(cursorKey)) {
                    databaseManager.setSyncCursor(readSeq, cursorKey)
                }
            }

            val peerReadSeq = rec.optLong("peerReadSeq", 0L).takeIf { it > 0L }
                ?: rec.optLong("otherReadSeq", 0L)
            if (applyPeerReadSeq(peerId, peerReadSeq)) {
                changed = true
            }

            // 置顶只做并集，不覆盖本地已有置顶
            val isTop = rec.optInt("isTop", 0) == 1
            if (isTop && databaseManager.getConversationById(peerId) != null) {
                if (databaseManager.pinConversation(peerId, true)) {
                    changed = true
                }
            }
        }
        if (changed) {
            notifyConversationListUpdated()
            notifyTotalUnreadChanged()
        }
    }

    // endregion

    // region 下行数据包分发处理

    internal fun handleIncomingPacket(packet: TLIMPacket) {
        when (packet.cmd) {
            TLIMCmd.MSG_SEND_ACK -> handleFallbackSendAck(packet)
            TLIMCmd.MSG_REVOKE_ACK -> handleFallbackRevokeAck(packet)
            TLIMCmd.MSG_READ_NOTIFY -> handlePeerReadNotify(packet)
            TLIMCmd.SYNC_PULL_ACK -> handleSyncPullAckData(packet.data)
            TLIMCmd.MSG_PUSH -> handleMsgPush(packet)
            else -> Unit
        }
    }

    private fun handleFallbackSendAck(packet: TLIMPacket) {
        val respData = packet.dataAsJsonObject() ?: return
        val clientMsgId = respData.optString("clientMsgId").ifEmpty { packet.seq }
        if (clientMsgId.isEmpty()) return
        val serverMsgId = respData.optString("msgId").ifEmpty { respData.optString("serverMsgId") }
        val serverSeq = respData.optLong("serverSeq", 0L)
        val status = if (packet.code == TLIMError.SUCCESS) TLIMMessageStatus.SUCCESS else TLIMMessageStatus.FAILED

        val msg = databaseManager.getMessageByClientMsgId(clientMsgId) ?: return
        if (msg.msgType == TLIMMessageType.REVOKED) return
        if (msg.status == TLIMMessageStatus.SUCCESS && status == TLIMMessageStatus.FAILED) return

        msg.status = status
        if (serverMsgId.isNotEmpty()) msg.msgId = serverMsgId
        msg.serverSeq = maxOf(msg.serverSeq, serverSeq)
        val ts = respData.optLong("timestamp", 0L)
        if (ts > 0L) msg.timestamp = ts
        val mediaUrl = respData.optString("mediaUrl")
        if (status == TLIMMessageStatus.SUCCESS && mediaUrl.isNotEmpty()) msg.mediaUrl = mediaUrl

        databaseManager.saveOrUpdateMessage(msg)
        updateConversationWithMessage(msg, notify = true)
        notifyMessageStatusChanged(msg)
    }

    private fun handleFallbackRevokeAck(packet: TLIMPacket) {
        if (packet.code != TLIMError.SUCCESS) return
        val respData = packet.dataAsJsonObject() ?: return
        val clientMsgId = respData.optString("clientMsgId").ifEmpty { packet.seq }
        val msgId = respData.optString("msgId")
        val msg = databaseManager.getMessageByMsgIdOrClientMsgId(msgId, clientMsgId) ?: return
        if (msg.msgType == TLIMMessageType.REVOKED) return

        msg.msgType = TLIMMessageType.REVOKED
        msg.isRead = true
        msg.content = if (msg.isFromCurrentUser(currentUserId)) "你撤回了一条消息" else "对方撤回了一条消息"
        msg.mediaUrl = null
        msg.localPath = null
        databaseManager.saveOrUpdateMessage(msg)
        updateConversationWithMessage(msg, notify = true)
        notifyMessageStatusChanged(msg)
        notifyMessageRecalled(listOf(msg))
    }

    private fun handlePeerReadNotify(packet: TLIMPacket) {
        val data = packet.dataAsJsonObject() ?: return
        val peerId = resolvePeerIdFromReadNotify(data, currentUserId) ?: return
        val readSeq = data.optLong("readSeq", 0L)
            .takeIf { it > 0L }
            ?: data.optLong("maxReadSeq", 0L).takeIf { it > 0L }
            ?: data.optLong("serverSeq", 0L)
        applyPeerReadSeq(peerId, readSeq)
    }

    private fun applyPeerReadSeq(peerId: String, readSeq: Long): Boolean {
        if (!databaseManager.updatePeerReadSeq(readSeq, peerId)) return false
        val gen = sessionGeneration
        runOnMain {
            if (gen != sessionGeneration) return@runOnMain
            for (listener in messageListeners) listener.onConversationRead(peerId, readSeq)
        }
        return true
    }

    private fun handleMsgPush(packet: TLIMPacket) {
        val data = packet.dataAsJsonObject() ?: return
        val uid = currentUserId ?: return
        val msg = TLIMMessage.parseFromJson(data, uid) ?: return

        handleSyncPullAckData(JSONArray().put(data), realtime = true)

        val storedOrDeleted = databaseManager.getMessageByMsgIdOrClientMsgId(msg.msgId, msg.clientMsgId) != null ||
            databaseManager.isMessageLocallyDeleted(msg)
        if (storedOrDeleted) {
            val ackData = JSONObject().apply { put("msgId", msg.msgId) }
            val ack = TLIMPacket.create(TLIMCmd.MSG_PUSH_ACK, packet.seq, ackData)
            socketClient.sendPacket(ack)
        }
    }

    // endregion

    // region 会话摘要刷新 & 辅助方法

    private fun ensureMonotonicTimestamp(message: TLIMMessage) {
        val now = System.currentTimeMillis()
        if (message.timestamp <= 0L) message.timestamp = now
        if (message.conversationId.isEmpty()) return
        val latest = databaseManager.latestMessageTimestampForConversation(message.conversationId)
        if (latest > 0L && message.timestamp <= latest) {
            message.timestamp = latest + 1L
        }
    }

    private fun updateConversationWithMessage(msg: TLIMMessage, notify: Boolean) {
        if (msg.conversationId.isEmpty()) return
        val uid = currentUserId
        var conv = databaseManager.getConversationById(msg.conversationId)
        if (conv == null) {
            conv = TLIMConversation(
                conversationId = msg.conversationId,
                conversationType = TLIMConversationType.SINGLE,
                peerUserId = msg.conversationId,
                peerUserName = if (msg.isFromCurrentUser(uid)) "" else msg.senderName,
                peerUserAvatar = if (msg.isFromCurrentUser(uid)) "" else msg.senderAvatar,
                unreadCount = 0
            )
        }

        if (TLIMConversation.isSystemConversationId(msg.conversationId)) {
            conv.conversationType = TLIMConversationType.SYSTEM
            if (conv.peerUserName.isEmpty()) conv.peerUserName = "系统通知"
        }
        if (!msg.isFromCurrentUser(uid)) {
            if (msg.senderName.isNotEmpty()) conv.peerUserName = msg.senderName
            if (msg.senderAvatar.isNotEmpty()) conv.peerUserAvatar = msg.senderAvatar
        }

        val latest = databaseManager.getMessagesForConversation(msg.conversationId, 0L, 1).lastOrNull()
        if (latest != null) {
            conv.lastMsgContent = TLIMMessage.summaryForMessageType(latest.msgType, latest.content)
            conv.lastMsgTime = latest.timestamp
        }
        conv.unreadCount = databaseManager.unreadCountForConversation(msg.conversationId)
        databaseManager.saveOrUpdateConversation(conv)

        if (notify) {
            notifyConversationListUpdated()
            notifyTotalUnreadChanged()
        }
    }

    private fun syncedReadCursorKey(conversationId: String): String = "$KEY_SYNCED_READ_PREFIX$conversationId"

    private fun notifyMessagesReceived(messages: List<TLIMMessage>) {
        val gen = sessionGeneration
        runOnMain {
            if (gen != sessionGeneration) return@runOnMain
            for (listener in messageListeners) {
                listener.onMessageReceived(messages)
            }
        }
    }

    private fun notifyMessageStatusChanged(message: TLIMMessage) {
        val gen = sessionGeneration
        runOnMain {
            if (gen != sessionGeneration) return@runOnMain
            for (listener in messageListeners) {
                listener.onMessageStatusChanged(message, message.status)
            }
        }
    }

    private fun notifyMessageRecalled(messages: List<TLIMMessage>) {
        val gen = sessionGeneration
        runOnMain {
            if (gen != sessionGeneration) return@runOnMain
            for (listener in messageListeners) {
                listener.onMessageRecalled(messages)
            }
        }
    }

    internal fun notifyConversationListUpdated() {
        runOnMain {
            for (listener in conversationListeners) {
                listener.onConversationUpdate()
            }
        }
    }

    internal fun notifyTotalUnreadChanged() {
        val total = databaseManager.getTotalUnreadCount()
        val gen = sessionGeneration
        runOnMain {
            if (gen != sessionGeneration) return@runOnMain
            for (listener in conversationListeners) {
                listener.onUnreadCountChanged(total)
            }
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private fun log(message: String) {
        if (options.enableDebugLog) {
            Log.d(TAG, message)
        }
    }

    // endregion

    companion object {
        private const val TAG = "TLIMChatManager"
        private const val PATH_IM_HISTORY = "/server/im-manage/history"
        private const val PATH_IM_CONVERSATIONS = "/server/im-manage/conversations"
        private const val PATH_IM_PIN = "/server/im-manage/pin"
        private const val PATH_IM_CLEAR_HISTORY = "/server/im-manage/clear-history"

        private const val MESSAGE_RETENTION_PERIOD_MS = 7L * 24 * 60 * 60 * 1000
        private const val SYNC_PULL_THROTTLE_MS = 3_000L
        private const val READ_STATE_RECONCILE_INTERVAL_MS = 60_000L
        private const val REVOKE_SCAN_MARGIN_MS = 5L * 60 * 1000
        private const val OUTBOX_AUTO_RETRY_WINDOW_MS = 10L * 60 * 1000
        private const val REVOKE_WINDOW_MS = 120_000L
        private const val MAX_CONCURRENT_CONVERSATION_SYNC = 4

        private const val KEY_INBOX_WATERMARK = "__inbox_watermark__"
        private const val KEY_SYNCED_READ_PREFIX = "__synced_read__:"

        /**
         * 收件箱翻页的下一个 beforeTime（对齐 iOS `nextInboxBeforeTimeForEarliest:currentBeforeTime:`）。
         */
        @JvmStatic
        fun nextInboxBeforeTime(earliest: Long, currentBeforeTime: Long): Long {
            if (earliest <= 0L) return 0L
            var next = earliest + 1L
            if (currentBeforeTime > 0L && next >= currentBeforeTime) {
                next = earliest
            }
            if (currentBeforeTime > 0L && next >= currentBeforeTime) {
                return 0L
            }
            return next
        }

        /**
         * 解析对端已读通知中的 peerUserId（兼容多字段名与 `uid1_uid2` 格式）。
         */
        @JvmStatic
        fun resolvePeerIdFromReadNotify(data: JSONObject, currentUserId: String?): String? {
            val keys = listOf("readerId", "peerUserId", "fromUserId", "senderId", "userId")
            for (k in keys) {
                val v = data.optString(k)
                if (v.isNotEmpty() && v != currentUserId.orEmpty()) {
                    return v
                }
            }
            val convVal = data.optString("convId").ifEmpty { data.optString("conversationId") }
            if (convVal.isNotEmpty() && !currentUserId.isNullOrEmpty()) {
                val parts = convVal.split("_")
                if (parts.size == 2 && parts.contains(currentUserId)) {
                    return if (parts[0] == currentUserId) parts[1] else parts[0]
                }
            }
            return null
        }
    }
}
