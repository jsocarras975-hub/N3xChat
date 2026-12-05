package com.n3xchat.app

import android.content.Context
import org.json.JSONObject
import java.util.Base64

/** Shared single Db instance for the whole app. */
object AppDb {
    @Volatile private var instance: Db? = null
    fun get(context: Context): Db =
        instance ?: synchronized(this) {
            instance ?: Db(context.applicationContext).also { instance = it }
        }
}

/**
 * An invite is a self-contained text code (also shown as a QR):
 * "N3XCHAT1:" + base64url(JSON{v, name, pub, relay}). Anyone holding it can
 * add the owner as a contact. It contains only public information.
 */
object Invite {
    private const val PREFIX = "N3XCHAT1:"

    fun encode(name: String, publicKey: ByteArray, relayUrl: String): String {
        val json = JSONObject()
            .put("v", 1)
            .put("name", name)
            .put("pub", Crypto.b64(publicKey))
            .put("relay", relayUrl)
            .toString()
        return PREFIX + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(json.toByteArray(Charsets.UTF_8))
    }

    fun decode(code: String): Contact? {
        return try {
            val trimmed = code.trim()
            val jsonText = if (trimmed.startsWith(PREFIX)) {
                String(Base64.getUrlDecoder().decode(trimmed.removePrefix(PREFIX)), Charsets.UTF_8)
            } else {
                trimmed
            }
            val o = JSONObject(jsonText)
            val pub = Crypto.unb64(o.getString("pub"))
            if (pub.size != 32) return null
            Contact(
                publicKeyB64 = Crypto.b64(pub),
                name = o.optString("name", "Unknown"),
                keyHash = Crypto.keyHash(pub),
            )
        } catch (e: Exception) {
            null
        }
    }
}

/** Sending, retrying queued messages, and fetching new ones from the relay. */
object Sync {

    fun sendMessage(context: Context, contact: Contact, text: String): Boolean {
        val store = IdentityStore(context)
        val db = AppDb.get(context)
        val id = db.addMessage(contact.publicKeyB64, true, text, System.currentTimeMillis(), "queued")
        return deliver(context, store, db, contact, id, text)
    }

    private fun deliver(
        context: Context,
        store: IdentityStore,
        db: Db,
        contact: Contact,
        messageId: Long,
        text: String,
    ): Boolean {
        return try {
            val key = Crypto.sharedKey(store.privateKey(), Crypto.unb64(contact.publicKeyB64))
            val sealed = Crypto.encrypt(key, text)
            val ok = RelayClient(store.relayUrl).send(
                toHash = contact.keyHash,
                fromHash = store.myKeyHash(),
                nonceB64 = Crypto.b64(sealed.nonce),
                ciphertextB64 = Crypto.b64(sealed.ciphertext),
            )
            if (ok) db.setMessageStatus(messageId, "sent")
            ok
        } catch (e: Exception) {
            false
        }
    }

    /** One sync pass: register, retry queued sends, fetch + decrypt inbox.
     *  Returns true if anything changed locally. Never throws. */
    fun syncNow(context: Context): Boolean {
        val store = IdentityStore(context)
        if (!store.hasIdentity) return false
        val db = AppDb.get(context)
        var changed = false
        try {
            val relay = RelayClient(store.relayUrl)
            relay.register(store.myKeyHash())

            val contactsByPub = db.contacts().associateBy { it.publicKeyB64 }
            for (queued in db.queuedMessages()) {
                val contact = contactsByPub[queued.contactPub] ?: continue
                if (deliver(context, store, db, contact, queued.id, queued.body)) changed = true
            }

            val myPriv = store.privateKey()
            for (env in relay.fetchInbox(store.myKeyHash())) {
                val contact = db.contactByHash(env.from) ?: continue // unknown sender: drop
                try {
                    val key = Crypto.sharedKey(myPriv, Crypto.unb64(contact.publicKeyB64))
                    val body = Crypto.decrypt(
                        key,
                        Crypto.unb64(env.nonceB64),
                        Crypto.unb64(env.ciphertextB64),
                    )
                    db.addMessage(contact.publicKeyB64, false, body, env.ts, "received")
                    changed = true
                } catch (e: Exception) {
                    // Undecryptable envelope: drop it.
                }
            }
        } catch (e: Exception) {
            // Relay unreachable (e.g. placeholder URL): stay silent, local data is fine.
        }
        return changed
    }
}
