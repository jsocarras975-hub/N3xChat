package com.n3xchat.app

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class Contact(
    val publicKeyB64: String,
    val name: String,
    val keyHash: String,
    val lastMessage: String = "",
    val lastTs: Long = 0,
    val isBot: Boolean = false,
    val username: String = "",
    val commandsJson: String = "", // bot's published commands JSON, "" for people
)

data class ChatMessage(
    val id: Long,
    val contactPub: String,
    val mine: Boolean,
    val body: String,
    val ts: Long,
    val status: String, // "sent", "queued", "received"
    val senderName: String = "",
    val kind: String = "text", // "text" or "sticker"
    val buttonsJson: String = "", // JSON array of {"label","data"} from a bot, "" if none
)

data class GroupChat(
    val groupId: String,
    val name: String,
    val groupKeyB64: String,
    val isPublic: Boolean,
    val createdAt: Long = 0,
    val lastMessage: String = "",
    val lastTs: Long = 0,
    val topic: String = "",
)

/** A bot created on this phone via the N3x BotFather chat. privKeyEnc is
 *  the bot's X25519 private key encrypted with the Android Keystore key
 *  (see IdentityStore.encryptSecret) - never stored in the clear. */
data class CreatedBot(
    val username: String,
    val displayName: String,
    val pubKeyB64: String,
    val privKeyEnc: String,
    val createdAt: Long = 0,
)

data class GroupMember(
    val groupId: String,
    val keyHash: String,
    val displayName: String,
    val pubB64: String = "",
)

/** Local-only storage: contacts, groups and message history never leave the
 *  phone except as ciphertext sent through the relay.
 *  Group conversations live in the same messages table under the pseudo
 *  conversation key "group:<groupId>". */
class Db(context: Context) : SQLiteOpenHelper(context, "n3xchat.db", null, 2) {

    companion object {
        fun groupConv(groupId: String): String = "group:$groupId"
        fun isGroupConv(conv: String): Boolean = conv.startsWith("group:")
        fun groupIdOf(conv: String): String = conv.removePrefix("group:")
    }

    override fun onCreate(db: SQLiteDatabase) {
        createContactsAndMessages(db)
        createGroupTables(db)
        createBotTables(db)
    }

    private fun createBotTables(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS created_bots(" +
                "username TEXT PRIMARY KEY, name TEXT NOT NULL, pub TEXT NOT NULL, " +
                "priv_enc TEXT NOT NULL, created_at INTEGER NOT NULL DEFAULT 0)"
        )
    }

    private fun createContactsAndMessages(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE contacts(" +
                "pub TEXT PRIMARY KEY, name TEXT NOT NULL, keyhash TEXT NOT NULL, " +
                "is_bot INTEGER NOT NULL DEFAULT 0, username TEXT NOT NULL DEFAULT '', " +
                "commands TEXT NOT NULL DEFAULT '')"
        )
        db.execSQL(
            "CREATE TABLE messages(" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, contact_pub TEXT NOT NULL, " +
                "mine INTEGER NOT NULL, body TEXT NOT NULL, ts INTEGER NOT NULL, " +
                "status TEXT NOT NULL, sender_name TEXT NOT NULL DEFAULT '', " +
                "kind TEXT NOT NULL DEFAULT 'text', buttons TEXT NOT NULL DEFAULT '')"
        )
    }

    private fun createGroupTables(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS groups(" +
                "group_id TEXT PRIMARY KEY, name TEXT NOT NULL, group_key TEXT NOT NULL, " +
                "is_public INTEGER NOT NULL DEFAULT 0, created_at INTEGER NOT NULL DEFAULT 0, " +
                "topic TEXT NOT NULL DEFAULT '')"
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS group_members(" +
                "group_id TEXT NOT NULL, keyhash TEXT NOT NULL, name TEXT NOT NULL, " +
                "pub TEXT NOT NULL DEFAULT '', PRIMARY KEY(group_id, keyhash))"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1 -> v2: keep all v0.1 contacts/messages, add group tables and the
        // sender/kind columns used by group chats and stickers.
        if (oldVersion < 2) {
            createGroupTables(db)
            createBotTables(db)
            db.execSQL("ALTER TABLE messages ADD COLUMN sender_name TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE messages ADD COLUMN kind TEXT NOT NULL DEFAULT 'text'")
            db.execSQL("ALTER TABLE contacts ADD COLUMN is_bot INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE contacts ADD COLUMN username TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE contacts ADD COLUMN commands TEXT NOT NULL DEFAULT ''")
            db.execSQL("ALTER TABLE messages ADD COLUMN buttons TEXT NOT NULL DEFAULT ''")
        }
    }

    fun addContact(contact: Contact) {
        writableDatabase.insertWithOnConflict(
            "contacts", null,
            ContentValues().apply {
                put("pub", contact.publicKeyB64)
                put("name", contact.name)
                put("keyhash", contact.keyHash)
                put("is_bot", if (contact.isBot) 1 else 0)
                put("username", contact.username)
                put("commands", contact.commandsJson)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    fun contacts(): List<Contact> {
        val out = mutableListOf<Contact>()
        readableDatabase.rawQuery(
            "SELECT c.pub, c.name, c.keyhash, " +
                "(SELECT body FROM messages m WHERE m.contact_pub = c.pub ORDER BY ts DESC LIMIT 1), " +
                "(SELECT ts FROM messages m WHERE m.contact_pub = c.pub ORDER BY ts DESC LIMIT 1), " +
                "c.is_bot, c.username, c.commands " +
                "FROM contacts c ORDER BY 5 DESC, c.name ASC",
            null,
        ).use { cur ->
            while (cur.moveToNext()) {
                out += Contact(
                    publicKeyB64 = cur.getString(0),
                    name = cur.getString(1),
                    keyHash = cur.getString(2),
                    lastMessage = cur.getString(3) ?: "",
                    lastTs = cur.getLong(4),
                    isBot = cur.getInt(5) == 1,
                    username = cur.getString(6) ?: "",
                    commandsJson = cur.getString(7) ?: "",
                )
            }
        }
        return out
    }

    fun contactByHash(keyHash: String): Contact? {
        readableDatabase.rawQuery(
            "SELECT pub, name, keyhash, is_bot, username, commands FROM contacts WHERE keyhash = ?", arrayOf(keyHash)
        ).use { cur ->
            if (!cur.moveToFirst()) return null
            return Contact(
                cur.getString(0), cur.getString(1), cur.getString(2),
                isBot = cur.getInt(3) == 1, username = cur.getString(4) ?: "",
                commandsJson = cur.getString(5) ?: "",
            )
        }
    }

    // ---- groups ----

    fun addGroup(group: GroupChat) {
        writableDatabase.insertWithOnConflict(
            "groups", null,
            ContentValues().apply {
                put("group_id", group.groupId)
                put("name", group.name)
                put("group_key", group.groupKeyB64)
                put("is_public", if (group.isPublic) 1 else 0)
                put("created_at", group.createdAt)
                put("topic", group.topic)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    fun groups(): List<GroupChat> {
        val out = mutableListOf<GroupChat>()
        readableDatabase.rawQuery(
            "SELECT g.group_id, g.name, g.group_key, g.is_public, g.created_at, g.topic, " +
                "(SELECT body FROM messages m WHERE m.contact_pub = 'group:' || g.group_id ORDER BY ts DESC LIMIT 1), " +
                "(SELECT ts FROM messages m WHERE m.contact_pub = 'group:' || g.group_id ORDER BY ts DESC LIMIT 1) " +
                "FROM groups g ORDER BY 8 DESC, g.name ASC",
            null,
        ).use { cur ->
            while (cur.moveToNext()) {
                out += GroupChat(
                    groupId = cur.getString(0),
                    name = cur.getString(1),
                    groupKeyB64 = cur.getString(2),
                    isPublic = cur.getInt(3) == 1,
                    createdAt = cur.getLong(4),
                    topic = cur.getString(5) ?: "",
                    lastMessage = cur.getString(6) ?: "",
                    lastTs = cur.getLong(7),
                )
            }
        }
        return out
    }

    fun groupById(groupId: String): GroupChat? = groups().firstOrNull { it.groupId == groupId }

    fun setGroupMembers(groupId: String, members: List<GroupMember>) {
        val db = writableDatabase
        db.delete("group_members", "group_id = ?", arrayOf(groupId))
        for (m in members) {
            db.insertWithOnConflict(
                "group_members", null,
                ContentValues().apply {
                    put("group_id", groupId)
                    put("keyhash", m.keyHash)
                    put("name", m.displayName)
                    put("pub", m.pubB64)
                },
                SQLiteDatabase.CONFLICT_REPLACE,
            )
        }
    }

    fun addGroupMember(member: GroupMember) {
        writableDatabase.insertWithOnConflict(
            "group_members", null,
            ContentValues().apply {
                put("group_id", member.groupId)
                put("keyhash", member.keyHash)
                put("name", member.displayName)
                put("pub", member.pubB64)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    fun groupMembers(groupId: String): List<GroupMember> {
        val out = mutableListOf<GroupMember>()
        readableDatabase.rawQuery(
            "SELECT keyhash, name, pub FROM group_members WHERE group_id = ? ORDER BY name ASC",
            arrayOf(groupId),
        ).use { cur ->
            while (cur.moveToNext()) {
                out += GroupMember(groupId, cur.getString(0), cur.getString(1), cur.getString(2) ?: "")
            }
        }
        return out
    }

    // ---- created bots (BotFather) ----

    fun addCreatedBot(bot: CreatedBot) {
        writableDatabase.insertWithOnConflict(
            "created_bots", null,
            ContentValues().apply {
                put("username", bot.username)
                put("name", bot.displayName)
                put("pub", bot.pubKeyB64)
                put("priv_enc", bot.privKeyEnc)
                put("created_at", bot.createdAt)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    fun createdBots(): List<CreatedBot> {
        val out = mutableListOf<CreatedBot>()
        readableDatabase.rawQuery(
            "SELECT username, name, pub, priv_enc, created_at FROM created_bots ORDER BY created_at ASC",
            null,
        ).use { cur ->
            while (cur.moveToNext()) {
                out += CreatedBot(cur.getString(0), cur.getString(1), cur.getString(2), cur.getString(3), cur.getLong(4))
            }
        }
        return out
    }

    fun createdBot(username: String): CreatedBot? =
        createdBots().firstOrNull { it.username == username }

    fun deleteCreatedBot(username: String) {
        writableDatabase.delete("created_bots", "username = ?", arrayOf(username))
    }

    // ---- messages ----

    fun addMessage(
        contactPub: String,
        mine: Boolean,
        body: String,
        ts: Long,
        status: String,
        senderName: String = "",
        kind: String = "text",
        buttonsJson: String = "",
    ): Long =
        writableDatabase.insert(
            "messages", null,
            ContentValues().apply {
                put("contact_pub", contactPub)
                put("mine", if (mine) 1 else 0)
                put("body", body)
                put("ts", ts)
                put("status", status)
                put("sender_name", senderName)
                put("kind", kind)
                put("buttons", buttonsJson)
            },
        )

    fun messages(contactPub: String): List<ChatMessage> {
        val out = mutableListOf<ChatMessage>()
        readableDatabase.rawQuery(
            "SELECT id, mine, body, ts, status, sender_name, kind, buttons FROM messages WHERE contact_pub = ? ORDER BY ts ASC, id ASC",
            arrayOf(contactPub),
        ).use { cur ->
            while (cur.moveToNext()) {
                out += ChatMessage(
                    id = cur.getLong(0),
                    contactPub = contactPub,
                    mine = cur.getInt(1) == 1,
                    body = cur.getString(2),
                    ts = cur.getLong(3),
                    status = cur.getString(4),
                    senderName = cur.getString(5) ?: "",
                    kind = cur.getString(6) ?: "text",
                    buttonsJson = cur.getString(7) ?: "",
                )
            }
        }
        return out
    }

    fun queuedMessages(): List<ChatMessage> {
        val out = mutableListOf<ChatMessage>()
        readableDatabase.rawQuery(
            "SELECT id, contact_pub, body, ts, sender_name, kind FROM messages WHERE status = 'queued' ORDER BY ts ASC",
            null,
        ).use { cur ->
            while (cur.moveToNext()) {
                out += ChatMessage(
                    cur.getLong(0), cur.getString(1), true, cur.getString(2), cur.getLong(3), "queued",
                    senderName = cur.getString(4) ?: "",
                    kind = cur.getString(5) ?: "text",
                )
            }
        }
        return out
    }

    fun setMessageStatus(id: Long, status: String) {
        writableDatabase.update(
            "messages",
            ContentValues().apply { put("status", status) },
            "id = ?", arrayOf(id.toString()),
        )
    }
}
