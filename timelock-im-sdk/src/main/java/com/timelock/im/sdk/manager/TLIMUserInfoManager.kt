package com.timelock.im.sdk.manager

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.timelock.im.sdk.model.TLIMConversation
import com.timelock.im.sdk.model.TLIMUserInfo
import com.timelock.im.sdk.network.TLIMRestClient
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 用户资料管理器（对标环信 EMUserInfoManager + iOS UserInfoStore）。
 * 支持本地持久化缓存、600s 成功 TTL、300s 失败冷却、切号代次隔离与静默拉取。
 */
class TLIMUserInfoManager(
    context: Context,
    private val restClient: TLIMRestClient
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private val memoryCache = ConcurrentHashMap<String, TLIMUserInfo>()
    private val pendingIds = HashSet<String>()
    private val successTimestamps = HashMap<String, Long>()
    private val failedTimestamps = HashMap<String, Long>()
    private val listeners = CopyOnWriteArraySet<OnUserInfoUpdateListener>()

    private var activeUserId: String? = null
    private var generation: Long = 0L

    fun interface OnUserInfoUpdateListener {
        fun onUserInfoUpdated(userInfo: TLIMUserInfo)
    }

    fun addUpdateListener(listener: OnUserInfoUpdateListener) {
        listeners.add(listener)
    }

    fun removeUpdateListener(listener: OnUserInfoUpdateListener) {
        listeners.remove(listener)
    }

    fun bindCurrentUser(userId: String) {
        synchronized(lock) {
            if (activeUserId == userId) return
            resetCacheLocked(userId)
            loadFromPrefs(userId)
        }
    }

    fun clearAll() {
        synchronized(lock) { resetCacheLocked(null) }
    }

    internal fun clearUserData(userId: String) {
        if (userId.isEmpty()) return
        synchronized(lock) {
            if (activeUserId == userId) resetCacheLocked(userId)
            appContext.getSharedPreferences(prefsNameForUser(userId), Context.MODE_PRIVATE)
                .edit().clear().apply()
        }
    }

    private fun resetCacheLocked(userId: String?) {
        generation++
        activeUserId = userId
        memoryCache.clear()
        pendingIds.clear()
        successTimestamps.clear()
        failedTimestamps.clear()
    }

    fun getUserInfo(userId: String?): TLIMUserInfo? {
        if (userId.isNullOrEmpty()) return null
        if (TLIMConversation.isSystemConversationId(userId)) {
            return TLIMUserInfo(userId = userId, nickname = "系统通知")
        }
        return memoryCache[userId]
    }

    fun putUserInfo(userInfo: TLIMUserInfo) {
        if (userInfo.userId.isEmpty()) return
        synchronized(lock) { putUserInfoLocked(userInfo) }
    }

    private fun putUserInfoLocked(userInfo: TLIMUserInfo) {
        val existing = memoryCache.put(userInfo.userId, userInfo)
        persistUserInfo(userInfo)
        val changed = existing == null ||
            existing.nickname != userInfo.nickname ||
            existing.avatarUrl != userInfo.avatarUrl ||
            existing.vipType != userInfo.vipType ||
            existing.isStarFriend != userInfo.isStarFriend
        if (changed) {
            notifyListeners(userInfo, generation)
        }
    }

    fun fetchUserInfosFromServer(userIds: Collection<String>) {
        if (restClient.localOnly) return
        val now = System.currentTimeMillis()
        for (userId in userIds) {
            if (userId.isEmpty() || TLIMConversation.isSystemConversationId(userId)) continue
            var currentGen = 0L
            var shouldFetch = false
            synchronized(lock) {
                currentGen = generation
                val lastSuccess = successTimestamps[userId] ?: 0L
                val isFresh = lastSuccess > 0L && (now - lastSuccess) < SUCCESS_TTL_MS
                val lastFail = failedTimestamps[userId] ?: 0L
                val inCooldown = lastFail > 0L && (now - lastFail) < FAILED_COOLDOWN_MS
                if (!isFresh && !inCooldown && !pendingIds.contains(userId)) {
                    pendingIds.add(userId)
                    shouldFetch = true
                }
            }
            if (!shouldFetch) continue

            restClient.postJson(
                pathOrUrl = PATH_USER_INFO,
                params = mapOf("userId" to userId)
            ) { success, _, data, _ ->
                val dataObj = data as? JSONObject
                val parsed = if (success && dataObj != null) parseUserInfo(dataObj, userId) else null
                synchronized(lock) {
                    if (currentGen != generation) return@synchronized
                    pendingIds.remove(userId)
                    if (parsed != null) {
                        successTimestamps[userId] = System.currentTimeMillis()
                        failedTimestamps.remove(userId)
                        putUserInfoLocked(parsed)
                    } else {
                        failedTimestamps[userId] = System.currentTimeMillis()
                    }
                }
            }
        }
    }

    private fun parseUserInfo(obj: JSONObject, fallbackUserId: String): TLIMUserInfo {
        val uid = obj.optString("userId").ifEmpty { fallbackUserId }
        val rawVipType = obj.optString("vipType")
        val vipFlag = obj.optString("vipFlag")
        val vipDays = obj.optInt("vipDays", 0)
        val vipType = when {
            rawVipType == TLIMUserInfo.VIP_NORMAL || rawVipType == TLIMUserInfo.VIP_SUPER -> rawVipType
            vipFlag == "1" || vipDays > 0 -> TLIMUserInfo.VIP_NORMAL
            else -> TLIMUserInfo.VIP_NONE
        }
        val starFlag = obj.optString("starFlag")
        return TLIMUserInfo(
            userId = uid,
            nickname = obj.optString("userName").ifEmpty { obj.optString("nickname") },
            avatarUrl = obj.optString("headImg").ifEmpty { obj.optString("avatarUrl") },
            phone = obj.optString("phone"),
            birth = obj.optString("birth"),
            gender = obj.optInt("gender", 0),
            vipType = vipType,
            isStarFriend = starFlag == "1"
        )
    }

    private fun prefsNameForUser(userId: String): String {
        val safe = userId.replace(Regex("[^A-Za-z0-9]"), "_").ifEmpty { "anonymous" }
        return "tlim_userinfo_$safe"
    }

    private fun loadFromPrefs(userId: String) {
        try {
            val prefs = appContext.getSharedPreferences(prefsNameForUser(userId), Context.MODE_PRIVATE)
            for ((k, v) in prefs.all) {
                val raw = v as? String ?: continue
                val obj = JSONObject(raw)
                val info = TLIMUserInfo(
                    userId = obj.optString("userId", k),
                    nickname = obj.optString("nickname"),
                    avatarUrl = obj.optString("avatarUrl"),
                    phone = obj.optString("phone"),
                    birth = obj.optString("birth"),
                    gender = obj.optInt("gender", 0),
                    vipType = obj.optString("vipType", TLIMUserInfo.VIP_NONE),
                    isStarFriend = obj.optBoolean("isStarFriend", false)
                )
                if (info.userId.isNotEmpty()) {
                    memoryCache[info.userId] = info
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun persistUserInfo(info: TLIMUserInfo) {
        val uid = activeUserId ?: return
        try {
            val prefs = appContext.getSharedPreferences(prefsNameForUser(uid), Context.MODE_PRIVATE)
            val json = JSONObject().apply {
                put("userId", info.userId)
                put("nickname", info.nickname)
                put("avatarUrl", info.avatarUrl)
                put("phone", info.phone)
                put("birth", info.birth)
                put("gender", info.gender)
                put("vipType", info.vipType)
                put("isStarFriend", info.isStarFriend)
            }
            prefs.edit().putString(info.userId, json.toString()).apply()
        } catch (_: Throwable) {
        }
    }

    private fun notifyListeners(info: TLIMUserInfo, requestGeneration: Long) {
        mainHandler.post {
            if (synchronized(lock) { requestGeneration != generation }) return@post
            for (listener in listeners) {
                listener.onUserInfoUpdated(info)
            }
        }
    }

    companion object {
        const val PATH_USER_INFO = "/server/user-manage/user-info"
        private const val SUCCESS_TTL_MS = 600_000L
        private const val FAILED_COOLDOWN_MS = 300_000L
    }
}
