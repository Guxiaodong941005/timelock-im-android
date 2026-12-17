package com.timelock.im.sdk.model

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ThreadLocalRandom

/**
 * 自研 IM 消息数据模型（对标环信 EMMessage，并与 iOS TLIMMessageModel 1:1 对齐）。
 */
data class TLIMMessage(
    var msgId: String = "",
    var clientMsgId: String = "",
    var conversationId: String = "",
    var senderId: String = "",
    var senderName: String = "",
    var senderAvatar: String = "",
    var receiverId: String = "",
    var msgType: TLIMMessageType = TLIMMessageType.TEXT,
    var content: String = "",
    var mediaUrl: String? = null,
    var localPath: String? = null,
    var mediaDuration: Int = 0,
    var mediaWidth: Float = 0f,
    var mediaHeight: Float = 0f,
    var planId: String? = null,
    var planTitle: String? = null,
    var planType: String? = null,
    var planStatusDesc: String? = null,
    var ext: MutableMap<String, Any?>? = null,
    var status: TLIMMessageStatus = TLIMMessageStatus.SENDING,
    var direction: TLIMMessageDirection = TLIMMessageDirection.SEND,
    var isRead: Boolean = false,
    var isVoiceListened: Boolean = false,
    var timestamp: Long = 0L,
    var serverSeq: Long = 0L
) {
    fun isFromCurrentUser(currentUserId: String?): Boolean {
        if (!currentUserId.isNullOrEmpty() && senderId == currentUserId) {
            return true
        }
        return direction == TLIMMessageDirection.SEND
    }

    fun getExtString(key: String): String? {
        val value = ext?.get(key) ?: return null
        return value.toString().takeIf { it.isNotEmpty() }
    }

    fun setExtValue(key: String, value: Any?) {
        if (ext == null) ext = LinkedHashMap()
        if (value == null) ext?.remove(key) else ext?.put(key, value)
    }

    fun extToJsonString(): String? {
        val map = ext ?: return null
        if (map.isEmpty()) return null
        return try {
            JSONObject(map).toString()
        } catch (_: Throwable) {
            null
        }
    }

    fun formattedTimeString(): String {
        if (timestamp <= 0L) return ""
        val date = Date(timestamp)
        val msgCal = Calendar.getInstance().apply { time = date }
        val nowCal = Calendar.getInstance()

        val sameYear = msgCal.get(Calendar.YEAR) == nowCal.get(Calendar.YEAR)
        val sameDay = sameYear && msgCal.get(Calendar.DAY_OF_YEAR) == nowCal.get(Calendar.DAY_OF_YEAR)
        if (sameDay) {
            return formatWithPattern(date, "HH:mm")
        }

        val yesterdayCal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        val isYesterday = msgCal.get(Calendar.YEAR) == yesterdayCal.get(Calendar.YEAR) &&
            msgCal.get(Calendar.DAY_OF_YEAR) == yesterdayCal.get(Calendar.DAY_OF_YEAR)
        if (isYesterday) {
            return formatWithPattern(date, "昨天 HH:mm")
        }

        val pattern = if (sameYear) "MM-dd HH:mm" else "yyyy-MM-dd HH:mm"
        return formatWithPattern(date, pattern)
    }

    companion object {
        /**
         * 严格全序比较器：(timestamp, effectiveSeq, clientMsgId)，与 SQLite 分页完全一致。
         */
        @JvmField
        val STRICT_ORDER_COMPARATOR: Comparator<TLIMMessage> = Comparator { a, b ->
            if (a.timestamp != b.timestamp) {
                return@Comparator a.timestamp.compareTo(b.timestamp)
            }
            val seqA = if (a.serverSeq > 0L) a.serverSeq else Long.MAX_VALUE
            val seqB = if (b.serverSeq > 0L) b.serverSeq else Long.MAX_VALUE
            if (seqA != seqB) {
                return@Comparator seqA.compareTo(seqB)
            }
            a.clientMsgId.compareTo(b.clientMsgId)
        }

        @JvmStatic
        fun generateClientMsgId(): String {
            val ms = System.currentTimeMillis()
            val rand = ThreadLocalRandom.current().nextInt(100000, 1000000)
            return "cmsg_${ms}_$rand"
        }

        @JvmStatic
        @JvmOverloads
        fun createTextSendMessage(
            content: String,
            toUserId: String,
            senderId: String = "",
            senderName: String = "",
            senderAvatar: String = ""
        ): TLIMMessage {
            return baseSendMessage(toUserId, TLIMMessageType.TEXT, senderId, senderName, senderAvatar).apply {
                this.content = content
            }
        }

        @JvmStatic
        @JvmOverloads
        fun createImageSendMessage(
            localPath: String,
            width: Float,
            height: Float,
            toUserId: String,
            senderId: String = "",
            senderName: String = "",
            senderAvatar: String = ""
        ): TLIMMessage {
            return baseSendMessage(toUserId, TLIMMessageType.IMAGE, senderId, senderName, senderAvatar).apply {
                this.localPath = localPath
                this.content = "[图片]"
                this.mediaWidth = width
                this.mediaHeight = height
            }
        }

        @JvmStatic
        @JvmOverloads
        fun createVoiceSendMessage(
            localPath: String,
            duration: Int,
            toUserId: String,
            senderId: String = "",
            senderName: String = "",
            senderAvatar: String = ""
        ): TLIMMessage {
            val safeDuration = duration.coerceAtLeast(1)
            return baseSendMessage(toUserId, TLIMMessageType.VOICE, senderId, senderName, senderAvatar).apply {
                this.localPath = localPath
                this.mediaDuration = safeDuration
                this.content = "[语音] $safeDuration\""
            }
        }

        @JvmStatic
        @JvmOverloads
        fun createPlanCardSendMessage(
            planId: String,
            title: String,
            planType: String,
            statusDesc: String,
            toUserId: String,
            shareCode: String? = null,
            senderId: String = "",
            senderName: String = "",
            senderAvatar: String = ""
        ): TLIMMessage {
            return baseSendMessage(toUserId, TLIMMessageType.PLAN_CARD, senderId, senderName, senderAvatar).apply {
                this.planId = planId
                this.planTitle = title
                this.planType = planType
                this.planStatusDesc = statusDesc
                this.content = "[计划任务] $title"
                if (!shareCode.isNullOrEmpty()) {
                    setExtValue("shareCode", shareCode)
                }
            }
        }

        @JvmStatic
        fun summaryForMessageType(msgType: TLIMMessageType, content: String?): String {
            return when (msgType) {
                TLIMMessageType.REVOKED -> "[消息已撤回]"
                TLIMMessageType.IMAGE -> "[图片]"
                TLIMMessageType.VOICE -> "[语音]"
                TLIMMessageType.VIDEO -> "[视频]"
                TLIMMessageType.PLAN_CARD -> "[锁计划]"
                TLIMMessageType.SYSTEM -> if (!content.isNullOrEmpty()) content else "[系统通知]"
                TLIMMessageType.TEXT -> content ?: ""
            }
        }

        @JvmStatic
        fun parseFromJson(json: JSONObject?, currentUserId: String): TLIMMessage? {
            if (json == null || currentUserId.isEmpty()) return null
            if (json.has("\$ref") && json.length() == 1) return null

            val msgId = optCleanString(json, "msgId")
            val rawClientMsgId = optCleanString(json, "clientMsgId")
            val clientMsgId = if (rawClientMsgId.isNotEmpty()) rawClientMsgId else msgId
            val senderId = optCleanString(json, "senderId")
            val receiverId = optCleanString(json, "receiverId")

            if (senderId.isEmpty() || receiverId.isEmpty()) return null
            if (senderId != currentUserId && receiverId != currentUserId) return null
            if (clientMsgId.isEmpty()) return null

            val isFromMe = senderId == currentUserId
            val direction = if (isFromMe) TLIMMessageDirection.SEND else TLIMMessageDirection.RECEIVE
            val conversationId = if (isFromMe) receiverId else senderId

            val ts = optCleanLong(json, "timestamp").takeIf { it > 0L }
                ?: optCleanLong(json, "createdAt").takeIf { it > 0L }
                ?: System.currentTimeMillis()

            val extObj = json.optJSONObject("ext")
            val extMap = extObj?.let { jsonObjectToMap(it) }

            return TLIMMessage(
                msgId = msgId,
                clientMsgId = clientMsgId,
                conversationId = conversationId,
                senderId = senderId,
                senderName = optCleanString(json, "senderName"),
                senderAvatar = optCleanString(json, "senderAvatar"),
                receiverId = receiverId,
                msgType = TLIMMessageType.fromValue(optCleanInt(json, "msgType", TLIMMessageType.TEXT.value)),
                content = optCleanString(json, "content"),
                mediaUrl = optCleanString(json, "mediaUrl").ifEmpty { null },
                mediaDuration = optCleanInt(json, "mediaDuration", 0),
                mediaWidth = optCleanDouble(json, "mediaWidth").toFloat(),
                mediaHeight = optCleanDouble(json, "mediaHeight").toFloat(),
                planId = optCleanString(json, "planId").ifEmpty { null },
                planTitle = optCleanString(json, "planTitle").ifEmpty { null },
                planType = optCleanString(json, "planType").ifEmpty { null },
                planStatusDesc = optCleanString(json, "planStatusDesc").ifEmpty { null },
                ext = extMap,
                status = TLIMMessageStatus.SUCCESS,
                direction = direction,
                isRead = optCleanBoolean(json, "isRead"),
                isVoiceListened = isFromMe,
                timestamp = ts,
                serverSeq = optCleanLong(json, "serverSeq")
            )
        }

        @JvmStatic
        fun parseExtJson(extJson: String?): MutableMap<String, Any?>? {
            if (extJson.isNullOrBlank()) return null
            return try {
                jsonObjectToMap(JSONObject(extJson))
            } catch (_: Throwable) {
                null
            }
        }

        private fun baseSendMessage(
            receiverId: String,
            msgType: TLIMMessageType,
            senderId: String,
            senderName: String,
            senderAvatar: String
        ): TLIMMessage {
            return TLIMMessage(
                clientMsgId = generateClientMsgId(),
                conversationId = receiverId,
                senderId = senderId,
                senderName = senderName,
                senderAvatar = senderAvatar,
                receiverId = receiverId,
                msgType = msgType,
                status = TLIMMessageStatus.SENDING,
                direction = TLIMMessageDirection.SEND,
                isRead = true,
                isVoiceListened = true,
                timestamp = System.currentTimeMillis()
            )
        }

        private fun jsonObjectToMap(obj: JSONObject): MutableMap<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.opt(k)
                if (v != null && v !== JSONObject.NULL) {
                    map[k] = v
                }
            }
            return map
        }

        private fun optCleanString(obj: JSONObject, key: String): String {
            if (!obj.has(key) || obj.isNull(key)) return ""
            val v = obj.opt(key)
            return when (v) {
                is String -> v
                is Number, is Boolean -> v.toString()
                else -> ""
            }
        }

        private fun optCleanInt(obj: JSONObject, key: String, fallback: Int): Int {
            if (!obj.has(key) || obj.isNull(key)) return fallback
            val v = obj.opt(key)
            return when (v) {
                is Number -> v.toInt()
                is String -> v.toIntOrNull() ?: fallback
                else -> fallback
            }
        }

        private fun optCleanLong(obj: JSONObject, key: String): Long {
            if (!obj.has(key) || obj.isNull(key)) return 0L
            val v = obj.opt(key)
            return when (v) {
                is Number -> v.toLong()
                is String -> v.toLongOrNull() ?: 0L
                else -> 0L
            }
        }

        private fun optCleanDouble(obj: JSONObject, key: String): Double {
            if (!obj.has(key) || obj.isNull(key)) return 0.0
            val v = obj.opt(key)
            return when (v) {
                is Number -> v.toDouble()
                is String -> v.toDoubleOrNull() ?: 0.0
                else -> 0.0
            }
        }

        private fun optCleanBoolean(obj: JSONObject, key: String): Boolean {
            if (!obj.has(key) || obj.isNull(key)) return false
            val v = obj.opt(key)
            return when (v) {
                is Boolean -> v
                is Number -> v.toInt() != 0
                is String -> v.equals("true", ignoreCase = true) || v == "1"
                else -> false
            }
        }

        private fun formatWithPattern(date: Date, pattern: String): String {
            return SimpleDateFormat(pattern, Locale.CHINA).format(date)
        }
    }
}
