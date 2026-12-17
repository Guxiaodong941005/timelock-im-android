package com.timelock.im.sdk.storage

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * 按用户隔离的本地 SQLite 数据库建表辅助类（表结构与 iOS `TLIMDatabaseManager.m` 1:1 对齐）。
 */
internal class TLIMDatabaseHelper(
    context: Context,
    dbFileName: String
) : SQLiteOpenHelper(context, dbFileName, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        createTables(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        createTables(db)
    }

    private fun createTables(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS t_im_sync_cursor (" +
                "conversation_id TEXT PRIMARY KEY, " +
                "server_seq INTEGER NOT NULL DEFAULT 0" +
                ");"
        )

        db.execSQL(
            "CREATE TABLE IF NOT EXISTS t_im_deleted_message (" +
                "client_msg_id TEXT PRIMARY KEY, " +
                "msg_id TEXT, " +
                "deleted_at INTEGER DEFAULT 0" +
                ");"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_deleted_server_id ON t_im_deleted_message(msg_id);")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_deleted_at ON t_im_deleted_message(deleted_at);")

        db.execSQL(
            "CREATE TABLE IF NOT EXISTS t_im_message (" +
                "client_msg_id TEXT PRIMARY KEY, " +
                "msg_id TEXT, " +
                "conversation_id TEXT, " +
                "sender_id TEXT, " +
                "sender_name TEXT, " +
                "sender_avatar TEXT, " +
                "receiver_id TEXT, " +
                "msg_type INTEGER, " +
                "content TEXT, " +
                "media_url TEXT, " +
                "local_path TEXT, " +
                "media_duration INTEGER, " +
                "media_width REAL, " +
                "media_height REAL, " +
                "plan_id TEXT, " +
                "plan_title TEXT, " +
                "plan_type TEXT, " +
                "plan_status_desc TEXT, " +
                "ext_json TEXT, " +
                "status INTEGER, " +
                "send_status INTEGER DEFAULT 0, " +
                "direction INTEGER, " +
                "is_read INTEGER, " +
                "is_voice_listened INTEGER DEFAULT 0, " +
                "timestamp INTEGER, " +
                "server_seq INTEGER" +
                ");"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_msg_conv_time ON t_im_message(conversation_id, timestamp);")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_msg_server_id ON t_im_message(msg_id);")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_msg_server_seq ON t_im_message(server_seq);")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_msg_send_status ON t_im_message(send_status);")

        db.execSQL(
            "CREATE TABLE IF NOT EXISTS t_im_conversation (" +
                "conversation_id TEXT PRIMARY KEY, " +
                "conversation_type INTEGER, " +
                "peer_user_id TEXT, " +
                "peer_user_name TEXT, " +
                "peer_user_avatar TEXT, " +
                "last_msg_content TEXT, " +
                "last_msg_time INTEGER, " +
                "unread_count INTEGER, " +
                "is_pinned INTEGER DEFAULT 0, " +
                "is_top INTEGER DEFAULT 0, " +
                "is_muted INTEGER DEFAULT 0, " +
                "draft_text TEXT, " +
                "peer_read_seq INTEGER DEFAULT 0" +
                ");"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_conv_pinned ON t_im_conversation(is_pinned, last_msg_time);")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_conv_sort ON t_im_conversation(is_top, last_msg_time);")
    }

    companion object {
        private const val DB_VERSION = 1

        fun dbFileNameForUser(userId: String): String {
            val safeUid = sanitizeUserId(userId)
            return "tlim_${safeUid}_v1.db"
        }

        fun sanitizeUserId(userId: String): String {
            val cleaned = userId.replace(Regex("[^A-Za-z0-9]"), "_")
            return cleaned.ifEmpty { "anonymous" }
        }
    }
}
