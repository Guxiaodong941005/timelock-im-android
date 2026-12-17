package com.timelock.im.sdk.network

import android.content.Context
import android.content.SharedPreferences
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.timelock.im.sdk.TLIMError
import com.timelock.im.sdk.TLIMOptions
import com.timelock.im.sdk.model.TLIMCmd
import com.timelock.im.sdk.model.TLIMPacket
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

enum class TLIMSocketState(val value: Int) {
    DISCONNECTED(0),
    CONNECTING(1),
    CONNECTED(2),
    AUTHED(3)
}

interface TLIMSocketClientDelegate {
    fun onSocketStateChanged(state: TLIMSocketState)
    fun onSocketReceivePacket(packet: TLIMPacket)
    fun onSocketRequireTokenRefresh(completion: (success: Boolean, newToken: String?) -> Unit)
    fun onSocketAuthFailed(code: Int, message: String?)
}

typealias TLIMPacketResponseBlock = (success: Boolean, responsePacket: TLIMPacket?, errorMsg: String?) -> Unit

/**
 * 自研 IM WebSocket 长连接客户端（完整复刻 iOS `TLIMSocketClient.m` 全部状态机与容错逻辑）。
 */
class TLIMSocketClient(
    context: Context,
    private var options: TLIMOptions
) {
    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val socketExecutor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "TLIMSocketQueue").apply { isDaemon = true }
        }

    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    @Volatile
    var delegate: TLIMSocketClientDelegate? = null

    @Volatile
    var state: TLIMSocketState = TLIMSocketState.DISCONNECTED
        private set

    val isConnected: Boolean
        get() = state == TLIMSocketState.CONNECTED || state == TLIMSocketState.AUTHED

    val isAuthed: Boolean
        get() = state == TLIMSocketState.AUTHED

    private var webSocket: WebSocket? = null
    private var wsUrl: String = ""
    private var token: String = ""
    private var userId: String = ""

    @Volatile
    private var sessionGeneration: Long = 0L
    // 调用方发起切号时立即作废旧回调，无需等待 socketExecutor 处理断开任务。
    private val requestedLoginGeneration = AtomicLong()
    private var loginGeneration: Long = 0L

    private var heartbeatFuture: ScheduledFuture<*>? = null
    private var heartbeatProbeFuture: ScheduledFuture<*>? = null
    private var reconnectFuture: ScheduledFuture<*>? = null
    private var backgroundSuspendFuture: ScheduledFuture<*>? = null

    private var heartbeatGeneration: Long = 0L
    private var heartbeatProbeGeneration: Long = 0L
    private var reconnectGeneration: Long = 0L
    private var backgroundGeneration: Long = 0L
    private var tokenRefreshGeneration: Long = 0L

    private var reconnectScheduled = false
    private var awaitingHeartbeat = false
    private var heartbeatSentAtMs = 0L
    private var didRefreshToken = false
    private var hasFatalAuthFailure = false
    private var reconnectAttempts = 0
    private var isManuallyDisconnected = false
    private var handlingKick = false
    private var suspendedForBackground = false
    private var awaitingTokenRefresh = false
    private var authSentDeviceToken: String? = null

    @Volatile
    private var cachedDeviceToken: String? = prefs.getString(KEY_CACHED_DEVICE_TOKEN, null)
    private var authSentPushChannel: String? = null

    @Volatile
    private var cachedPushChannel: String? = prefs.getString(KEY_CACHED_PUSH_CHANNEL, null)

    private val pendingRequests = HashMap<String, PendingRequest>()
    private val unauthedPacketQueue = ArrayList<PendingRequest>()

    private var hasReceivedNetworkState = false
    private var lastNetworkAvailable = false
    private var lastUsesWifi = false
    private var lastUsesCellular = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private data class PendingRequest(
        val packet: TLIMPacket,
        val responseBlock: TLIMPacketResponseBlock?,
        var timeoutFuture: ScheduledFuture<*>? = null
    )

    init {
        registerAppLifecycleObserver()
        startNetworkMonitor()
    }

    fun updateOptions(newOptions: TLIMOptions) {
        socketExecutor.execute {
            options = newOptions
        }
    }

    var deviceToken: String?
        get() = cachedDeviceToken
        set(value) {
            val normalized = value?.trim().takeIf { !it.isNullOrEmpty() }
            if (normalized == cachedDeviceToken) return
            cachedDeviceToken = normalized
            prefs.edit().apply {
                if (normalized != null) putString(KEY_CACHED_DEVICE_TOKEN, normalized)
                else remove(KEY_CACHED_DEVICE_TOKEN)
            }.apply()

            socketExecutor.execute {
                val cur = cachedDeviceToken
                if (isAuthed && !cur.isNullOrEmpty() && cur != authSentDeviceToken) {
                    sendAuthPacket()
                }
            }
        }

    /**
     * 国内厂商推送通道 wire 名 (huawei/xiaomi/oppo/vivo/honor/meizu)。
     * 与 deviceToken 同样持久化并在变化时补绑；null 表示未上报通道 (服务端将无法路由 Android 离线推送)。
     */
    var pushChannel: String?
        get() = cachedPushChannel
        set(value) {
            val normalized = value?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (normalized == cachedPushChannel) return
            cachedPushChannel = normalized
            prefs.edit().apply {
                if (normalized != null) putString(KEY_CACHED_PUSH_CHANNEL, normalized)
                else remove(KEY_CACHED_PUSH_CHANNEL)
            }.apply()

            socketExecutor.execute {
                if (isAuthed && normalized != authSentPushChannel) {
                    sendAuthPacket()
                }
            }
        }

    fun clearCachedDeviceToken() {
        cachedDeviceToken = null
        cachedPushChannel = null
        prefs.edit().remove(KEY_CACHED_DEVICE_TOKEN).remove(KEY_CACHED_PUSH_CHANNEL).apply()
        socketExecutor.execute {
            cachedDeviceToken = null
            cachedPushChannel = null
            authSentDeviceToken = null
            authSentPushChannel = null
            prefs.edit().remove(KEY_CACHED_DEVICE_TOKEN).remove(KEY_CACHED_PUSH_CHANNEL).apply()
        }
    }

    fun connect(wsUrl: String, token: String, userId: String) {
        val generation = requestedLoginGeneration.incrementAndGet()
        socketExecutor.execute {
            if (generation != requestedLoginGeneration.get()) return@execute
            loginGeneration = generation
            if (!options.enableSelfIM) return@execute
            if (this.userId == userId &&
                this.token == token &&
                this.wsUrl == wsUrl &&
                (state == TLIMSocketState.AUTHED ||
                    state == TLIMSocketState.CONNECTING ||
                    state == TLIMSocketState.CONNECTED)
            ) {
                log("相同账号与 Token 已处于连接/鉴权状态，跳过重复连接")
                return@execute
            }

            handlingKick = false
            didRefreshToken = false
            hasFatalAuthFailure = false
            isManuallyDisconnected = false
            awaitingTokenRefresh = false
            tokenRefreshGeneration++
            this.wsUrl = wsUrl
            this.token = token
            this.userId = userId

            stopReconnectTimer()
            internalDisconnect()
            if (!suspendedForBackground) {
                internalConnect()
            }
        }
    }

    fun reconnectIfNeeded(wsUrl: String?, token: String?, userId: String?) {
        socketExecutor.execute {
            if (!options.enableSelfIM) return@execute
            if (!wsUrl.isNullOrEmpty()) this.wsUrl = wsUrl
            if (!token.isNullOrEmpty()) this.token = token
            if (!userId.isNullOrEmpty()) this.userId = userId
            if (isManuallyDisconnected || suspendedForBackground || awaitingTokenRefresh ||
                hasFatalAuthFailure || reconnectScheduled || state != TLIMSocketState.DISCONNECTED
            ) {
                return@execute
            }
            internalConnect()
        }
    }

    fun updateTokenAndReconnect(wsUrl: String?, token: String?, userId: String?) {
        socketExecutor.execute {
            if (!options.enableSelfIM) return@execute
            if (!wsUrl.isNullOrEmpty()) this.wsUrl = wsUrl
            if (!token.isNullOrEmpty()) this.token = token
            if (!userId.isNullOrEmpty()) this.userId = userId
            didRefreshToken = false
            hasFatalAuthFailure = false
            isManuallyDisconnected = false
            awaitingTokenRefresh = false
            handlingKick = false
            tokenRefreshGeneration++
            stopReconnectTimer()
            internalDisconnect()
            if (!suspendedForBackground) {
                internalConnect()
            }
        }
    }

    fun disconnect() {
        val generation = requestedLoginGeneration.incrementAndGet()
        socketExecutor.execute {
            loginGeneration = generation
            handlingKick = false
            isManuallyDisconnected = true
            awaitingTokenRefresh = false
            tokenRefreshGeneration++
            stopHeartbeatTimer()
            stopReconnectTimer()
            internalDisconnect()
            userId = ""
            token = ""
        }
    }

    fun sendPacket(packet: TLIMPacket, completion: ((success: Boolean, errorMsg: String?) -> Unit)? = null) {
        sendPacketWithResponse(packet) { success, _, errorMsg ->
            completion?.invoke(success, errorMsg)
        }
    }

    fun sendPacketWithResponse(packet: TLIMPacket, response: TLIMPacketResponseBlock?) {
        socketExecutor.execute {
            when (packet.cmd) {
                TLIMCmd.AUTH -> {
                    if (state.value >= TLIMSocketState.CONNECTED.value) {
                        internalSendPacketDirectly(packet, response)
                    } else {
                        postToMain { response?.invoke(false, null, "未建立连接") }
                    }
                    return@execute
                }
                TLIMCmd.HEARTBEAT -> {
                    if (state == TLIMSocketState.AUTHED) {
                        internalSendPacketDirectly(packet, response)
                    }
                    return@execute
                }
                else -> Unit
            }

            when (state) {
                TLIMSocketState.AUTHED -> internalSendPacketDirectly(packet, response)
                TLIMSocketState.CONNECTING, TLIMSocketState.CONNECTED -> {
                    val req = PendingRequest(packet, response)
                    req.timeoutFuture = socketExecutor.schedule({
                        if (unauthedPacketQueue.remove(req)) {
                            postToMain { response?.invoke(false, null, "连接/鉴权超时，消息发送失败") }
                        }
                    }, PACKET_TIMEOUT_SECONDS * 2, TimeUnit.SECONDS)
                    unauthedPacketQueue.add(req)
                }
                TLIMSocketState.DISCONNECTED -> {
                    postToMain { response?.invoke(false, null, "未连接至聊天服务器") }
                }
            }
        }
    }

    private fun internalConnect() {
        if (wsUrl.isEmpty() || userId.isEmpty()) return

        sessionGeneration++
        val currentGen = sessionGeneration
        updateState(TLIMSocketState.CONNECTING)

        val requestBuilder = try {
            Request.Builder().url(wsUrl)
        } catch (_: Throwable) {
            log("WebSocket URL 无效: $wsUrl")
            updateState(TLIMSocketState.DISCONNECTED)
            return
        }
        if (token.isNotEmpty()) {
            requestBuilder.header("Authorization", token)
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                socketExecutor.execute {
                    if (sessionGeneration != currentGen || webSocket !== ws) return@execute
                    log("WebSocket 传输通道建立成功，发起鉴权握手...")
                    updateState(TLIMSocketState.CONNECTED)
                    sendAuthPacket()
                }
            }

            override fun onMessage(ws: WebSocket, text: String) {
                socketExecutor.execute {
                    if (sessionGeneration != currentGen || webSocket !== ws) return@execute
                    val packet = TLIMPacket.fromJsonString(text) ?: return@execute
                    processPacketOnSocketQueue(packet, currentGen)
                }
            }

            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                onMessage(ws, bytes.utf8())
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(1000, null)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                socketExecutor.execute {
                    if (sessionGeneration != currentGen || webSocket !== ws) return@execute
                    log("WebSocket 连接关闭 code=$code")
                    handleDisconnectOccurred()
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                socketExecutor.execute {
                    if (sessionGeneration != currentGen || webSocket !== ws) return@execute
                    log("WebSocket 连接异常: ${t.localizedMessage}")
                    handleDisconnectOccurred()
                }
            }
        }

        webSocket = okHttpClient.newWebSocket(requestBuilder.build(), listener)
    }

    private fun internalDisconnect() {
        stopHeartbeatTimer()
        authSentDeviceToken = null
        authSentPushChannel = null
        sessionGeneration++
        webSocket?.let { ws ->
            try {
                ws.close(1000, "Normal closure")
            } catch (_: Throwable) {
                ws.cancel()
            }
        }
        webSocket = null
        updateState(TLIMSocketState.DISCONNECTED)

        val pendingCopy = ArrayList(pendingRequests.values)
        pendingRequests.clear()
        for (req in pendingCopy) {
            req.timeoutFuture?.cancel(false)
            req.responseBlock?.let { cb ->
                postToMain { cb(false, null, "网络连接已断开") }
            }
        }

        if (!awaitingTokenRefresh) {
            val queuedCopy = ArrayList(unauthedPacketQueue)
            unauthedPacketQueue.clear()
            for (req in queuedCopy) {
                req.timeoutFuture?.cancel(false)
                req.responseBlock?.let { cb ->
                    postToMain { cb(false, null, "网络连接已断开") }
                }
            }
        }
    }

    private fun sendAuthPacket() {
        val currentDeviceToken = cachedDeviceToken
        val currentPushChannel = cachedPushChannel
        val authData = JSONObject().apply {
            put("userId", userId)
            put("token", token)
            put("platform", options.platform)
            put("appVersion", options.appVersion)
            // 固定 android：服务端据此区分 APNs 与国内厂商通道路由
            put("devicePlatform", "android")
            if (!currentPushChannel.isNullOrEmpty()) {
                put("pushChannel", currentPushChannel)
            }
            if (!currentDeviceToken.isNullOrEmpty()) {
                put("deviceToken", currentDeviceToken)
            }
        }
        authSentDeviceToken = currentDeviceToken
        authSentPushChannel = currentPushChannel
        val authPacket = TLIMPacket.create(TLIMCmd.AUTH, null, authData)
        internalSendPacketDirectly(authPacket) { success, _, errorMsg ->
            if (!success) {
                log("握手鉴权请求失败: $errorMsg")
            }
        }
    }

    private fun internalSendPacketDirectly(packet: TLIMPacket, response: TLIMPacketResponseBlock?) {
        val json = packet.toJsonString()
        if (json.isNullOrEmpty()) {
            log("数据包序列化失败 cmd=${packet.cmd.code} seq=${packet.seq}")
            postToMain { response?.invoke(false, null, "数据包序列化失败") }
            return
        }

        val expectsAck = packet.cmd == TLIMCmd.AUTH ||
            packet.cmd == TLIMCmd.MSG_SEND ||
            packet.cmd == TLIMCmd.MSG_READ ||
            packet.cmd == TLIMCmd.MSG_REVOKE ||
            packet.cmd == TLIMCmd.SYNC_PULL

        if (packet.cmd != TLIMCmd.HEARTBEAT) {
            log("发出请求 cmd=${packet.cmd.code} seq=${packet.seq} state=$state")
        }

        var req: PendingRequest? = null
        if (expectsAck && response != null) {
            if (pendingRequests.containsKey(packet.seq)) {
                postToMain { response(false, null, "请求正在处理中") }
                return
            }
            req = PendingRequest(packet, response)
            req.timeoutFuture = socketExecutor.schedule({
                if (pendingRequests[packet.seq] !== req) return@schedule
                pendingRequests.remove(packet.seq)
                log("等待应答超时 cmd=${packet.cmd.code} seq=${packet.seq} state=$state")
                postToMain { response(false, null, "发送超时，请重试") }
                if (packet.cmd == TLIMCmd.AUTH) {
                    if (state == TLIMSocketState.AUTHED) {
                        authSentDeviceToken = null
            authSentPushChannel = null
                    } else {
                        handleDisconnectOccurred()
                    }
                }
            }, PACKET_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            pendingRequests[packet.seq] = req
        }

        val ws = webSocket
        val sent = ws?.send(json) == true
        if (!sent) {
            if (req != null && pendingRequests[packet.seq] === req) {
                req.timeoutFuture?.cancel(false)
                pendingRequests.remove(packet.seq)
            }
            postToMain { response?.invoke(false, null, "发送失败，连接不可用") }
            handleDisconnectOccurred()
        } else if (!expectsAck && response != null) {
            postToMain { response(true, null, null) }
        }
    }

    private fun processPacketOnSocketQueue(packet: TLIMPacket, generation: Long) {
        if (generation != sessionGeneration) return

        // 收到任意有效下行包即清除心跳等待探测
        awaitingHeartbeat = false
        heartbeatProbeGeneration++
        heartbeatProbeFuture?.cancel(false)
        heartbeatProbeFuture = null

        if (packet.cmd != TLIMCmd.HEARTBEAT_ACK) {
            log("收到下行 cmd=${packet.cmd.code} seq=${packet.seq} code=${packet.code} matched=${pendingRequests.containsKey(packet.seq)}")
        }

        if (packet.cmd == TLIMCmd.HEARTBEAT_ACK) {
            return
        }

        // 1. 单点登录踢下线
        if (packet.cmd == TLIMCmd.AUTH_KICK) {
            if (handlingKick) return
            handlingKick = true
            log("收到账号被踢下线通知 (cmd=1005)，禁止自动重连并断开")
            isManuallyDisconnected = true
            awaitingTokenRefresh = false
            tokenRefreshGeneration++
            stopHeartbeatTimer()
            stopReconnectTimer()
            internalDisconnect()
            postForCurrentLogin {
                delegate?.onSocketReceivePacket(packet)
            }
            return
        }

        // 2. 鉴权应答
        if (packet.cmd == TLIMCmd.AUTH_ACK) {
            var authReq: PendingRequest? = null
            if (packet.seq.isNotEmpty() && pendingRequests[packet.seq]?.packet?.cmd == TLIMCmd.AUTH) {
                authReq = pendingRequests.remove(packet.seq)
                authReq?.timeoutFuture?.cancel(false)
            }

            if (packet.code == TLIMError.SUCCESS) {
                updateState(TLIMSocketState.AUTHED)
                reconnectAttempts = 0
                didRefreshToken = false
                hasFatalAuthFailure = false
                startHeartbeatTimer()

                authReq?.responseBlock?.let { cb ->
                    postToMain { cb(true, packet, null) }
                }

                flushUnauthedPacketQueue()

                val curDeviceToken = cachedDeviceToken
                val curPushChannel = cachedPushChannel
                if ((!curDeviceToken.isNullOrEmpty() && curDeviceToken != authSentDeviceToken) ||
                    curPushChannel != authSentPushChannel) {
                    sendAuthPacket()
                }
            } else if ((packet.code == TLIMError.AUTH_FAIL || packet.code == TLIMError.UNAUTHORIZED) && !didRefreshToken) {
                authReq?.responseBlock?.let { cb ->
                    postToMain { cb(false, packet, packet.msg ?: "鉴权失败") }
                }
                didRefreshToken = true
                awaitingTokenRefresh = true
                val refreshGen = ++tokenRefreshGeneration
                log("鉴权失败 code=${packet.code}，触发外部 Token 刷新...")
                postForCurrentLogin {
                    val d = delegate
                    if (d != null) {
                        d.onSocketRequireTokenRefresh { refreshSuccess, newToken ->
                            socketExecutor.execute {
                                if (refreshGen != tokenRefreshGeneration || isManuallyDisconnected) return@execute
                                if (refreshSuccess && !newToken.isNullOrEmpty() && newToken != token) {
                                    log("Token 刷新成功，更新凭据并重连")
                                    hasFatalAuthFailure = false
                                    token = newToken
                                    internalDisconnect()
                                    awaitingTokenRefresh = false
                                    if (!suspendedForBackground) internalConnect()
                                } else {
                                    awaitingTokenRefresh = false
                                    hasFatalAuthFailure = true
                                    stopReconnectTimer()
                                    failAllUnauthedPackets("Token 刷新失败")
                                    internalDisconnect()
                                    notifyAuthFailure(packet.code, "消息服务鉴权失败，请重新登录")
                                }
                            }
                        }
                    } else {
                        socketExecutor.execute {
                            if (refreshGen != tokenRefreshGeneration) return@execute
                            awaitingTokenRefresh = false
                            hasFatalAuthFailure = true
                            stopReconnectTimer()
                            failAllUnauthedPackets(packet.msg ?: "鉴权失败")
                            internalDisconnect()
                            notifyAuthFailure(packet.code, packet.msg ?: "鉴权失败")
                        }
                    }
                }
            } else {
                authReq?.responseBlock?.let { cb ->
                    postToMain { cb(false, packet, packet.msg ?: "鉴权失败") }
                }
                failAllUnauthedPackets(packet.msg ?: "鉴权失败")
                if (packet.code in 500..599 || packet.code < 0) {
                    handleDisconnectOccurred()
                } else {
                    hasFatalAuthFailure = true
                    stopReconnectTimer()
                    internalDisconnect()
                    notifyAuthFailure(packet.code, packet.msg ?: "消息服务鉴权失败，请重新登录")
                }
            }
            return
        }

        // 3. 请求应答 (ACK) 精确匹配：seq 一致且 cmd == request.cmd + 1，只消费一次
        val matched = if (packet.seq.isNotEmpty()) pendingRequests[packet.seq] else null
        if (matched != null && packet.cmd.code == matched.packet.cmd.code + 1) {
            pendingRequests.remove(packet.seq)
            matched.timeoutFuture?.cancel(false)
            val isSuccess = packet.code == TLIMError.SUCCESS
            val errorMsg = if (isSuccess) null else (packet.msg ?: "请求处理失败")
            matched.responseBlock?.let { cb ->
                postToMain { cb(isSuccess, packet, errorMsg) }
            }
            return
        }

        // 4. 普通下行推送包派发给业务层
        postForCurrentLogin {
            if (generation != sessionGeneration) return@postForCurrentLogin
            delegate?.onSocketReceivePacket(packet)
        }
    }

    private fun flushUnauthedPacketQueue() {
        val queued = ArrayList(unauthedPacketQueue)
        unauthedPacketQueue.clear()
        for (req in queued) {
            req.timeoutFuture?.cancel(false)
            internalSendPacketDirectly(req.packet, req.responseBlock)
        }
    }

    private fun failAllUnauthedPackets(errorMsg: String) {
        val queued = ArrayList(unauthedPacketQueue)
        unauthedPacketQueue.clear()
        for (req in queued) {
            req.timeoutFuture?.cancel(false)
            req.responseBlock?.let { cb ->
                postToMain { cb(false, null, errorMsg) }
            }
        }
    }

    private fun notifyAuthFailure(code: Int, message: String?) {
        val failureGen = sessionGeneration
        postForCurrentLogin {
            if (failureGen != sessionGeneration) return@postForCurrentLogin
            delegate?.onSocketAuthFailed(code, message)
        }
    }

    private fun startHeartbeatTimer() {
        stopHeartbeatTimer()
        val gen = heartbeatGeneration
        heartbeatFuture = socketExecutor.scheduleWithFixedDelay({
            if (gen != heartbeatGeneration || !isAuthed) return@scheduleWithFixedDelay
            sendHeartbeat()
        }, HEARTBEAT_INTERVAL_SECONDS, HEARTBEAT_INTERVAL_SECONDS, TimeUnit.SECONDS)
    }

    private fun stopHeartbeatTimer() {
        heartbeatGeneration++
        heartbeatProbeGeneration++
        awaitingHeartbeat = false
        heartbeatFuture?.cancel(false)
        heartbeatFuture = null
        heartbeatProbeFuture?.cancel(false)
        heartbeatProbeFuture = null
    }

    private fun sendHeartbeat() {
        if (!isAuthed) return
        val nowMs = System.currentTimeMillis()
        if (awaitingHeartbeat) {
            if (nowMs - heartbeatSentAtMs < HEARTBEAT_TIMEOUT_SECONDS * 1000L) return
            handleDisconnectOccurred()
            return
        }
        awaitingHeartbeat = true
        heartbeatSentAtMs = nowMs
        val probeGen = ++heartbeatProbeGeneration
        val connGen = sessionGeneration

        val pingData = JSONObject().apply { put("uid", userId) }
        val ping = TLIMPacket.create(TLIMCmd.HEARTBEAT, null, pingData)
        internalSendPacketDirectly(ping, null)

        heartbeatProbeFuture?.cancel(false)
        heartbeatProbeFuture = socketExecutor.schedule({
            if (probeGen != heartbeatProbeGeneration || connGen != sessionGeneration) return@schedule
            if (awaitingHeartbeat && isAuthed) {
                log("心跳应答超时 (${HEARTBEAT_TIMEOUT_SECONDS}s)，判定半开连接并重连")
                handleDisconnectOccurred()
            }
        }, HEARTBEAT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    private fun handleDisconnectOccurred() {
        internalDisconnect()
        if (!isManuallyDisconnected && !hasFatalAuthFailure && !suspendedForBackground && !awaitingTokenRefresh) {
            scheduleReconnect()
        }
    }

    private fun scheduleReconnect() {
        stopReconnectTimer()
        val gen = reconnectGeneration
        reconnectScheduled = true
        val exp = reconnectAttempts.coerceAtMost(5)
        val delay = (1 shl exp).coerceAtMost(MAX_RECONNECT_DELAY_SECONDS)
        reconnectAttempts = (reconnectAttempts + 1).coerceAtMost(5)
        val jitter = ThreadLocalRandom.current().nextInt(0, 3)

        reconnectFuture = socketExecutor.schedule({
            if (gen != reconnectGeneration) return@schedule
            reconnectScheduled = false
            if (!isManuallyDisconnected && !hasFatalAuthFailure && !suspendedForBackground &&
                !awaitingTokenRefresh && state == TLIMSocketState.DISCONNECTED
            ) {
                internalConnect()
            }
        }, (delay + jitter).toLong(), TimeUnit.SECONDS)
    }

    private fun stopReconnectTimer() {
        reconnectGeneration++
        reconnectScheduled = false
        reconnectFuture?.cancel(false)
        reconnectFuture = null
    }

    private fun updateState(newState: TLIMSocketState) {
        if (state != newState) {
            state = newState
            postForCurrentLogin {
                delegate?.onSocketStateChanged(newState)
            }
        }
    }

    private fun registerAppLifecycleObserver() {
        mainHandler.post {
            try {
                ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
                    override fun onStart(owner: LifecycleOwner) {
                        onAppForeground()
                    }

                    override fun onStop(owner: LifecycleOwner) {
                        onAppBackground()
                    }
                })
            } catch (_: Throwable) {
                // 非 UI 进程或单元测试环境下忽略
            }
        }
    }

    fun onAppForeground() {
        socketExecutor.execute {
            backgroundGeneration++
            backgroundSuspendFuture?.cancel(false)
            backgroundSuspendFuture = null
            suspendedForBackground = false
            if (!isManuallyDisconnected && !hasFatalAuthFailure && !awaitingTokenRefresh &&
                userId.isNotEmpty() && state == TLIMSocketState.DISCONNECTED
            ) {
                log("应用回到前台，立即发起重连...")
                reconnectAttempts = 0
                stopReconnectTimer()
                internalConnect()
            } else if (state == TLIMSocketState.AUTHED) {
                sendHeartbeat()
            }
        }
    }

    fun onAppBackground() {
        socketExecutor.execute {
            val gen = ++backgroundGeneration
            backgroundSuspendFuture?.cancel(false)
            if (!options.disconnectInBackground) return@execute
            backgroundSuspendFuture = socketExecutor.schedule({
                if (gen != backgroundGeneration || !options.disconnectInBackground) return@schedule
                if (isManuallyDisconnected || suspendedForBackground) return@schedule
                log("应用进入后台，主动断开长连接以便离线消息走推送通道")
                suspendedForBackground = true
                stopReconnectTimer()
                internalDisconnect()
            }, BACKGROUND_GRACE_SECONDS, TimeUnit.SECONDS)
        }
    }

    private fun startNetworkMonitor() {
        try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val caps = cm.getNetworkCapabilities(network)
                    val wifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
                    val cellular = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
                    socketExecutor.execute {
                        handleNetworkChange(available = true, usesWifi = wifi, usesCellular = cellular)
                    }
                }

                override fun onLost(network: Network) {
                    socketExecutor.execute {
                        handleNetworkChange(available = false, usesWifi = false, usesCellular = false)
                    }
                }
            }
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, callback)
            networkCallback = callback
        } catch (_: Throwable) {
            // 缺少权限或测试环境跳过
        }
    }

    private fun handleNetworkChange(available: Boolean, usesWifi: Boolean, usesCellular: Boolean) {
        val hadState = hasReceivedNetworkState
        val wasAvailable = lastNetworkAvailable
        val interfaceChanged = hadState && (usesWifi != lastUsesWifi || usesCellular != lastUsesCellular)
        hasReceivedNetworkState = true
        lastNetworkAvailable = available
        lastUsesWifi = usesWifi
        lastUsesCellular = usesCellular

        if (!hadState || !available) return
        if (isManuallyDisconnected || hasFatalAuthFailure || suspendedForBackground ||
            awaitingTokenRefresh || userId.isEmpty()
        ) {
            return
        }

        if ((!wasAvailable || interfaceChanged) && state == TLIMSocketState.DISCONNECTED) {
            log("网络恢复/切换，重置退避并立即重连...")
            reconnectAttempts = 0
            stopReconnectTimer()
            internalConnect()
        } else if ((!wasAvailable || interfaceChanged) &&
            (state == TLIMSocketState.CONNECTING || state == TLIMSocketState.CONNECTED)
        ) {
            log("网络切换，中止在途握手并在新链路重连...")
            internalDisconnect()
            reconnectAttempts = 0
            stopReconnectTimer()
            internalConnect()
        } else if ((!wasAvailable || interfaceChanged) && state == TLIMSocketState.AUTHED) {
            log("网络切换，发送心跳探测当前链路...")
            sendHeartbeat()
        }
    }

    private fun postForCurrentLogin(block: () -> Unit) {
        val generation = loginGeneration
        postToMain {
            if (generation == requestedLoginGeneration.get()) block()
        }
    }

    private fun postToMain(block: () -> Unit) {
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

    companion object {
        private const val TAG = "TLIMSocket"
        private const val PREFS_NAME = "tlim_socket_prefs"
        private const val KEY_CACHED_DEVICE_TOKEN = "tlim_cached_device_token"
        private const val KEY_CACHED_PUSH_CHANNEL = "tlim_cached_push_channel"
        private const val HEARTBEAT_INTERVAL_SECONDS = 20L
        private const val HEARTBEAT_TIMEOUT_SECONDS = 8L
        private const val PACKET_TIMEOUT_SECONDS = 8L
        private const val MAX_RECONNECT_DELAY_SECONDS = 30
        private const val BACKGROUND_GRACE_SECONDS = 3L
    }
}
