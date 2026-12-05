package com.n3xchat.app

import android.content.Context
import org.json.JSONArray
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

/**
 * A bot token, issued by the in-app N3x BotFather chat. Format:
 * "n3xbot1_" + base64url(JSON{v:1, username, pub, priv, relay}) where pub
 * and priv are the bot's X25519 keys in base64. The token IS the bot's
 * credential: whoever holds it can run the bot. The Node SDK
 * (bots/bot-api.js) parses exactly this format; the round-trip is covered
 * by bots/interop-test.js.
 */
object BotToken {
    private const val PREFIX = "n3xbot1_"

    data class Parsed(val username: String, val pubKeyB64: String, val privKeyB64: String, val relayUrl: String)

    fun encode(username: String, pubKey: ByteArray, privKey: ByteArray, relayUrl: String): String {
        val json = JSONObject()
            .put("v", 1)
            .put("username", username)
            .put("pub", Crypto.b64(pubKey))
            .put("priv", Crypto.b64(privKey))
            .put("relay", relayUrl)
            .toString()
        return PREFIX + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(json.toByteArray(Charsets.UTF_8))
    }

    fun decode(token: String): Parsed? {
        return try {
            val trimmed = token.trim()
            if (!trimmed.startsWith(PREFIX)) return null
            val o = JSONObject(
                String(Base64.getUrlDecoder().decode(trimmed.removePrefix(PREFIX)), Charsets.UTF_8)
            )
            Parsed(
                username = o.getString("username"),
                pubKeyB64 = o.getString("pub"),
                privKeyB64 = o.getString("priv"),
                relayUrl = o.optString("relay", ""),
            )
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * Wire formats (v0.2):
 * - 1:1 text: the plain text itself (identical to v0.1, so old messages and
 *   a v0.1 peer still work).
 * - 1:1 sticker: JSON {"kind":"sticker","text":"<emoji>"} pairwise-encrypted.
 *   A v0.1 peer would just show the JSON text; v0.2 parses it.
 * - Group invite: GROUP_INVITE_MARKER + JSON, pairwise-encrypted to each
 *   member. Carries the group key. Intercepted on receive, never shown.
 * - Group message (private AND public - one unified transport): JSON
 *   {"type":"group",...} encrypted with the group's raw AES-256 key, then
 *   fanned out as one ordinary relay envelope per member. The receiver
 *   tries its known group keys first; on a match it routes the payload to
 *   that group. This is what lets public-group members who are NOT 1:1
 *   contacts exchange messages.
 */
/**
 * v0.4 Kik Live transport hub. Live payloads (live_offer, live_answer,
 * live_ice, live_chat, live_react) travel as ordinary relay envelopes,
 * AES-256-GCM-encrypted with the per-stream live key (a raw AES key the
 * host generates and the backend hands to anyone who can see the listing -
 * so Live payloads are NOT end-to-end encrypted; see docs/PROTOCOL.md).
 * Sync decrypts them during its inbox pass and queues them here; the Live
 * screens drain the queue on their fast (~1s) poll loop. Payloads are
 * never written to the message database.
 */
object LiveBus {

    data class Event(val payload: JSONObject, val fromHash: String)

    private val keys = mutableMapOf<String, String>() // liveId -> liveKeyB64
    private val pending = mutableListOf<Event>()

    @Synchronized
    fun registerKey(liveId: String, keyB64: String) {
        keys[liveId] = keyB64
    }

    @Synchronized
    fun unregisterKey(liveId: String) {
        keys.remove(liveId)
        pending.removeAll { it.payload.optString("liveId") == liveId }
    }

    @Synchronized
    fun snapshotKeys(): Map<String, String> = HashMap(keys)

    @Synchronized
    fun dispatch(payload: JSONObject, fromHash: String) {
        if (pending.size < 500) pending += Event(payload, fromHash)
    }

    @Synchronized
    fun drain(): List<Event> {
        val out = pending.toList()
        pending.clear()
        return out
    }
}

object Sync {

    const val GROUP_INVITE_MARKER = "\u0001GROUP_INVITE:"

    // ---- 1:1 ----

    fun sendMessage(context: Context, contact: Contact, text: String, kind: String = "text"): Boolean {
        val store = IdentityStore(context)
        val db = AppDb.get(context)
        val id = db.addMessage(
            contact.publicKeyB64, true, text, System.currentTimeMillis(), "queued",
            senderName = store.displayName, kind = kind,
        )
        return deliverPairwise(store, db, contact, id, wireFor(text, kind))
    }

    private fun wireFor(text: String, kind: String): String =
        if (kind == "sticker") {
            JSONObject().put("kind", "sticker").put("text", text).toString()
        } else {
            text
        }

    private fun deliverPairwise(
        store: IdentityStore,
        db: Db,
        contact: Contact,
        messageId: Long,
        wireText: String,
    ): Boolean {
        return try {
            val key = Crypto.sharedKey(store.privateKey(), Crypto.unb64(contact.publicKeyB64))
            val sealed = Crypto.encrypt(key, wireText)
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

    /** Sends a bot-button tap back to the bot as an encrypted callback
     *  payload {"type":"callback","data":...,"label":...}. The tap is shown
     *  in the local chat as a small "button" line; the payload itself is not
     *  rendered as a message. */
    fun sendCallback(context: Context, contact: Contact, label: String, data: String): Boolean {
        val store = IdentityStore(context)
        val db = AppDb.get(context)
        val id = db.addMessage(
            contact.publicKeyB64, true, "🔘 $label", System.currentTimeMillis(), "queued",
            senderName = store.displayName, kind = "text",
        )
        val wire = JSONObject()
            .put("type", "callback")
            .put("data", data)
            .put("label", label)
            .put("from", store.myKeyHash())
            .toString()
        return deliverPairwise(store, db, contact, id, wire)
    }

    // ---- v0.4 Kik Live ----

    /** Sends one live payload (signaling, chat or reaction) to a single
     *  participant, encrypted with the stream's live key. Not stored. */
    fun sendLivePayload(context: Context, toHash: String, liveKeyB64: String, payload: JSONObject): Boolean {
        return try {
            val store = IdentityStore(context)
            val sealed = Crypto.encrypt(Crypto.rawKeyB64(liveKeyB64), payload.toString())
            RelayClient(store.relayUrl).send(
                toHash = toHash,
                fromHash = store.myKeyHash(),
                nonceB64 = Crypto.b64(sealed.nonce),
                ciphertextB64 = Crypto.b64(sealed.ciphertext),
            )
        } catch (e: Exception) {
            false
        }
    }

    /** Broadcasts a live payload to several participants (chat / reactions). */
    fun sendLiveBroadcast(context: Context, toHashes: List<String>, liveKeyB64: String, payload: JSONObject) {
        val store = IdentityStore(context)
        val myHash = store.myKeyHash()
        for (to in toHashes.distinct()) {
            if (to != myHash) sendLivePayload(context, to, liveKeyB64, payload)
        }
    }

    /** Tries the registered live keys on this envelope. Returns true if it
     *  was a live payload (dispatched to LiveBus, never stored). */
    private fun tryLiveDecrypt(env: Envelope): Boolean {
        val keys = LiveBus.snapshotKeys()
        if (keys.isEmpty()) return false
        val nonce = try { Crypto.unb64(env.nonceB64) } catch (e: Exception) { return false }
        val ct = try { Crypto.unb64(env.ciphertextB64) } catch (e: Exception) { return false }
        for ((liveId, keyB64) in keys) {
            val plain = try {
                Crypto.decrypt(Crypto.rawKeyB64(keyB64), nonce, ct)
            } catch (e: Exception) {
                continue
            }
            val o = try { JSONObject(plain) } catch (e: Exception) { continue }
            val type = o.optString("type")
            if (!type.startsWith("live_") || o.optString("liveId") != liveId) continue
            LiveBus.dispatch(o, env.from)
            return true
        }
        return false
    }

    /** Pairwise-encrypted control send that is NOT stored as a chat message. */
    private fun sendPairwiseRaw(store: IdentityStore, contact: Contact, wireText: String): Boolean {
        return try {
            val key = Crypto.sharedKey(store.privateKey(), Crypto.unb64(contact.publicKeyB64))
            val sealed = Crypto.encrypt(key, wireText)
            RelayClient(store.relayUrl).send(
                toHash = contact.keyHash,
                fromHash = store.myKeyHash(),
                nonceB64 = Crypto.b64(sealed.nonce),
                ciphertextB64 = Crypto.b64(sealed.ciphertext),
            )
        } catch (e: Exception) {
            false
        }
    }

    // ---- groups ----

    fun createGroup(
        context: Context,
        name: String,
        contacts: List<Contact>,
        isPublic: Boolean,
        topic: String,
    ): GroupChat? {
        return try {
            val store = IdentityStore(context)
            val db = AppDb.get(context)
            val groupId = Crypto.newGroupId()
            val groupKeyB64 = Crypto.newGroupKeyB64()
            val group = GroupChat(
                groupId = groupId,
                name = name,
                groupKeyB64 = groupKeyB64,
                isPublic = isPublic,
                createdAt = System.currentTimeMillis(),
                topic = topic,
            )
            val myPub = store.publicKey ?: return null
            val members = mutableListOf(
                GroupMember(groupId, store.myKeyHash(), store.displayName, Crypto.b64(myPub))
            )
            for (c in contacts) members += GroupMember(groupId, c.keyHash, c.name, c.publicKeyB64)
            db.addGroup(group)
            db.setGroupMembers(groupId, members)

            // Distribute the group key to each member over the existing
            // pairwise-encrypted 1:1 channel.
            val membersJson = JSONArray()
            for (m in members) {
                membersJson.put(
                    JSONObject()
                        .put("keyHash", m.keyHash)
                        .put("displayName", m.displayName)
                        .put("pub", m.pubB64)
                )
            }
            val inviteJson = JSONObject()
                .put("type", "group_invite")
                .put("groupId", groupId)
                .put("groupName", name)
                .put("groupKeyB64", groupKeyB64)
                .put("isPublic", isPublic)
                .put("topic", topic)
                .put("members", membersJson)
                .toString()
            for (c in contacts) {
                sendPairwiseRaw(store, c, GROUP_INVITE_MARKER + inviteJson)
            }

            if (isPublic) {
                val relay = RelayClient(store.relayUrl)
                relay.publishPublicGroup(group, store.myKeyHash())
                relay.joinPublicGroup(groupId, store.myKeyHash(), store.displayName)
            }
            group
        } catch (e: Exception) {
            null
        }
    }

    fun joinPublicGroup(context: Context, listing: PublicGroupListing): Boolean {
        return try {
            val store = IdentityStore(context)
            val db = AppDb.get(context)
            val group = GroupChat(
                groupId = listing.groupId,
                name = listing.name,
                groupKeyB64 = listing.groupKeyB64,
                isPublic = true,
                createdAt = System.currentTimeMillis(),
                topic = listing.topic,
            )
            db.addGroup(group)
            val relay = RelayClient(store.relayUrl)
            val joined = relay.joinPublicGroup(listing.groupId, store.myKeyHash(), store.displayName)
            val members = (joined?.members ?: listing.members).toMutableList()
            val myPub = store.publicKey
            if (members.none { it.keyHash == store.myKeyHash() }) {
                members += GroupMember(
                    listing.groupId, store.myKeyHash(), store.displayName,
                    if (myPub != null) Crypto.b64(myPub) else "",
                )
            }
            db.setGroupMembers(listing.groupId, members)
            true
        } catch (e: Exception) {
            false
        }
    }

    fun sendGroupMessage(context: Context, group: GroupChat, text: String, kind: String = "text"): Boolean {
        val store = IdentityStore(context)
        val db = AppDb.get(context)
        val conv = Db.groupConv(group.groupId)
        val id = db.addMessage(
            conv, true, text, System.currentTimeMillis(), "queued",
            senderName = store.displayName, kind = kind,
        )
        val ok = deliverGroup(store, db, group, text, kind)
        if (ok) db.setMessageStatus(id, "sent")
        return ok
    }

    /** Encrypts the payload once with the group key and fans it out to every
     *  member except me. For public groups the member list is refreshed from
     *  the relay listing first (re-publishing if the relay was restarted). */
    private fun deliverGroup(store: IdentityStore, db: Db, group: GroupChat, text: String, kind: String): Boolean {
        return try {
            val relay = RelayClient(store.relayUrl)
            if (group.isPublic) {
                val listing = relay.fetchPublicGroups().firstOrNull { it.groupId == group.groupId }
                if (listing == null) {
                    relay.publishPublicGroup(group, store.myKeyHash())
                    relay.joinPublicGroup(group.groupId, store.myKeyHash(), store.displayName)
                } else if (listing.members.isNotEmpty()) {
                    val known = db.groupMembers(group.groupId).associateBy { it.keyHash }
                    val merged = listing.members.map { m ->
                        GroupMember(group.groupId, m.keyHash, m.displayName, known[m.keyHash]?.pubB64 ?: m.pubB64)
                    }.toMutableList()
                    for (local in db.groupMembers(group.groupId)) {
                        if (merged.none { it.keyHash == local.keyHash }) merged += local
                    }
                    db.setGroupMembers(group.groupId, merged)
                }
            }
            val payload = JSONObject()
                .put("type", "group")
                .put("groupId", group.groupId)
                .put("senderName", store.displayName)
                .put("senderHash", store.myKeyHash())
                .put("text", text)
                .put("kind", kind)
                .put("ts", System.currentTimeMillis())
                .toString()
            val sealed = Crypto.encrypt(Crypto.rawKeyB64(group.groupKeyB64), payload)
            // FULL bot rights (Telegram privacy-mode OFF): a bot that is a
            // group member receives EVERY group message. Bots that the
            // sender has as a contact get a pairwise copy instead of the
            // group-key envelope - the copy lands in the bot's normal inbox
            // with a "[Group: name] sender:" prefix, so a bot built only on
            // the pairwise SDK hears everything. (Not stored in the sender's
            // 1:1 chat with the bot.) Bots that are members but NOT the
            // sender's contacts still get the group-key envelope; the SDK
            // can read those too once it has accepted the group invite.
            val botContacts = db.contacts().filter { it.isBot }.associateBy { it.keyHash }
            var any = false
            for (member in db.groupMembers(group.groupId)) {
                if (member.keyHash == store.myKeyHash()) continue
                if (botContacts.containsKey(member.keyHash)) continue // pairwise copy below
                if (relay.send(member.keyHash, store.myKeyHash(), Crypto.b64(sealed.nonce), Crypto.b64(sealed.ciphertext))) {
                    any = true
                }
            }
            for (member in db.groupMembers(group.groupId)) {
                val bot = botContacts[member.keyHash] ?: continue
                val note = if (kind == "sticker") {
                    "[Group: ${group.name}] ${store.displayName}: [sticker] $text"
                } else {
                    "[Group: ${group.name}] ${store.displayName}: $text"
                }
                if (sendPairwiseRaw(store, bot, note)) any = true
            }
            // A group of one (just me) has nobody to send to: count as sent.
            any || db.groupMembers(group.groupId).size <= 1
        } catch (e: Exception) {
            false
        }
    }

    // ---- receiving ----

    private fun handleGroupInvite(db: Db, jsonText: String): Boolean {
        return try {
            val o = JSONObject(jsonText)
            val groupId = o.getString("groupId")
            val group = GroupChat(
                groupId = groupId,
                name = o.optString("groupName", "Group"),
                groupKeyB64 = o.getString("groupKeyB64"),
                isPublic = o.optBoolean("isPublic", false),
                createdAt = System.currentTimeMillis(),
                topic = o.optString("topic", ""),
            )
            db.addGroup(group)
            val members = mutableListOf<GroupMember>()
            val arr = o.optJSONArray("members")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val m = arr.getJSONObject(i)
                    members += GroupMember(
                        groupId,
                        m.optString("keyHash", ""),
                        m.optString("displayName", "Member"),
                        m.optString("pub", ""),
                    )
                }
            }
            if (members.isNotEmpty()) db.setGroupMembers(groupId, members.filter { it.keyHash.isNotEmpty() })
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Tries every known group key on this envelope. Returns true if it was
     *  a group payload (handled or deliberately dropped, e.g. my own echo). */
    private fun tryGroupDecrypt(db: Db, myHash: String, env: Envelope): Boolean {
        val nonce = try { Crypto.unb64(env.nonceB64) } catch (e: Exception) { return false }
        val ct = try { Crypto.unb64(env.ciphertextB64) } catch (e: Exception) { return false }
        for (group in db.groups()) {
            val plain = try {
                Crypto.decrypt(Crypto.rawKeyB64(group.groupKeyB64), nonce, ct)
            } catch (e: Exception) {
                continue
            }
            val o = try { JSONObject(plain) } catch (e: Exception) { continue }
            if (o.optString("type") != "group" || o.optString("groupId") != group.groupId) continue
            val senderHash = o.optString("senderHash", "")
            val senderName = o.optString("senderName", "Member")
            if (senderHash == myHash) return true // my own fan-out echo: drop
            if (senderHash.isNotEmpty() && db.groupMembers(group.groupId).none { it.keyHash == senderHash }) {
                // Unknown sender in a (public) group: record as group-only participant.
                db.addGroupMember(GroupMember(group.groupId, senderHash, senderName, ""))
            }
            db.addMessage(
                Db.groupConv(group.groupId), false,
                o.optString("text", ""), o.optLong("ts", env.ts), "received",
                senderName = senderName,
                kind = o.optString("kind", "text"),
            )
            return true
        }
        return false
    }

    /** One sync pass: register (+ directory re-register if opted in), retry
     *  queued sends, fetch + decrypt inbox. Returns true if anything changed
     *  locally. Never throws. */
    private val syncLock = Any()

    fun syncNow(context: Context): Boolean =
        synchronized(syncLock) { syncNowLocked(context) }

    private fun syncNowLocked(context: Context): Boolean {
        val store = IdentityStore(context)
        if (!store.hasIdentity) return false
        val db = AppDb.get(context)
        var changed = false
        try {
            val relay = RelayClient(store.relayUrl)
            relay.register(store.myKeyHash())
            if (store.username.isNotEmpty()) {
                val pub = store.publicKey
                if (pub != null) {
                    relay.registerDirectory(
                        DirectoryEntry(
                            username = store.username,
                            keyHash = store.myKeyHash(),
                            pubKeyB64 = Crypto.b64(pub),
                            displayName = store.displayName,
                            bio = store.bio,
                        )
                    )
                }
            }

            val contactsByPub = db.contacts().associateBy { it.publicKeyB64 }
            for (queued in db.queuedMessages()) {
                if (Db.isGroupConv(queued.contactPub)) {
                    val group = db.groupById(Db.groupIdOf(queued.contactPub)) ?: continue
                    if (deliverGroup(store, db, group, queued.body, queued.kind)) {
                        db.setMessageStatus(queued.id, "sent")
                        changed = true
                    }
                } else {
                    val contact = contactsByPub[queued.contactPub] ?: continue
                    if (deliverPairwise(store, db, contact, queued.id, wireFor(queued.body, queued.kind))) {
                        changed = true
                    }
                }
            }

            val myPriv = store.privateKey()
            val myHash = store.myKeyHash()
            for (env in relay.fetchInbox(myHash)) {
                // 1) Unified group transport: try known group keys first.
                if (tryGroupDecrypt(db, myHash, env)) {
                    changed = true
                    continue
                }
                // 1b) v0.4 Live payloads: try registered live keys. Live
                // participants are often not contacts, so this runs before
                // the pairwise contact check below.
                if (tryLiveDecrypt(env)) {
                    changed = true
                    continue
                }
                // 2) Pairwise messages from known contacts only.
                val contact = db.contactByHash(env.from) ?: continue // unknown sender: drop
                try {
                    val key = Crypto.sharedKey(myPriv, Crypto.unb64(contact.publicKeyB64))
                    val body = Crypto.decrypt(
                        key,
                        Crypto.unb64(env.nonceB64),
                        Crypto.unb64(env.ciphertextB64),
                    )
                    when {
                        body.startsWith(GROUP_INVITE_MARKER) -> {
                            if (handleGroupInvite(db, body.removePrefix(GROUP_INVITE_MARKER))) {
                                changed = true
                            }
                        }
                        body.startsWith("{") -> {
                            val o = try { JSONObject(body) } catch (e: Exception) { null }
                            when {
                                o == null -> {
                                    db.addMessage(contact.publicKeyB64, false, body, env.ts, "received")
                                }
                                o.optString("type") == "callback" -> {
                                    // Callbacks flow user -> bot, never bot -> user. Drop.
                                }
                                o.has("text") -> {
                                    // v0.2 payload: {"kind":"text"|"sticker","text":...,
                                    // "buttons":[{"label","data"}]} (buttons from bots).
                                    val k = if (o.optString("kind") == "sticker") "sticker" else "text"
                                    val buttons = o.optJSONArray("buttons")?.toString() ?: ""
                                    db.addMessage(
                                        contact.publicKeyB64, false, o.optString("text", ""), env.ts,
                                        "received", senderName = contact.name, kind = k,
                                        buttonsJson = buttons,
                                    )
                                }
                                else -> {
                                    db.addMessage(contact.publicKeyB64, false, body, env.ts, "received")
                                }
                            }
                            changed = true
                        }
                        else -> {
                            db.addMessage(contact.publicKeyB64, false, body, env.ts, "received")
                            changed = true
                        }
                    }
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
