package com.timelock.im.sdk.model

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 自研 IM 通信协议命令字（与 iOS TLIMProtocol.h 1:1 严格一致）。
 */
enum class TLIMCmd(val code: Int) {
    UNKNOWN(0),

    // 连接与鉴权
    AUTH(1001),
    AUTH_ACK(1002),
    HEARTBEAT(1003),
    HEARTBEAT_ACK(1004),
    AUTH_KICK(1005),

    // 消息收发
    MSG_SEND(2001),
    MSG_SEND_ACK(2002),
    MSG_PUSH(2003),
    MSG_PUSH_ACK(2004),
    MSG_READ(2005),
    MSG_READ_ACK(2006),
    MSG_REVOKE(2007),
    MSG_REVOKE_ACK(2008),
    MSG_READ_NOTIFY(2009),

    // 离线同步
    SYNC_PULL(3001),
    SYNC_PULL_ACK(3002);

    companion object {
        @JvmStatic
        fun fromCode(code: Int): TLIMCmd {
            return entries.firstOrNull { it.code == code } ?: UNKNOWN
        }
    }
}

/**
 * 消息类型（与服务端及 iOS TLIMMessageType 一致）。
 */
enum class TLIMMessageType(val value: Int) {
    TEXT(1),
    IMAGE(2),
    VOICE(3),
    VIDEO(4),
    PLAN_CARD(5),
    SYSTEM(6),
    REVOKED(7);

    companion object {
        @JvmStatic
        fun fromValue(value: Int): TLIMMessageType {
            return entries.firstOrNull { it.value == value } ?: TEXT
        }
    }
}

/**
 * 消息发送状态（与 iOS TLIMMessageStatus 一致）。
 */
enum class TLIMMessageStatus(val value: Int) {
    SENDING(0),
    SUCCESS(1),
    FAILED(2);

    companion object {
        @JvmStatic
        fun fromValue(value: Int): TLIMMessageStatus {
            return entries.firstOrNull { it.value == value } ?: SENDING
        }
    }
}

/**
 * 消息方向（与 iOS TLIMMessageDirection 一致）。
 */
enum class TLIMMessageDirection(val value: Int) {
    SEND(0),
    RECEIVE(1);

    companion object {
        @JvmStatic
        fun fromValue(value: Int): TLIMMessageDirection {
            return entries.firstOrNull { it.value == value } ?: RECEIVE
        }
    }
}

/**
 * 会话类型（与 iOS TLIMConversationType 一致）。
 */
enum class TLIMConversationType(val value: Int) {
    SINGLE(1),
    SYSTEM(2);

    companion object {
        @JvmStatic
        fun fromValue(value: Int): TLIMConversationType {
            return entries.firstOrNull { it.value == value } ?: SINGLE
        }
    }
}

/**
 * WebSocket 业务协议数据包（与 iOS TLIMPacket 完全兼容）。
 */
data class TLIMPacket(
    val cmd: TLIMCmd,
    val seq: String,
    val code: Int = 0,
    val msg: String? = null,
    val data: Any? = null
) {
    fun dataAsJsonObject(): JSONObject? = data as? JSONObject

    fun dataAsJsonArray(): JSONArray? = data as? JSONArray

    fun toJsonString(): String? {
        return try {
            val json = JSONObject()
            json.put("cmd", cmd.code)
            json.put("seq", seq)
            json.put("code", code)
            if (msg != null) {
                json.put("msg", msg)
            }
            if (data != null) {
                json.put("data", data)
            }
            json.toString()
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        @JvmStatic
        @JvmOverloads
        fun create(cmd: TLIMCmd, seq: String? = null, data: Any? = null): TLIMPacket {
            val resolvedSeq = if (!seq.isNullOrEmpty()) seq else UUID.randomUUID().toString()
            return TLIMPacket(cmd = cmd, seq = resolvedSeq, code = 0, msg = null, data = data)
        }

        @JvmStatic
        fun fromJsonString(jsonString: String?): TLIMPacket? {
            if (jsonString.isNullOrBlank()) return null
            return try {
                val obj = JSONObject(jsonString)
                fromJsonObject(obj)
            } catch (_: Throwable) {
                null
            }
        }

        @JvmStatic
        fun fromJsonObject(obj: JSONObject): TLIMPacket? {
            if (!obj.has("cmd") || obj.isNull("cmd")) return null
            val rawCmd = obj.optInt("cmd", Int.MIN_VALUE)
            if (rawCmd == Int.MIN_VALUE) return null
            val cmd = TLIMCmd.fromCode(rawCmd)

            val seqVal = obj.opt("seq")
            val seq = when {
                seqVal == null || seqVal === JSONObject.NULL -> ""
                seqVal is String || seqVal is Number -> seqVal.toString()
                else -> ""
            }

            val rawData = if (obj.has("data") && !obj.isNull("data")) obj.opt("data") else null
            val nestedObj = rawData as? JSONObject

            var code = parseOptInt(obj, "code", 0)
            if (code == 0 && nestedObj != null) {
                code = parseOptInt(nestedObj, "code", 0)
            }

            val outerMsg = parseOptString(obj, "msg")
            val innerMsg = nestedObj?.let { parseOptString(it, "msg") }
            val msg = outerMsg ?: innerMsg

            return TLIMPacket(
                cmd = cmd,
                seq = seq,
                code = code,
                msg = msg,
                data = rawData
            )
        }

        /**
         * 判断是否为 fastjson 重复引用占位数组（每个元素都是 {"$ref": "..."}）。
         * 服务端同步应答中 messages 与 list 指向同一集合对象，序列化时后者全是 $ref 占位。
         */
        @JvmStatic
        fun isFastJsonReferencePlaceholderList(array: JSONArray): Boolean {
            if (array.length() == 0) return false
            for (i in 0 until array.length()) {
                val item = array.opt(i)
                if (item !is JSONObject || !item.has("\$ref")) {
                    return false
                }
            }
            return true
        }

        /**
         * 从 SYNC_PULL_ACK / REST 历史响应的 data 中安全提取消息数组，跳过 fastjson $ref 占位数组。
         */
        @JvmStatic
        fun extractMessageList(data: Any?): List<JSONObject> {
            val array = when (data) {
                is JSONArray -> data
                is JSONObject -> {
                    val keys = listOf("messages", "list", "records", "items")
                    var found: JSONArray? = null
                    for (key in keys) {
                        val candidate = data.optJSONArray(key)
                        if (candidate != null && !isFastJsonReferencePlaceholderList(candidate)) {
                            found = candidate
                            break
                        }
                    }
                    found
                }
                else -> null
            } ?: return emptyList()

            val result = ArrayList<JSONObject>(array.length())
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                if (item.has("\$ref") && item.length() == 1) continue
                result.add(item)
            }
            return result
        }

        private fun parseOptInt(obj: JSONObject, key: String, fallback: Int): Int {
            if (!obj.has(key) || obj.isNull(key)) return fallback
            val v = obj.opt(key)
            return when (v) {
                is Number -> v.toInt()
                is String -> v.toIntOrNull() ?: fallback
                else -> fallback
            }
        }

        private fun parseOptString(obj: JSONObject, key: String): String? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val v = obj.opt(key)
            return v as? String
        }
    }
}
