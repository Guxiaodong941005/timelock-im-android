package com.timelock.im.sdk.storage

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.timelock.im.sdk.model.TLIMConversation
import com.timelock.im.sdk.model.TLIMConversationType
import com.timelock.im.sdk.model.TLIMMessage
import com.timelock.im.sdk.model.TLIMMessageDirection
import com.timelock.im.sdk.model.TLIMMessageStatus
import com.timelock.im.sdk.model.TLIMMessageType
import java.io.File

/**
 * 自研 IM 本地 SQLite 持久层管理（与 iOS `TLIMDatabaseManager.m` 全部规则严格一致）。
 */
class TLIMDatabaseManager(context: Context) {

    private val appContext = context.applicationContext
    private val lock = Any()

    private var dbHelper: TLIMDatabaseHelper? = null
    private var writableDb: SQLiteDatabase? = null

    @Volatile
    var currentUserId: String? = null
        private set

    fun openDatabaseForUser(userId: String) {
        if (userId.isEmpty()) return
        synchronized(lock) {
            if (currentUserId == userId && writableDb?.isOpen == true) return
            closeDatabaseLocked()
            currentUserId = userId
            val helper = TLIMDatabaseHelper(appContext, TLIMDatabaseHelper.dbFileNameForUser(userId))
            dbHelper = helper
            writableDb = helper.writableDatabase
        }
    }

    fun isDatabaseOpenForUser(userId: String): Boolean {
        synchronized(lock) {
            return userId.isNotEmpty() && currentUserId == userId && writableDb?.isOpen == true
        }
    }

    fun closeDatabase() {
        synchronized(lock) {
            closeDatabaseLocked()
        }
    }

    fun deleteDatabaseFileForUser(userId: String) {
        if (userId.isEmpty()) return
        synchronized(lock) {
            if (currentUserId == userId) {
                closeDatabaseLocked()
            }
            appContext.deleteDatabase(TLIMDatabaseHelper.dbFileNameForUser(userId))
        }
    }

    private fun closeDatabaseLocked() {
        try {
            writableDb?.close()
        } catch (_: Throwable) {
        }
        try {
            dbHelper?.close()
        } catch (_: Throwable) {
        }
        writableDb = null
        dbHelper = null
        currentUserId = null
    }

    private fun <T> withDb(defaultValue: T, block: (SQLiteDatabase) -> T): T {
        synchronized(lock) {
            val db = writableDb ?: return defaultValue
            if (!db.isOpen) return defaultValue
            return block(db)
        }
    }

    // region 消息操作

    fun saveOrUpdateMessage(message: TLIMMessage): Boolean {
        if (message.clientMsgId.isEmpty()) return false
        return withDb(false) { db ->
            if (isMessageLocallyDeletedLocked(db, message)) return@withDb false
            val values = messageToContentValues(message)
            db.insertWithOnConflict("t_im_message", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L
        }
    }

    fun saveMessages(messages: List<TLIMMessage>) {
        if (messages.isEmpty()) return
        withDb(Unit) { db ->
            db.beginTransaction()
            try {
                for (msg in messages) {
                    if (msg.clientMsgId.isEmpty()) continue
                    if (isMessageLocallyDeletedLocked(db, msg)) continue
                    db.insertWithOnConflict(
                        "t_im_message",
                        null,
                        messageToContentValues(msg),
                        SQLiteDatabase.CONFLICT_REPLACE
                    )
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    fun updateMessageStatus(
        status: TLIMMessageStatus,
        clientMsgId: String,
        serverMsgId: String?,
        serverSeq: Long
    ): Boolean {
        if (clientMsgId.isEmpty()) return false
        return withDb(false) { db ->
            val values = ContentValues().apply {
                put("status", status.value)
                put("send_status", status.value)
                if (!serverMsgId.isNullOrEmpty()) put("msg_id", serverMsgId)
                if (serverSeq > 0L) put("server_seq", serverSeq)
            }
            db.update("t_im_message", values, "client_msg_id = ?", arrayOf(clientMsgId)) > 0
        }
    }

    fun updateMessageSendStatus(status: TLIMMessageStatus, clientMsgId: String): Boolean {
        if (clientMsgId.isEmpty()) return false
        return withDb(false) { db ->
            val values = ContentValues().apply {
                put("status", status.value)
                put("send_status", status.value)
            }
            db.update("t_im_message", values, "client_msg_id = ?", arrayOf(clientMsgId)) > 0
        }
    }

    fun updateLocalPath(localPath: String?, clientMsgId: String): Boolean {
        if (clientMsgId.isEmpty()) return false
        return withDb(false) { db ->
            val values = ContentValues().apply { put("local_path", localPath ?: "") }
            db.update(
                "t_im_message",
                values,
                "client_msg_id = ? AND msg_type != ?",
                arrayOf(clientMsgId, TLIMMessageType.REVOKED.value.toString())
            ) > 0
        }
    }

    fun getPendingOutboxMessages(): List<TLIMMessage> {
        return withDb(emptyList()) { db ->
            val list = ArrayList<TLIMMessage>()
            val sql = "SELECT * FROM t_im_message WHERE direction = ? AND (send_status IN (?, ?) OR status IN (?, ?)) ORDER BY timestamp ASC;"
            val sending = TLIMMessageStatus.SENDING.value.toString()
            val failed = TLIMMessageStatus.FAILED.value.toString()
            db.rawQuery(
                sql,
                arrayOf(TLIMMessageDirection.SEND.value.toString(), sending, failed, sending, failed)
            ).use { c ->
                while (c.moveToNext()) list.add(cursorToMessage(c))
            }
            list
        }
    }

    fun getMessageByClientMsgId(clientMsgId: String?): TLIMMessage? {
        if (clientMsgId.isNullOrEmpty()) return null
        return withDb(null) { db ->
            db.rawQuery(
                "SELECT * FROM t_im_message WHERE client_msg_id = ? LIMIT 1;",
                arrayOf(clientMsgId)
            ).use { c ->
                if (c.moveToFirst()) cursorToMessage(c) else null
            }
        }
    }

    fun getMessageByMsgId(msgId: String?): TLIMMessage? {
        if (msgId.isNullOrEmpty()) return null
        return withDb(null) { db ->
            db.rawQuery(
                "SELECT * FROM t_im_message WHERE msg_id = ? AND msg_id != '' LIMIT 1;",
                arrayOf(msgId)
            ).use { c ->
                if (c.moveToFirst()) cursorToMessage(c) else null
            }
        }
    }

    fun getMessageByMsgIdOrClientMsgId(msgId: String?, clientMsgId: String?): TLIMMessage? {
        if (!msgId.isNullOrEmpty()) {
            getMessageByMsgId(msgId)?.let { return it }
        }
        if (!clientMsgId.isNullOrEmpty()) {
            getMessageByClientMsgId(clientMsgId)?.let { return it }
        }
        return null
    }

    fun getMessagesForConversation(
        conversationId: String,
        beforeTimestamp: Long,
        limit: Int
    ): List<TLIMMessage> {
        if (conversationId.isEmpty()) return emptyList()
        val fetchLimit = if (limit > 0) limit else 20
        return withDb(emptyList()) { db ->
            val list = ArrayList<TLIMMessage>()
            val cursor = if (beforeTimestamp > 0L) {
                db.rawQuery(
                    "SELECT * FROM t_im_message WHERE conversation_id = ? AND timestamp < ? " +
                        "ORDER BY timestamp DESC, CASE WHEN server_seq > 0 THEN server_seq ELSE 9223372036854775807 END DESC, client_msg_id DESC LIMIT ?;",
                    arrayOf(conversationId, beforeTimestamp.toString(), fetchLimit.toString())
                )
            } else {
                db.rawQuery(
                    "SELECT * FROM t_im_message WHERE conversation_id = ? " +
                        "ORDER BY timestamp DESC, CASE WHEN server_seq > 0 THEN server_seq ELSE 9223372036854775807 END DESC, client_msg_id DESC LIMIT ?;",
                    arrayOf(conversationId, fetchLimit.toString())
                )
            }
            cursor.use { c ->
                while (c.moveToNext()) list.add(cursorToMessage(c))
            }
            list.reverse()
            list
        }
    }

    /**
     * 复合游标翻页：避免同一毫秒内消息遗漏（与 iOS `getMessagesForConversation:beforeMessage:limit:` 一致）。
     */
    fun getMessagesForConversationBefore(
        conversationId: String,
        beforeMessage: TLIMMessage?,
        limit: Int
    ): List<TLIMMessage> {
        if (beforeMessage == null) return getMessagesForConversation(conversationId, 0L, limit)
        if (conversationId.isEmpty()) return emptyList()
        val fetchLimit = limit.coerceAtLeast(1)
        val effectiveSeq = if (beforeMessage.serverSeq > 0L) beforeMessage.serverSeq else Long.MAX_VALUE
        return withDb(emptyList()) { db ->
            val list = ArrayList<TLIMMessage>()
            // rawQuery 按字符串绑定参数，CASE 表达式没有列亲和性，必须显式按整数比较。
            val sql = "SELECT * FROM t_im_message WHERE conversation_id = ? " +
                "AND (timestamp < ? " +
                "OR (timestamp = ? AND (CASE WHEN server_seq > 0 THEN server_seq ELSE 9223372036854775807 END) < CAST(? AS INTEGER)) " +
                "OR (timestamp = ? AND (CASE WHEN server_seq > 0 THEN server_seq ELSE 9223372036854775807 END) = CAST(? AS INTEGER) AND client_msg_id < ?)) " +
                "ORDER BY timestamp DESC, CASE WHEN server_seq > 0 THEN server_seq ELSE 9223372036854775807 END DESC, client_msg_id DESC LIMIT ?;"
            db.rawQuery(
                sql,
                arrayOf(
                    conversationId,
                    beforeMessage.timestamp.toString(),
                    beforeMessage.timestamp.toString(),
                    effectiveSeq.toString(),
                    beforeMessage.timestamp.toString(),
                    effectiveSeq.toString(),
                    beforeMessage.clientMsgId,
                    fetchLimit.toString()
                )
            ).use { c ->
                while (c.moveToNext()) list.add(cursorToMessage(c))
            }
            list.reverse()
            list
        }
    }

    fun isMessageLocallyDeleted(message: TLIMMessage): Boolean {
        return withDb(false) { db -> isMessageLocallyDeletedLocked(db, message) }
    }

    private fun isMessageLocallyDeletedLocked(db: SQLiteDatabase, message: TLIMMessage): Boolean {
        db.rawQuery(
            "SELECT 1 FROM t_im_deleted_message WHERE client_msg_id = ? OR (msg_id != '' AND msg_id = ?) LIMIT 1;",
            arrayOf(message.clientMsgId, message.msgId)
        ).use { c ->
            return c.moveToFirst()
        }
    }

    fun markVoiceMessageListened(clientMsgId: String): Boolean {
        if (clientMsgId.isEmpty()) return false
        return withDb(false) { db ->
            val values = ContentValues().apply { put("is_voice_listened", 1) }
            db.update("t_im_message", values, "client_msg_id = ?", arrayOf(clientMsgId)) > 0
        }
    }

    fun deleteMessageWithClientMsgId(clientMsgId: String): Boolean {
        if (clientMsgId.isEmpty()) return false
        val pathsToRemove = ArrayList<String>()
        val success = withDb(false) { db ->
            var ok = false
            db.beginTransaction()
            try {
                var conversationId: String? = null
                var shouldDecreaseUnread = false
                db.rawQuery(
                    "SELECT conversation_id, direction, is_read, local_path FROM t_im_message WHERE client_msg_id = ? LIMIT 1;",
                    arrayOf(clientMsgId)
                ).use { c ->
                    if (c.moveToFirst()) {
                        conversationId = c.getString(0)
                        shouldDecreaseUnread = c.getInt(1) == TLIMMessageDirection.RECEIVE.value && c.getInt(2) == 0
                        val lp = c.getString(3)
                        if (!lp.isNullOrEmpty()) pathsToRemove.add(lp)
                    }
                }
                val convId = conversationId
                if (convId.isNullOrEmpty()) return@withDb false

                val nowMs = System.currentTimeMillis()
                db.execSQL(
                    "INSERT OR REPLACE INTO t_im_deleted_message (client_msg_id, msg_id, deleted_at) " +
                        "SELECT client_msg_id, msg_id, ? FROM t_im_message WHERE client_msg_id = ?;",
                    arrayOf<Any>(nowMs, clientMsgId)
                )
                ok = db.delete("t_im_message", "client_msg_id = ?", arrayOf(clientMsgId)) > 0
                if (ok) {
                    refreshConversationSummaryAfterDeleteLocked(db, convId, shouldDecreaseUnread)
                    db.setTransactionSuccessful()
                }
            } finally {
                db.endTransaction()
            }
            ok
        }
        if (success && pathsToRemove.isNotEmpty()) {
            removeLocalMediaFilesSafely(pathsToRemove)
        }
        return success
    }

    fun clearMessagesForConversation(conversationId: String): Boolean {
        if (conversationId.isEmpty()) return false
        val pathsToRemove = ArrayList<String>()
        val success = withDb(false) { db ->
            db.beginTransaction()
            try {
                db.rawQuery(
                    "SELECT local_path FROM t_im_message WHERE conversation_id = ? AND local_path != '';",
                    arrayOf(conversationId)
                ).use { c ->
                    while (c.moveToNext()) {
                        val lp = c.getString(0)
                        if (!lp.isNullOrEmpty()) pathsToRemove.add(lp)
                    }
                }
                val nowMs = System.currentTimeMillis()
                db.execSQL(
                    "INSERT OR REPLACE INTO t_im_deleted_message (client_msg_id, msg_id, deleted_at) " +
                        "SELECT client_msg_id, msg_id, ? FROM t_im_message WHERE conversation_id = ?;",
                    arrayOf<Any>(nowMs, conversationId)
                )
                db.delete("t_im_message", "conversation_id = ?", arrayOf(conversationId))

                val draft = queryDraftLocked(db, conversationId)
                if (!draft.isNullOrEmpty()) {
                    db.execSQL(
                        "UPDATE t_im_conversation SET last_msg_content = '', last_msg_time = 0, unread_count = 0 WHERE conversation_id = ?;",
                        arrayOf<Any>(conversationId)
                    )
                } else {
                    db.delete("t_im_conversation", "conversation_id = ?", arrayOf(conversationId))
                }
                db.setTransactionSuccessful()
                true
            } finally {
                db.endTransaction()
            }
        }
        if (success && pathsToRemove.isNotEmpty()) {
            removeLocalMediaFilesSafely(pathsToRemove)
        }
        return success
    }

    private fun refreshConversationSummaryAfterDeleteLocked(
        db: SQLiteDatabase,
        conversationId: String,
        decreaseUnread: Boolean
    ) {
        db.rawQuery(
            "SELECT content, msg_type, timestamp FROM t_im_message WHERE conversation_id = ? " +
                "ORDER BY timestamp DESC, CASE WHEN server_seq > 0 THEN server_seq ELSE 9223372036854775807 END DESC, client_msg_id DESC LIMIT 1;",
            arrayOf(conversationId)
        ).use { c ->
            if (c.moveToFirst()) {
                val content = c.getString(0) ?: ""
                val msgType = TLIMMessageType.fromValue(c.getInt(1))
                val ts = c.getLong(2)
                val summary = TLIMMessage.summaryForMessageType(msgType, content)
                val delta = if (decreaseUnread) 1 else 0
                db.execSQL(
                    "UPDATE t_im_conversation SET last_msg_content = ?, last_msg_time = ?, unread_count = MAX(unread_count - ?, 0) WHERE conversation_id = ?;",
                    arrayOf<Any>(summary, ts, delta, conversationId)
                )
            } else {
                val draft = queryDraftLocked(db, conversationId)
                if (!draft.isNullOrEmpty()) {
                    db.execSQL(
                        "UPDATE t_im_conversation SET last_msg_content = '', last_msg_time = 0, unread_count = 0 WHERE conversation_id = ?;",
                        arrayOf<Any>(conversationId)
                    )
                } else {
                    db.delete("t_im_conversation", "conversation_id = ?", arrayOf(conversationId))
                }
            }
        }
    }

    private fun queryDraftLocked(db: SQLiteDatabase, conversationId: String): String? {
        db.rawQuery(
            "SELECT draft_text FROM t_im_conversation WHERE conversation_id = ? LIMIT 1;",
            arrayOf(conversationId)
        ).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    // endregion

    // region 游标与已读水位

    fun syncCursorForConversation(key: String): Long {
        if (key.isEmpty()) return 0L
        return withDb(0L) { db ->
            db.rawQuery(
                "SELECT server_seq FROM t_im_sync_cursor WHERE conversation_id = ? LIMIT 1;",
                arrayOf(key)
            ).use { c ->
                if (c.moveToFirst()) c.getLong(0) else 0L
            }
        }
    }

    fun setSyncCursor(cursor: Long, key: String) {
        if (key.isEmpty()) return
        withDb(Unit) { db ->
            val values = ContentValues().apply {
                put("conversation_id", key)
                put("server_seq", cursor)
            }
            db.insertWithOnConflict("t_im_sync_cursor", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun getMaxServerSeqForConversation(conversationId: String): Long {
        if (conversationId.isEmpty()) return 0L
        return withDb(0L) { db ->
            db.rawQuery(
                "SELECT MAX(server_seq) FROM t_im_message WHERE conversation_id = ?;",
                arrayOf(conversationId)
            ).use { c ->
                if (c.moveToFirst()) c.getLong(0) else 0L
            }
        }
    }

    fun readServerSeqForConversation(conversationId: String): Long {
        if (conversationId.isEmpty()) return 0L
        return withDb(0L) { db ->
            db.rawQuery(
                "SELECT MAX(server_seq) FROM t_im_message WHERE conversation_id = ? AND direction = 1 AND is_read = 1;",
                arrayOf(conversationId)
            ).use { c ->
                if (c.moveToFirst()) c.getLong(0) else 0L
            }
        }
    }

    fun unreadCountForConversation(conversationId: String): Int {
        if (conversationId.isEmpty()) return 0
        return withDb(0) { db ->
            db.rawQuery(
                "SELECT COUNT(*) FROM t_im_message WHERE conversation_id = ? AND direction = ? AND is_read = 0 AND msg_type != ?;",
                arrayOf(
                    conversationId,
                    TLIMMessageDirection.RECEIVE.value.toString(),
                    TLIMMessageType.REVOKED.value.toString()
                )
            ).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
        }
    }

    fun maxServerTimestamp(): Long {
        return withDb(0L) { db ->
            db.rawQuery(
                "SELECT MAX(timestamp) FROM t_im_message WHERE msg_id != '' AND server_seq > 0;",
                null
            ).use { c ->
                if (c.moveToFirst()) c.getLong(0) else 0L
            }
        }
    }

    fun latestMessageTimestampForConversation(conversationId: String): Long {
        if (conversationId.isEmpty()) return 0L
        return withDb(0L) { db ->
            var latest = 0L
            db.rawQuery(
                "SELECT MAX(timestamp) FROM t_im_message WHERE conversation_id = ?;",
                arrayOf(conversationId)
            ).use { c ->
                if (c.moveToFirst()) latest = c.getLong(0)
            }
            db.rawQuery(
                "SELECT last_msg_time FROM t_im_conversation WHERE conversation_id = ? LIMIT 1;",
                arrayOf(conversationId)
            ).use { c ->
                if (c.moveToFirst()) latest = maxOf(latest, c.getLong(0))
            }
            latest
        }
    }

    fun markReceivedMessagesReadUpToSeq(serverSeq: Long, conversationId: String): Boolean {
        if (serverSeq <= 0L || conversationId.isEmpty()) return false
        return withDb(false) { db ->
            var changed = false
            db.beginTransaction()
            try {
                val values = ContentValues().apply { put("is_read", 1) }
                val updated = db.update(
                    "t_im_message",
                    values,
                    "conversation_id = ? AND direction = ? AND is_read = 0 AND server_seq > 0 AND server_seq <= ?",
                    arrayOf(conversationId, TLIMMessageDirection.RECEIVE.value.toString(), serverSeq.toString())
                )
                changed = updated > 0
                if (changed) {
                    db.execSQL(
                        "UPDATE t_im_conversation SET unread_count = (" +
                            "SELECT COUNT(*) FROM t_im_message WHERE conversation_id = ? AND direction = ? AND is_read = 0 AND msg_type != ?" +
                            ") WHERE conversation_id = ?;",
                        arrayOf<Any>(
                            conversationId,
                            TLIMMessageDirection.RECEIVE.value,
                            TLIMMessageType.REVOKED.value,
                            conversationId
                        )
                    )
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            changed
        }
    }

    fun updatePeerReadSeq(peerReadSeq: Long, conversationId: String): Boolean {
        if (peerReadSeq <= 0L || conversationId.isEmpty()) return false
        val cursorKey = peerReadCursorKey(conversationId)
        return withDb(false) { db ->
            var currentMax = 0L
            db.rawQuery(
                "SELECT peer_read_seq FROM t_im_conversation WHERE conversation_id = ? LIMIT 1;",
                arrayOf(conversationId)
            ).use { c ->
                if (c.moveToFirst()) currentMax = maxOf(currentMax, c.getLong(0))
            }
            db.rawQuery(
                "SELECT server_seq FROM t_im_sync_cursor WHERE conversation_id = ? LIMIT 1;",
                arrayOf(cursorKey)
            ).use { c ->
                if (c.moveToFirst()) currentMax = maxOf(currentMax, c.getLong(0))
            }
            if (peerReadSeq <= currentMax) return@withDb false

            val cv = ContentValues().apply {
                put("conversation_id", cursorKey)
                put("server_seq", peerReadSeq)
            }
            db.insertWithOnConflict("t_im_sync_cursor", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            db.execSQL(
                "UPDATE t_im_conversation SET peer_read_seq = MAX(COALESCE(peer_read_seq, 0), ?) WHERE conversation_id = ?;",
                arrayOf<Any>(peerReadSeq, conversationId)
            )
            true
        }
    }

    fun peerReadSeqForConversation(conversationId: String): Long {
        if (conversationId.isEmpty()) return 0L
        val cursorKey = peerReadCursorKey(conversationId)
        return withDb(0L) { db ->
            var seq = 0L
            db.rawQuery(
                "SELECT peer_read_seq FROM t_im_conversation WHERE conversation_id = ? LIMIT 1;",
                arrayOf(conversationId)
            ).use { c ->
                if (c.moveToFirst()) seq = maxOf(seq, c.getLong(0))
            }
            db.rawQuery(
                "SELECT server_seq FROM t_im_sync_cursor WHERE conversation_id = ? LIMIT 1;",
                arrayOf(cursorKey)
            ).use { c ->
                if (c.moveToFirst()) seq = maxOf(seq, c.getLong(0))
            }
            seq
        }
    }

    // endregion

    // region 会话操作

    fun getAllConversations(): List<TLIMConversation> {
        return withDb(emptyList()) { db ->
            val list = ArrayList<TLIMConversation>()
            val sql = "SELECT * FROM t_im_conversation " +
                "WHERE NOT (last_msg_time <= 0 AND (last_msg_content IS NULL OR last_msg_content = '') " +
                "AND (draft_text IS NULL OR draft_text = '') AND unread_count <= 0) " +
                "ORDER BY is_pinned DESC, is_top DESC, last_msg_time DESC;"
            db.rawQuery(sql, null).use { c ->
                while (c.moveToNext()) list.add(cursorToConversation(c))
            }
            list
        }
    }

    fun getConversationById(conversationId: String?): TLIMConversation? {
        if (conversationId.isNullOrEmpty()) return null
        return withDb(null) { db ->
            db.rawQuery(
                "SELECT * FROM t_im_conversation WHERE conversation_id = ? LIMIT 1;",
                arrayOf(conversationId)
            ).use { c ->
                if (c.moveToFirst()) cursorToConversation(c) else null
            }
        }
    }

    fun saveOrUpdateConversation(conversation: TLIMConversation): Boolean {
        if (conversation.conversationId.isEmpty()) return false
        val cursorKey = peerReadCursorKey(conversation.conversationId)
        return withDb(false) { db ->
            var existingPeerReadSeq = 0L
            db.rawQuery(
                "SELECT peer_read_seq FROM t_im_conversation WHERE conversation_id = ? LIMIT 1;",
                arrayOf(conversation.conversationId)
            ).use { c ->
                if (c.moveToFirst()) existingPeerReadSeq = maxOf(existingPeerReadSeq, c.getLong(0))
            }
            db.rawQuery(
                "SELECT server_seq FROM t_im_sync_cursor WHERE conversation_id = ? LIMIT 1;",
                arrayOf(cursorKey)
            ).use { c ->
                if (c.moveToFirst()) existingPeerReadSeq = maxOf(existingPeerReadSeq, c.getLong(0))
            }
            val finalPeerReadSeq = maxOf(existingPeerReadSeq, conversation.peerReadSeq)
            conversation.peerReadSeq = finalPeerReadSeq

            val pinned = if (conversation.isPinned || conversation.isTop) 1 else 0
            val values = ContentValues().apply {
                put("conversation_id", conversation.conversationId)
                put("conversation_type", conversation.conversationType.value)
                put("peer_user_id", conversation.peerUserId)
                put("peer_user_name", conversation.peerUserName)
                put("peer_user_avatar", conversation.peerUserAvatar)
                put("last_msg_content", conversation.lastMsgContent)
                put("last_msg_time", conversation.lastMsgTime)
                put("unread_count", conversation.unreadCount)
                put("is_pinned", pinned)
                put("is_top", pinned)
                put("is_muted", if (conversation.isMuted) 1 else 0)
                put("draft_text", conversation.draftText ?: "")
                put("peer_read_seq", finalPeerReadSeq)
            }
            db.insertWithOnConflict("t_im_conversation", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L
        }
    }

    fun pinConversation(conversationId: String, isPinned: Boolean): Boolean {
        if (conversationId.isEmpty()) return false
        return withDb(false) { db ->
            val v = if (isPinned) 1 else 0
            val values = ContentValues().apply {
                put("is_pinned", v)
                put("is_top", v)
            }
            db.update("t_im_conversation", values, "conversation_id = ?", arrayOf(conversationId)) > 0
        }
    }

    fun clearUnreadCountForConversation(conversationId: String): Boolean {
        if (conversationId.isEmpty()) return false
        return withDb(false) { db ->
            db.beginTransaction()
            try {
                val convCv = ContentValues().apply { put("unread_count", 0) }
                db.update("t_im_conversation", convCv, "conversation_id = ?", arrayOf(conversationId))
                val msgCv = ContentValues().apply { put("is_read", 1) }
                db.update(
                    "t_im_message",
                    msgCv,
                    "conversation_id = ? AND direction = ?",
                    arrayOf(conversationId, TLIMMessageDirection.RECEIVE.value.toString())
                )
                db.setTransactionSuccessful()
                true
            } finally {
                db.endTransaction()
            }
        }
    }

    fun clearAllUnreadMessages(): Boolean {
        return withDb(false) { db ->
            db.beginTransaction()
            try {
                db.execSQL("UPDATE t_im_conversation SET unread_count = 0;")
                db.execSQL(
                    "UPDATE t_im_message SET is_read = 1 WHERE direction = ?;",
                    arrayOf<Any>(TLIMMessageDirection.RECEIVE.value)
                )
                db.setTransactionSuccessful()
                true
            } finally {
                db.endTransaction()
            }
        }
    }

    fun deleteConversationWithId(conversationId: String, clearMessages: Boolean = true): Boolean {
        if (conversationId.isEmpty()) return false
        val cursorKey = peerReadCursorKey(conversationId)
        val pathsToRemove = ArrayList<String>()
        val success = withDb(false) { db ->
            db.beginTransaction()
            try {
                if (clearMessages) {
                    db.rawQuery(
                        "SELECT local_path FROM t_im_message WHERE conversation_id = ? AND local_path != '';",
                        arrayOf(conversationId)
                    ).use { c ->
                        while (c.moveToNext()) {
                            val lp = c.getString(0)
                            if (!lp.isNullOrEmpty()) pathsToRemove.add(lp)
                        }
                    }
                }
                db.delete("t_im_conversation", "conversation_id = ?", arrayOf(conversationId))
                db.delete("t_im_sync_cursor", "conversation_id = ?", arrayOf(cursorKey))
                if (clearMessages) {
                    val nowMs = System.currentTimeMillis()
                    db.execSQL(
                        "INSERT OR REPLACE INTO t_im_deleted_message (client_msg_id, msg_id, deleted_at) " +
                            "SELECT client_msg_id, msg_id, ? FROM t_im_message WHERE conversation_id = ?;",
                        arrayOf<Any>(nowMs, conversationId)
                    )
                    db.delete("t_im_message", "conversation_id = ?", arrayOf(conversationId))
                }
                db.setTransactionSuccessful()
                true
            } finally {
                db.endTransaction()
            }
        }
        if (success && pathsToRemove.isNotEmpty()) {
            removeLocalMediaFilesSafely(pathsToRemove)
        }
        return success
    }

    fun getTotalUnreadCount(): Int {
        return withDb(0) { db ->
            db.rawQuery("SELECT SUM(unread_count) FROM t_im_conversation;", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
        }
    }

    // endregion

    // region 辅助方法

    private fun peerReadCursorKey(conversationId: String): String = "__peer_read__:$conversationId"

    private fun removeLocalMediaFilesSafely(paths: List<String>) {
        val mediaRoot = File(appContext.cacheDir, "IMMedia").canonicalPath
        val voiceRoot = File(appContext.cacheDir, "IMVoice").canonicalPath
        for (rawPath in paths.toSet()) {
            if (rawPath.isEmpty()) continue
            val file = File(rawPath)
            val canonical = try {
                file.canonicalPath
            } catch (_: Throwable) {
                continue
            }
            val inSafeDir = canonical.startsWith("$mediaRoot/") || canonical.startsWith("$voiceRoot/")
            if (!inSafeDir) continue
            val stillReferenced = withDb(false) { db ->
                db.rawQuery(
                    "SELECT 1 FROM t_im_message WHERE local_path = ? LIMIT 1;",
                    arrayOf(rawPath)
                ).use { c -> c.moveToFirst() }
            }
            if (stillReferenced) continue
            try {
                if (file.exists()) file.delete()
            } catch (_: Throwable) {
            }
        }
    }

    private fun messageToContentValues(message: TLIMMessage): ContentValues {
        val isVoiceListened = message.isVoiceListened || message.direction == TLIMMessageDirection.SEND
        return ContentValues().apply {
            put("client_msg_id", message.clientMsgId)
            put("msg_id", message.msgId)
            put("conversation_id", message.conversationId)
            put("sender_id", message.senderId)
            put("sender_name", message.senderName)
            put("sender_avatar", message.senderAvatar)
            put("receiver_id", message.receiverId)
            put("msg_type", message.msgType.value)
            put("content", message.content)
            put("media_url", message.mediaUrl ?: "")
            put("local_path", message.localPath ?: "")
            put("media_duration", message.mediaDuration)
            put("media_width", message.mediaWidth.toDouble())
            put("media_height", message.mediaHeight.toDouble())
            put("plan_id", message.planId ?: "")
            put("plan_title", message.planTitle ?: "")
            put("plan_type", message.planType ?: "")
            put("plan_status_desc", message.planStatusDesc ?: "")
            put("ext_json", message.extToJsonString() ?: "")
            put("status", message.status.value)
            put("send_status", message.status.value)
            put("direction", message.direction.value)
            put("is_read", if (message.isRead) 1 else 0)
            put("is_voice_listened", if (isVoiceListened) 1 else 0)
            put("timestamp", message.timestamp)
            put("server_seq", message.serverSeq)
        }
    }

    private fun cursorToMessage(c: Cursor): TLIMMessage {
        val statusIdx = c.getColumnIndex("send_status")
        val statusInt = if (statusIdx >= 0 && !c.isNull(statusIdx)) {
            c.getInt(statusIdx)
        } else {
            c.getInt(c.getColumnIndexOrThrow("status"))
        }
        val dir = TLIMMessageDirection.fromValue(c.getInt(c.getColumnIndexOrThrow("direction")))
        val listenedIdx = c.getColumnIndex("is_voice_listened")
        val isListened = if (listenedIdx >= 0 && !c.isNull(listenedIdx)) {
            c.getInt(listenedIdx) == 1
        } else {
            dir == TLIMMessageDirection.SEND
        }

        return TLIMMessage(
            clientMsgId = c.getString(c.getColumnIndexOrThrow("client_msg_id")) ?: "",
            msgId = c.getString(c.getColumnIndexOrThrow("msg_id")) ?: "",
            conversationId = c.getString(c.getColumnIndexOrThrow("conversation_id")) ?: "",
            senderId = c.getString(c.getColumnIndexOrThrow("sender_id")) ?: "",
            senderName = c.getString(c.getColumnIndexOrThrow("sender_name")) ?: "",
            senderAvatar = c.getString(c.getColumnIndexOrThrow("sender_avatar")) ?: "",
            receiverId = c.getString(c.getColumnIndexOrThrow("receiver_id")) ?: "",
            msgType = TLIMMessageType.fromValue(c.getInt(c.getColumnIndexOrThrow("msg_type"))),
            content = c.getString(c.getColumnIndexOrThrow("content")) ?: "",
            mediaUrl = c.getString(c.getColumnIndexOrThrow("media_url"))?.ifEmpty { null },
            localPath = c.getString(c.getColumnIndexOrThrow("local_path"))?.ifEmpty { null },
            mediaDuration = c.getInt(c.getColumnIndexOrThrow("media_duration")),
            mediaWidth = c.getDouble(c.getColumnIndexOrThrow("media_width")).toFloat(),
            mediaHeight = c.getDouble(c.getColumnIndexOrThrow("media_height")).toFloat(),
            planId = c.getString(c.getColumnIndexOrThrow("plan_id"))?.ifEmpty { null },
            planTitle = c.getString(c.getColumnIndexOrThrow("plan_title"))?.ifEmpty { null },
            planType = c.getString(c.getColumnIndexOrThrow("plan_type"))?.ifEmpty { null },
            planStatusDesc = c.getString(c.getColumnIndexOrThrow("plan_status_desc"))?.ifEmpty { null },
            ext = TLIMMessage.parseExtJson(c.getString(c.getColumnIndexOrThrow("ext_json"))),
            status = TLIMMessageStatus.fromValue(statusInt),
            direction = dir,
            isRead = c.getInt(c.getColumnIndexOrThrow("is_read")) == 1,
            isVoiceListened = isListened,
            timestamp = c.getLong(c.getColumnIndexOrThrow("timestamp")),
            serverSeq = c.getLong(c.getColumnIndexOrThrow("server_seq"))
        )
    }

    private fun cursorToConversation(c: Cursor): TLIMConversation {
        val isPinned = c.getInt(c.getColumnIndexOrThrow("is_pinned")) == 1 ||
            c.getInt(c.getColumnIndexOrThrow("is_top")) == 1
        val peerReadIdx = c.getColumnIndex("peer_read_seq")
        val peerReadSeq = if (peerReadIdx >= 0 && !c.isNull(peerReadIdx)) c.getLong(peerReadIdx) else 0L

        return TLIMConversation(
            conversationId = c.getString(c.getColumnIndexOrThrow("conversation_id")) ?: "",
            conversationType = TLIMConversationType.fromValue(c.getInt(c.getColumnIndexOrThrow("conversation_type"))),
            peerUserId = c.getString(c.getColumnIndexOrThrow("peer_user_id")) ?: "",
            peerUserName = c.getString(c.getColumnIndexOrThrow("peer_user_name")) ?: "",
            peerUserAvatar = c.getString(c.getColumnIndexOrThrow("peer_user_avatar")) ?: "",
            lastMsgContent = c.getString(c.getColumnIndexOrThrow("last_msg_content")) ?: "",
            lastMsgTime = c.getLong(c.getColumnIndexOrThrow("last_msg_time")),
            unreadCount = c.getInt(c.getColumnIndexOrThrow("unread_count")),
            isPinned = isPinned,
            isMuted = c.getInt(c.getColumnIndexOrThrow("is_muted")) == 1,
            draftText = c.getString(c.getColumnIndexOrThrow("draft_text"))?.ifEmpty { null },
            peerReadSeq = peerReadSeq
        )
    }

    // endregion
}
