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
)

data class ChatMessage(
    val id: Long,
    val contactPub: String,
    val mine: Boolean,
    val body: String,
    val ts: Long,
    val status: String, // "sent", "queued", "received"
)

/** Local-only storage: contacts and message history never leave the phone
 *  except as ciphertext sent through the relay. */
class Db(context: Context) : SQLiteOpenHelper(context, "n3xchat.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE contacts(" +
                "pub TEXT PRIMARY KEY, name TEXT NOT NULL, keyhash TEXT NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE messages(" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, contact_pub TEXT NOT NULL, " +
                "mine INTEGER NOT NULL, body TEXT NOT NULL, ts INTEGER NOT NULL, " +
                "status TEXT NOT NULL)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun addContact(contact: Contact) {
        writableDatabase.insertWithOnConflict(
            "contacts", null,
            ContentValues().apply {
                put("pub", contact.publicKeyB64)
                put("name", contact.name)
                put("keyhash", contact.keyHash)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        )
    }

    fun contacts(): List<Contact> {
        val out = mutableListOf<Contact>()
        readableDatabase.rawQuery(
            "SELECT c.pub, c.name, c.keyhash, " +
                "(SELECT body FROM messages m WHERE m.contact_pub = c.pub ORDER BY ts DESC LIMIT 1), " +
                "(SELECT ts FROM messages m WHERE m.contact_pub = c.pub ORDER BY ts DESC LIMIT 1) " +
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
                )
            }
        }
        return out
    }

    fun contactByHash(keyHash: String): Contact? {
        readableDatabase.rawQuery(
            "SELECT pub, name, keyhash FROM contacts WHERE keyhash = ?", arrayOf(keyHash)
        ).use { cur ->
            if (!cur.moveToFirst()) return null
            return Contact(cur.getString(0), cur.getString(1), cur.getString(2))
        }
    }

    fun addMessage(contactPub: String, mine: Boolean, body: String, ts: Long, status: String): Long =
        writableDatabase.insert(
            "messages", null,
            ContentValues().apply {
                put("contact_pub", contactPub)
                put("mine", if (mine) 1 else 0)
                put("body", body)
                put("ts", ts)
                put("status", status)
            },
        )

    fun messages(contactPub: String): List<ChatMessage> {
        val out = mutableListOf<ChatMessage>()
        readableDatabase.rawQuery(
            "SELECT id, mine, body, ts, status FROM messages WHERE contact_pub = ? ORDER BY ts ASC, id ASC",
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
                )
            }
        }
        return out
    }

    fun queuedMessages(): List<ChatMessage> {
        val out = mutableListOf<ChatMessage>()
        readableDatabase.rawQuery(
            "SELECT id, contact_pub, body, ts FROM messages WHERE status = 'queued' ORDER BY ts ASC",
            null,
        ).use { cur ->
            while (cur.moveToNext()) {
                out += ChatMessage(cur.getLong(0), cur.getString(1), true, cur.getString(2), cur.getLong(3), "queued")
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
