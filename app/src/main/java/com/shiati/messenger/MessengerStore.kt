package com.shiati.messenger

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * تخزين محلي للرسائل والمحادثات والمجموعات (يبقى بعد إغلاق التطبيق وإعادة فتحه):
 * peers (آخر رسالة/غير مقروء/آخر معرّف خادم) وmessages (نسخة محلية كاملة)،
 * وgroups_cache/group_messages بنفس الفكرة لرسائل المجموعات.
 *
 * الخصوصية: قاعدة منفصلة لكل حساب على نفس الجهاز (messenger_<username>.db) —
 * محادثات كل حساب لا تظهر لأي حساب آخر مهما تعددت الحسابات على الجهاز.
 */
/** اسم ملف قاعدة حساب واحد: messenger_<username>.db (أو guest قبل الدخول). */
fun messengerDbNameFor(context: Context): String {
    val uname = SessionStore.username(context.applicationContext)
    val safe = (uname ?: "guest").lowercase().replace(Regex("[^a-z0-9_]"), "_")
    return "messenger_$safe.db"
}

class MessengerStore(context: Context) :
    SQLiteOpenHelper(context.applicationContext, messengerDbNameFor(context), null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE peers (" +
                "username TEXT PRIMARY KEY," +
                "last_body TEXT NOT NULL DEFAULT ''," +
                "last_at INTEGER NOT NULL DEFAULT 0," +
                "unread INTEGER NOT NULL DEFAULT 0," +
                "last_server_id INTEGER NOT NULL DEFAULT 0)"
        )
        db.execSQL(
            "CREATE TABLE messages (" +
                "server_id INTEGER PRIMARY KEY," +
                "peer TEXT NOT NULL," +
                "from_user TEXT NOT NULL," +
                "body TEXT NOT NULL," +
                "created_at INTEGER NOT NULL," +
                "is_read INTEGER NOT NULL DEFAULT 0)"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_peer ON messages(peer, server_id)")
        createGroupTables(db)
    }

    private fun createGroupTables(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS groups_cache (" +
                "id INTEGER PRIMARY KEY," +
                "name TEXT NOT NULL," +
                "last_body TEXT NOT NULL DEFAULT ''," +
                "last_at INTEGER NOT NULL DEFAULT 0," +
                "unread INTEGER NOT NULL DEFAULT 0," +
                "last_server_id INTEGER NOT NULL DEFAULT 0," +
                "member_count INTEGER NOT NULL DEFAULT 0," +
                "my_role TEXT NOT NULL DEFAULT 'member')"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS group_messages (" +
                "server_id INTEGER PRIMARY KEY," +
                "group_id INTEGER NOT NULL," +
                "from_user TEXT NOT NULL," +
                "body TEXT NOT NULL," +
                "created_at INTEGER NOT NULL," +
                "is_read INTEGER NOT NULL DEFAULT 0)"
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_group_messages ON group_messages(group_id, server_id)")
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS hidden_peers (" +
                "username TEXT PRIMARY KEY," +
                "hidden_at INTEGER NOT NULL DEFAULT 0)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            // ترقية تحفظ كل المحادثات الفردية الموجودة
            createGroupTables(db)
        }
        if (oldVersion < 3) {
            try { db.execSQL("ALTER TABLE groups_cache ADD COLUMN my_role TEXT NOT NULL DEFAULT 'member'") } catch (e: Exception) {}
            createGroupTables(db)
        }
    }

    fun upsertPeer(c: Conversation) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val existing = db.rawQuery(
                "SELECT last_server_id FROM peers WHERE username=?",
                arrayOf(c.username)
            ).use { cur -> if (cur.moveToFirst()) cur.getLong(0) else 0L }
            val v = ContentValues().apply {
                put("username", c.username)
                put("last_body", c.lastBody)
                put("last_at", c.lastAt)
                put("unread", c.unread)
                put("last_server_id", existing)
            }
            db.insertWithOnConflict("peers", null, v, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun peers(): List<Conversation> {
        val out = ArrayList<Conversation>()
        readableDatabase.rawQuery(
            "SELECT username,last_body,last_at,unread FROM peers ORDER BY last_at DESC, username",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    Conversation(
                        username = c.getString(0) ?: "",
                        lastBody = c.getString(1) ?: "",
                        lastAt = c.getLong(2),
                        unread = c.getInt(3)
                    )
                )
            }
        }
        return out
    }

    fun lastServerId(peer: String): Long {
        readableDatabase.rawQuery(
            "SELECT last_server_id FROM peers WHERE username=?", arrayOf(peer)
        ).use { c -> return if (c.moveToFirst()) c.getLong(0) else 0L }
    }

    fun insertMessages(peer: String, messages: List<ChatMessage>, myUsername: String) {
        if (messages.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            var maxId = lastServerId(peer)
            for (m in messages) {
                val v = ContentValues().apply {
                    put("server_id", m.id)
                    put("peer", peer)
                    put("from_user", m.from)
                    put("body", m.body)
                    put("created_at", m.createdAt)
                    put("is_read", if (m.read) 1 else 0)
                }
                db.insertWithOnConflict("messages", null, v, SQLiteDatabase.CONFLICT_REPLACE)
                if (m.id > maxId) maxId = m.id
            }
            val last = messages.last()
            val unread = countUnread(peer, myUsername)
            val pv = ContentValues().apply {
                put("username", peer)
                put("last_body", last.body)
                put("last_at", last.createdAt)
                put("unread", unread)
                put("last_server_id", maxId)
            }
            db.insertWithOnConflict("peers", null, pv, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun messagesFor(peer: String, limit: Int = 500): List<ChatMessage> {
        val out = ArrayList<ChatMessage>()
        readableDatabase.rawQuery(
            "SELECT server_id,from_user,body,created_at,is_read FROM messages WHERE peer=? ORDER BY server_id ASC LIMIT ?",
            arrayOf(peer, limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    ChatMessage(
                        id = c.getLong(0),
                        from = c.getString(1) ?: "",
                        to = peer,
                        body = c.getString(2) ?: "",
                        createdAt = c.getLong(3),
                        read = c.getInt(4) != 0
                    )
                )
            }
        }
        return out
    }

    fun countUnread(peer: String, myUsername: String): Int {
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM messages WHERE peer=? AND from_user!=? AND is_read=0",
            arrayOf(peer, myUsername)
        ).use { c -> return if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    fun markIncomingRead(peer: String, myUsername: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val v = ContentValues().apply { put("is_read", 1) }
            db.update(
                "messages", v,
                "peer=? AND from_user!=? AND is_read=0",
                arrayOf(peer, myUsername)
            )
            val pv = ContentValues().apply { put("unread", 0) }
            db.update("peers", pv, "username=?", arrayOf(peer))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun markOutgoingRead(peer: String, myUsername: String) {
        val db = writableDatabase
        val v = ContentValues().apply { put("is_read", 1) }
        db.update(
            "messages", v,
            "peer=? AND from_user=?",
            arrayOf(peer, myUsername)
        )
    }

    // ---------- المجموعات ----------

    fun upsertGroup(g: GroupInfo) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val existing = db.rawQuery(
                "SELECT last_server_id FROM groups_cache WHERE id=?",
                arrayOf(g.id.toString())
            ).use { cur -> if (cur.moveToFirst()) cur.getLong(0) else 0L }
            val v = ContentValues().apply {
                put("id", g.id)
                put("name", g.name)
                put("last_body", g.lastBody)
                put("last_at", g.lastAt)
                put("unread", g.unread)
                put("last_server_id", existing)
                put("member_count", g.memberCount)
                put("my_role", g.myRole)
            }
            db.insertWithOnConflict("groups_cache", null, v, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun groups(): List<GroupInfo> {
        val out = ArrayList<GroupInfo>()
        readableDatabase.rawQuery(
            "SELECT id,name,last_body,last_at,unread,member_count,my_role FROM groups_cache ORDER BY last_at DESC, id DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    GroupInfo(
                        id = c.getLong(0),
                        name = c.getString(1) ?: "",
                        lastBody = c.getString(2) ?: "",
                        lastAt = c.getLong(3),
                        unread = c.getInt(4),
                        memberCount = c.getInt(5),
                        myRole = c.getString(6) ?: "member"
                    )
                )
            }
        }
        return out
    }

    fun groupLastServerId(groupId: Long): Long {
        readableDatabase.rawQuery(
            "SELECT last_server_id FROM groups_cache WHERE id=?", arrayOf(groupId.toString())
        ).use { c -> return if (c.moveToFirst()) c.getLong(0) else 0L }
    }

    fun insertGroupMessages(groupId: Long, messages: List<ChatMessage>, myUsername: String) {
        if (messages.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            var maxId = groupLastServerId(groupId)
            for (m in messages) {
                val v = ContentValues().apply {
                    put("server_id", m.id)
                    put("group_id", groupId)
                    put("from_user", m.from)
                    put("body", m.body)
                    put("created_at", m.createdAt)
                    put("is_read", if (m.read) 1 else 0)
                }
                db.insertWithOnConflict("group_messages", null, v, SQLiteDatabase.CONFLICT_REPLACE)
                if (m.id > maxId) maxId = m.id
            }
            val last = messages.last()
            val unread = countGroupUnread(groupId, myUsername)
            val pv = ContentValues().apply {
                put("id", groupId)
                put("name", last.groupName ?: "")
                put("last_body", last.body)
                put("last_at", last.createdAt)
                put("unread", unread)
                put("last_server_id", maxId)
            }
            // الحفاظ على الاسم الحالي إن جاءت الرسالة بلا اسم مجموعة
            val existingName = db.rawQuery(
                "SELECT name,member_count FROM groups_cache WHERE id=?", arrayOf(groupId.toString())
            ).use { cur ->
                if (cur.moveToFirst()) Pair(cur.getString(0) ?: "", cur.getInt(1)) else Pair("", 0)
            }
            if (pv.getAsString("name").isNullOrEmpty()) pv.put("name", existingName.first)
            pv.put("member_count", existingName.second)
            db.insertWithOnConflict("groups_cache", null, pv, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun groupMessagesFor(groupId: Long, limit: Int = 500): List<ChatMessage> {
        val out = ArrayList<ChatMessage>()
        readableDatabase.rawQuery(
            "SELECT server_id,from_user,body,created_at,is_read FROM group_messages WHERE group_id=? ORDER BY server_id ASC LIMIT ?",
            arrayOf(groupId.toString(), limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    ChatMessage(
                        id = c.getLong(0),
                        from = c.getString(1) ?: "",
                        to = "",
                        body = c.getString(2) ?: "",
                        createdAt = c.getLong(3),
                        read = c.getInt(4) != 0,
                        groupId = groupId
                    )
                )
            }
        }
        return out
    }

    fun countGroupUnread(groupId: Long, myUsername: String): Int {
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM group_messages WHERE group_id=? AND from_user!=? AND is_read=0",
            arrayOf(groupId.toString(), myUsername)
        ).use { c -> return if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    fun markGroupIncomingRead(groupId: Long, myUsername: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val v = ContentValues().apply { put("is_read", 1) }
            db.update(
                "group_messages", v,
                "group_id=? AND from_user!=? AND is_read=0",
                arrayOf(groupId.toString(), myUsername)
            )
            val pv = ContentValues().apply { put("unread", 0) }
            db.update("groups_cache", pv, "id=?", arrayOf(groupId.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun markGroupOutgoingRead(groupId: Long, myUsername: String) {
        val db = writableDatabase
        val v = ContentValues().apply { put("is_read", 1) }
        db.update(
            "group_messages", v,
            "group_id=? AND from_user=?",
            arrayOf(groupId.toString(), myUsername)
        )
    }

    // ---------- حذف محلي: محادثات مخفية ورسائل ومجموعات ----------

    /** حذف المحادثة من قائمتي (جهازي فقط): يمسح النسخة المحلية ويخفيها حتى رسالة أحدث. */
    fun hideConversationFromList(peer: String) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("messages", "peer=?", arrayOf(peer))
            db.delete("peers", "username=?", arrayOf(peer))
            val v = ContentValues().apply {
                put("username", peer)
                put("hidden_at", System.currentTimeMillis())
            }
            db.insertWithOnConflict("hidden_peers", null, v, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun isPeerHidden(peer: String, lastAt: Long): Boolean {
        readableDatabase.rawQuery(
            "SELECT hidden_at FROM hidden_peers WHERE username=?", arrayOf(peer)
        ).use { c ->
            return if (c.moveToFirst()) lastAt <= c.getLong(0) else false
        }
    }

    fun deleteLocalMessage(serverId: Long) {
        writableDatabase.delete("messages", "server_id=?", arrayOf(serverId.toString()))
    }

    fun deleteLocalGroupMessage(groupId: Long, serverId: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("group_messages", "group_id=? AND server_id=?", arrayOf(groupId.toString(), serverId.toString()))
            // تحديث معاينة المجموعة من آخر رسالة متبقية
            db.rawQuery(
                "SELECT body, created_at FROM group_messages WHERE group_id=? ORDER BY server_id DESC LIMIT 1",
                arrayOf(groupId.toString())
            ).use { c ->
                val v = ContentValues().apply {
                    if (c.moveToFirst()) {
                        put("last_body", c.getString(0) ?: "")
                        put("last_at", c.getLong(1))
                    } else {
                        put("last_body", "")
                        put("last_at", 0L)
                    }
                }
                db.update("groups_cache", v, "id=?", arrayOf(groupId.toString()))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun deleteGroupLocal(groupId: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("group_messages", "group_id=?", arrayOf(groupId.toString()))
            db.delete("groups_cache", "id=?", arrayOf(groupId.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun setGroupMyRole(groupId: Long, role: String) {
        val v = ContentValues().apply { put("my_role", role) }
        writableDatabase.update("groups_cache", v, "id=?", arrayOf(groupId.toString()))
    }

    companion object {
        const val DB_NAME = "messenger_legacy.db"
        const val DB_VERSION = 3
    }
}
