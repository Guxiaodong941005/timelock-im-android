package com.timelock.im.sdk

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.timelock.im.sdk.listener.TLIMConnectionListener
import com.timelock.im.sdk.manager.TLIMChatManager
import com.timelock.im.sdk.manager.TLIMMediaHelper
import com.timelock.im.sdk.manager.TLIMUserInfoManager
import com.timelock.im.sdk.model.TLIMCmd
import com.timelock.im.sdk.model.TLIMPacket
import com.timelock.im.sdk.network.TLIMMediaUploader
import com.timelock.im.sdk.network.TLIMRestClient
import com.timelock.im.sdk.network.TLIMSocketClient
import com.timelock.im.sdk.network.TLIMSocketClientDelegate
import com.timelock.im.sdk.network.TLIMSocketState
import com.timelock.im.sdk.storage.TLIMDatabaseManager
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * TimeLock 自研 IM Android SDK 全局入口单例（完全对标环信官方 Android `EMClient` 风格）。
 *
 * 使用示例：
 * ```kotlin
 * TLIMClient.getInstance().init(applicationContext, TLIMOptions(baseUrl = "..."))
 * TLIMClient.getInstance().loginAndWaitForAuth(userId, token, nickname, callback)
 * TLIMClient.getInstance().chatManager().sendTextMessage("Hello", peerUserId)
 * ```
 */
class TLIMClient private constructor() : TLIMSocketClientDelegate {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val connectionListeners = CopyOnWriteArraySet<TLIMConnectionListener>()

    @Volatile
    var isSdkInited: Boolean = false
        private set

    private lateinit var appContext: Context
    private lateinit var options: TLIMOptions
    private lateinit var restClient: TLIMRestClient
    private lateinit var mediaUploader: TLIMMediaUploader
    private lateinit var socketClient: TLIMSocketClient
    private lateinit var databaseManager: TLIMDatabaseManager
    private lateinit var userInfoManager: TLIMUserInfoManager
    private lateinit var chatManager: TLIMChatManager

    @Volatile
    var currentUser: String? = null
        private set

    @Volatile
    private var currentToken: String? = null

    @Volatile
    private var isRefreshingToken = false

    private data class PendingLogin(
        val userId: String,
        val token: String,
        val nickname: String,
        val callback: TLIMCallback
    )

    private var pendingLogin: PendingLogin? = null
    private val loginTimeout = Runnable {
        failPendingLogin(TLIMError.REQUEST_TIMEOUT, "消息服务鉴权超时，请重试")
    }

    val isLoggedIn: Boolean
        get() = !currentUser.isNullOrEmpty()

    val isConnected: Boolean
        get() = isSdkInited && socketClient.isConnected

    val isAuthed: Boolean
        get() = isSdkInited && socketClient.isAuthed

    val socketState: TLIMSocketState
        get() = if (isSdkInited) socketClient.state else TLIMSocketState.DISCONNECTED

    /**
     * 初始化 SDK（需在 Application.onCreate 中调用，对标 `EMClient.getInstance().init(context, options)`）。
     */
    @Synchronized
    @JvmOverloads
    fun init(context: Context, options: TLIMOptions = TLIMOptions()) {
        if (isSdkInited) {
            updateOptions(options)
            return
        }
        this.appContext = context.applicationContext
        this.options = options
        this.restClient = TLIMRestClient(options)
        this.mediaUploader = TLIMMediaUploader(restClient)
        this.socketClient = TLIMSocketClient(appContext, options).apply {
            delegate = this@TLIMClient
        }
        this.databaseManager = TLIMDatabaseManager(appContext)
        this.userInfoManager = TLIMUserInfoManager(appContext, restClient)
        this.chatManager = TLIMChatManager(
            context = appContext,
            options = options,
            socketClient = socketClient,
            restClient = restClient,
            mediaUploader = mediaUploader,
            databaseManager = databaseManager,
            userInfoManager = userInfoManager
        )
        this.isSdkInited = true
    }

    /**
     * 运行期切换服务器环境或自定义 WebSocket 地址（例如测试服/正式服切换）。
     */
    @Synchronized
    fun updateOptions(newOptions: TLIMOptions) {
        ensureInited()
        this.options = newOptions
        restClient.updateOptions(newOptions)
        socketClient.updateOptions(newOptions)
        chatManager.updateOptions(newOptions)
    }

    fun getOptions(): TLIMOptions {
        ensureInited()
        return options
    }

    /**
     * 获取聊天消息管理器（对标 `EMClient.getInstance().chatManager()`）。
     */
    fun chatManager(): TLIMChatManager {
        ensureInited()
        return chatManager
    }

    /**
     * 获取用户资料管理器（对标 `EMClient.getInstance().userInfoManager()`）。
     */
    fun userInfoManager(): TLIMUserInfoManager {
        ensureInited()
        return userInfoManager
    }

    /**
     * 获取内部复用的 REST 客户端（方便宿主与 Demo 复用统一 Header 和 AES 解密能力）。
     */
    fun restClient(): TLIMRestClient {
        ensureInited()
        return restClient
    }

    /** 凭据未经宿主验证时使用。仅在本次 WebSocket 鉴权成功后打开用户库、绑定资料和 REST 凭据。 */
    fun loginAndWaitForAuth(userId: String, token: String, nickname: String, callback: TLIMCallback) {
        ensureInited()
        runOnMain {
            if (userId.isBlank() || token.isBlank() || !options.enableSelfIM) {
                callback.onError(TLIMError.BAD_REQUEST, "请检查登录信息和 IM 配置")
                return@runOnMain
            }
            if (pendingLogin != null || isLoggedIn) {
                callback.onError(TLIMError.BAD_REQUEST, "请先退出当前登录")
                return@runOnMain
            }
            pendingLogin = PendingLogin(userId, token, nickname, callback)
            mainHandler.postDelayed(loginTimeout, 20_000L)
            socketClient.connect(options.resolveWebSocketUrl(), token, userId)
        }
    }

    private fun takePendingLogin(): PendingLogin? {
        val login = pendingLogin ?: return null
        pendingLogin = null
        mainHandler.removeCallbacks(loginTimeout)
        return login
    }

    private fun failPendingLogin(code: Int, error: String) {
        val login = takePendingLogin() ?: return
        socketClient.disconnect()
        login.callback.onError(code, error)
    }

    private fun openSession(userId: String, token: String, nickname: String, avatarUrl: String, localOnly: Boolean) {
        currentUser = userId
        currentToken = token
        restClient.localOnly = localOnly
        if (!localOnly) restClient.updateCredentials(userId, token)
        databaseManager.openDatabaseForUser(userId)
        userInfoManager.bindCurrentUser(userId)
        chatManager.onUserSessionStarted(userId, nickname, avatarUrl)
    }

    /**
     * 使用宿主已经验证过的凭据登录，打开本地库后立即回调。
     * @param connectSocket false 仅用于本地演示，禁止 REST 和 WebSocket，消息只在本地保存。
     */
    @JvmOverloads
    fun login(
        userId: String,
        token: String,
        nickname: String = "",
        avatarUrl: String = "",
        connectSocket: Boolean = true,
        callback: TLIMCallback? = null
    ) {
        ensureInited()
        runOnMain {
            if (userId.isEmpty() || (connectSocket && token.isEmpty())) {
                callback?.onError(TLIMError.BAD_REQUEST, "userId 或 token 不能为空")
                return@runOnMain
            }

            if (pendingLogin != null) {
                callback?.onError(TLIMError.BAD_REQUEST, "正在验证登录信息")
                return@runOnMain
            }
            val sameUser = currentUser == userId && restClient.localOnly == !connectSocket
            val dbOpen = databaseManager.isDatabaseOpenForUser(userId)
            val wsUrl = options.resolveWebSocketUrl()

            if (sameUser && isRefreshingToken) {
                if (!dbOpen) databaseManager.openDatabaseForUser(userId)
                callback?.onSuccess()
                return@runOnMain
            }

            // 同账号同 Token 且库已打开：温和重连，不破坏活跃会话态
            if (sameUser && currentToken == token && dbOpen) {
                if (nickname.isNotEmpty()) chatManager.currentUserName = nickname
                if (avatarUrl.isNotEmpty()) chatManager.currentUserAvatar = avatarUrl
                if (connectSocket && options.enableSelfIM) {
                    socketClient.reconnectIfNeeded(wsUrl, token, userId)
                }
                callback?.onSuccess()
                return@runOnMain
            }

            // 同账号 Token 变更：更新凭据并安全重连
            if (sameUser) {
                currentToken = token
                if (connectSocket) restClient.updateCredentials(userId, token)
                if (!dbOpen) databaseManager.openDatabaseForUser(userId)
                if (nickname.isNotEmpty()) chatManager.currentUserName = nickname
                if (avatarUrl.isNotEmpty()) chatManager.currentUserAvatar = avatarUrl
                if (connectSocket && options.enableSelfIM) {
                    socketClient.updateTokenAndReconnect(wsUrl, token, userId)
                }
                chatManager.notifyTotalUnreadChanged()
                callback?.onSuccess()
                return@runOnMain
            }

            // 切换到新账号时先清理旧账号
            if (!currentUser.isNullOrEmpty()) {
                logout(null)
            }

            openSession(userId, token, nickname, avatarUrl, localOnly = !connectSocket)

            if (connectSocket && options.enableSelfIM) {
                if (options.enableDebugLog) {
                    Log.i(TAG, "[linglong-IM] REST ${options.baseUrl}  WS $wsUrl")
                }
                socketClient.connect(wsUrl, token, userId)
            }
            callback?.onSuccess()
        }
    }

    /**
     * 退出登录（对标 `EMClient.getInstance().logout(...)`）。
     */
    @JvmOverloads
    fun logout(callback: TLIMCallback? = null) {
        ensureInited()
        runOnMain {
            val pending = takePendingLogin()
            isRefreshingToken = false
            currentUser = null
            currentToken = null
            restClient.clearCredentials()
            socketClient.clearCachedDeviceToken()
            socketClient.disconnect()
            chatManager.onUserSessionStopped()
            userInfoManager.clearAll()
            databaseManager.closeDatabase()
            pending?.callback?.onError(TLIMError.SESSION_CHANGED, "登录已取消")
            callback?.onSuccess()
        }
    }

    /**
     * 彻底清除指定用户（默认当前用户）的本地 SQLite 数据库及媒体/语音/资料缓存，并按需登出（销号时调用）。
     */
    @JvmOverloads
    fun clearLocalDataAndLogout(userId: String? = null, shouldLogout: Boolean = true) {
        ensureInited()
        runOnMain {
            val targetUid = userId?.takeIf { it.isNotEmpty() } ?: currentUser
            if (shouldLogout) {
                logout(null)
            }
            if (!targetUid.isNullOrEmpty()) {
                databaseManager.deleteDatabaseFileForUser(targetUid)
                TLIMMediaHelper.clearUserCacheDirs(appContext, targetUid)
                userInfoManager.clearUserData(targetUid)
            }
        }
    }

    /**
     * 设置/更新推送 DeviceToken（如华为/小米 Token），晚于登录到达时自动在已鉴权连接上补绑。
     * 不修改已设置的推送通道；仅兼容旧调用，新接入请使用 [setDeviceToken] 双参版本。
     */
    fun setDeviceToken(deviceToken: String?) {
        ensureInited()
        socketClient.deviceToken = deviceToken
    }

    /**
     * 设置/更新推送 DeviceToken 与国内厂商推送通道。
     * 服务端按 pushChannel 路由离线推送；通道缺失时 Android 离线推送不可用。
     *
     * @param deviceToken 厂商推送 SDK 返回的 token（华为 pushToken/小米 regId/OPPO registrationId/vivo regId/荣耀 pushToken/魅族 pushId）
     * @param pushChannel 通道；宿主一般集成与设备厂商一致的推送 SDK，可参考 [TLIMPushChannel.fromManufacturer]
     */
    fun setDeviceToken(deviceToken: String?, pushChannel: TLIMPushChannel?) {
        ensureInited()
        socketClient.pushChannel = pushChannel?.wireName
        socketClient.deviceToken = deviceToken
    }

    fun addConnectionListener(listener: TLIMConnectionListener) {
        connectionListeners.add(listener)
    }

    fun removeConnectionListener(listener: TLIMConnectionListener) {
        connectionListeners.remove(listener)
    }

    // region TLIMSocketClientDelegate

    override fun onSocketStateChanged(state: TLIMSocketState) {
        if (state == TLIMSocketState.AUTHED) {
            val pending = takePendingLogin()
            if (pending != null) {
                openSession(pending.userId, pending.token, pending.nickname, "", localOnly = false)
                pending.callback.onSuccess()
            }
            if (!isLoggedIn || restClient.localOnly) return
        }
        chatManager.onSocketStateChanged(state)
        for (listener in connectionListeners) {
            listener.onSocketStateChanged(state)
            when (state) {
                TLIMSocketState.AUTHED -> listener.onConnected()
                TLIMSocketState.DISCONNECTED -> listener.onDisconnected(TLIMError.NETWORK_DISCONNECTED, "连接已断开")
                else -> Unit
            }
        }
    }

    override fun onSocketReceivePacket(packet: TLIMPacket) {
        if (packet.cmd == TLIMCmd.AUTH_KICK) {
            val reason = packet.msg?.takeIf { it.isNotEmpty() } ?: "账号已在其他设备登录"
            if (pendingLogin != null) {
                failPendingLogin(TLIMError.KICKED_BY_OTHER_DEVICE, reason)
                return
            }
            logout(null)
            for (listener in connectionListeners) {
                listener.onKickedByOtherDevice(reason)
            }
            return
        }
        chatManager.handleIncomingPacket(packet)
    }

    override fun onSocketRequireTokenRefresh(completion: (success: Boolean, newToken: String?) -> Unit) {
        val handler = options.tokenRefreshHandler
        if (handler == null) {
            completion(false, null)
            return
        }
        val userId = currentUser
        if (userId.isNullOrEmpty()) {
            completion(false, null)
            return
        }
        val oldToken = currentToken.orEmpty()
        val generation = chatManager.sessionGeneration
        isRefreshingToken = true
        val finished = AtomicBoolean(false)

        val finish: (Boolean, String?) -> Unit = { ok, token ->
            runOnMain {
                if (!finished.compareAndSet(false, true)) return@runOnMain
                if (generation != chatManager.sessionGeneration || currentUser != userId) {
                    completion(false, null)
                    return@runOnMain
                }
                isRefreshingToken = false
                if (ok && !token.isNullOrEmpty() && token != oldToken) {
                    currentToken = token
                    restClient.updateCredentials(userId, token)
                    completion(true, token)
                } else {
                    completion(false, null)
                }
            }
        }

        // 15 秒超时兜底
        mainHandler.postDelayed({ finish(false, null) }, 15_000L)
        handler.refreshToken { ok, newToken -> finish(ok, newToken) }
    }

    override fun onSocketAuthFailed(code: Int, message: String?) {
        if (pendingLogin != null) {
            failPendingLogin(code, message ?: "消息服务鉴权失败，请重新登录")
            return
        }
        if (currentUser.isNullOrEmpty()) return
        for (listener in connectionListeners) {
            listener.onTokenExpired(code, message ?: "消息服务鉴权失败，请重新登录")
        }
    }

    // endregion

    private fun ensureInited() {
        check(isSdkInited) { "TLIMClient 尚未初始化，请先在 Application 中调用 TLIMClient.getInstance().init(context, options)" }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    companion object {
        private const val TAG = "TLIMClient"

        @Volatile
        private var instance: TLIMClient? = null

        @JvmStatic
        fun getInstance(): TLIMClient {
            return instance ?: synchronized(this) {
                instance ?: TLIMClient().also { instance = it }
            }
        }
    }
}
