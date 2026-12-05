package com.n3xchat.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class Envelope(val from: String, val nonceB64: String, val ciphertextB64: String, val ts: Long)

data class BotCommand(val command: String, val description: String)

data class DirectoryEntry(
    val username: String,
    val keyHash: String,
    val pubKeyB64: String,
    val displayName: String,
    val bio: String,
    val isBot: Boolean = false,
    val commands: List<BotCommand> = emptyList(),
    val ownerKeyHash: String = "",
) {
    /** Commands as a JSON array string, for local storage on the Contact. */
    fun commandsJson(): String {
        val arr = JSONArray()
        for (c in commands) {
            arr.put(JSONObject().put("command", c.command).put("description", c.description))
        }
        return if (commands.isEmpty()) "" else arr.toString()
    }
}

data class PublicGroupListing(
    val groupId: String,
    val name: String,
    val topic: String,
    val creatorKeyHash: String,
    val groupKeyB64: String,
    val members: List<GroupMember>,
)

data class LiveViewer(val keyHash: String, val displayName: String)

/** A v0.4 Kik Live stream listing, as served by GET /live/list. liveKeyB64
 *  keys the live payload envelopes; it is visible to anyone who can see the
 *  listing, so Live payloads are NOT end-to-end encrypted (see PROTOCOL.md). */
data class LiveStream(
    val liveId: String,
    val hostKeyHash: String,
    val username: String,
    val displayName: String,
    val title: String,
    val visibility: String,
    val groupId: String,
    val liveKeyB64: String,
    val startedAt: Long,
    val viewerCount: Int,
    val viewers: List<LiveViewer>,
)

/**
 * Talks to the N3xChat relay: a store-and-forward box. The v0.1 routes only
 * ever see public-key hashes and ciphertext. The v0.2 directory and public
 * group routes are opt-in and DO publish profile/group data (see README).
 * Every call is best-effort - if the relay URL is still the placeholder or
 * the server is down, calls fail quietly and the app keeps working locally.
 */
class RelayClient(private val baseUrl: String) {

    private fun open(path: String, method: String): HttpURLConnection {
        val conn = URL(baseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.connectTimeout = 8_000
        conn.readTimeout = 8_000
        conn.setRequestProperty("Content-Type", "application/json")
        return conn
    }

    /** POST and return the HTTP status code (0 on network failure). */
    private fun postCode(path: String, body: JSONObject): Int {
        return try {
            val conn = open(path, "POST")
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            conn.responseCode
        } catch (e: Exception) {
            0
        }
    }

    private fun post(path: String, body: JSONObject): Boolean = postCode(path, body) in 200..299

    /** POST and return the parsed JSON body on 2xx, else null. */
    private fun postJson(path: String, body: JSONObject): JSONObject? {
        return try {
            val conn = open(path, "POST")
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) return null
            JSONObject(conn.inputStream.bufferedReader().readText())
        } catch (e: Exception) {
            null
        }
    }

    private fun getJson(path: String): JSONObject? {
        return try {
            val conn = open(path, "GET")
            if (conn.responseCode !in 200..299) return null
            JSONObject(conn.inputStream.bufferedReader().readText())
        } catch (e: Exception) {
            null
        }
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    fun register(keyHash: String): Boolean =
        post("/register", JSONObject().put("keyHash", keyHash))

    fun send(toHash: String, fromHash: String, nonceB64: String, ciphertextB64: String): Boolean =
        post(
            "/send",
            JSONObject()
                .put("to", toHash)
                .put("from", fromHash)
                .put("nonce", nonceB64)
                .put("ciphertext", ciphertextB64),
        )

    /** Fetches (and thereby deletes, server-side) all pending envelopes. */
    fun fetchInbox(keyHash: String): List<Envelope> {
        return try {
            val conn = open("/inbox/$keyHash", "GET")
            if (conn.responseCode !in 200..299) return emptyList()
            val text = conn.inputStream.bufferedReader().readText()
            val arr: JSONArray = JSONObject(text).optJSONArray("messages") ?: return emptyList()
            val out = mutableListOf<Envelope>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out += Envelope(
                    from = o.getString("from"),
                    nonceB64 = o.getString("nonce"),
                    ciphertextB64 = o.getString("ciphertext"),
                    ts = o.optLong("ts", System.currentTimeMillis()),
                )
            }
            out
        } catch (e: Exception) {
            emptyList()
        }
    }

    // ---- v0.2 directory ----

    /** Returns HTTP status: 200 ok (created or updated), 409 username taken, 0 network. */
    fun registerDirectory(entry: DirectoryEntry): Int {
        val cmds = JSONArray()
        for (c in entry.commands) {
            cmds.put(JSONObject().put("command", c.command).put("description", c.description))
        }
        return postCode(
            "/directory/register",
            JSONObject()
                .put("username", entry.username)
                .put("keyHash", entry.keyHash)
                .put("pubKey", entry.pubKeyB64)
                .put("displayName", entry.displayName)
                .put("bio", entry.bio)
                .put("isBot", entry.isBot)
                .put("commands", cmds)
                .put("ownerKeyHash", entry.ownerKeyHash),
        )
    }

    /** Removes a directory entry; the relay requires the entry's own keyHash. */
    fun removeDirectory(username: String, keyHash: String): Int =
        postCode(
            "/directory/remove",
            JSONObject().put("username", username).put("keyHash", keyHash),
        )

    fun lookupDirectory(username: String): DirectoryEntry? {
        val o = getJson("/directory/lookup?username=${enc(username)}") ?: return null
        val e = o.optJSONObject("entry") ?: return null
        return entryFrom(e)
    }

    fun searchDirectory(query: String): List<DirectoryEntry> {
        val o = getJson("/directory/search?q=${enc(query)}") ?: return emptyList()
        val arr = o.optJSONArray("results") ?: return emptyList()
        val out = mutableListOf<DirectoryEntry>()
        for (i in 0 until arr.length()) entryFrom(arr.getJSONObject(i))?.let { out += it }
        return out
    }

    private fun entryFrom(o: JSONObject): DirectoryEntry? {
        val pub = o.optString("pubKey", "")
        if (pub.isEmpty()) return null
        val cmds = mutableListOf<BotCommand>()
        val arr = o.optJSONArray("commands")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val c = arr.getJSONObject(i)
                val name = c.optString("command", "")
                if (name.isNotEmpty()) cmds += BotCommand(name, c.optString("description", ""))
            }
        }
        return DirectoryEntry(
            username = o.optString("username", ""),
            keyHash = o.optString("keyHash", ""),
            pubKeyB64 = pub,
            displayName = o.optString("displayName", ""),
            bio = o.optString("bio", ""),
            isBot = o.optBoolean("isBot", false),
            commands = cmds,
            ownerKeyHash = o.optString("ownerKeyHash", ""),
        )
    }

    // ---- v0.2 public groups ----

    fun publishPublicGroup(group: GroupChat, creatorKeyHash: String): Boolean =
        post(
            "/groups/public",
            JSONObject()
                .put("groupId", group.groupId)
                .put("name", group.name)
                .put("topic", group.topic)
                .put("creatorKeyHash", creatorKeyHash)
                .put("groupKeyB64", group.groupKeyB64),
        )

    fun joinPublicGroup(groupId: String, keyHash: String, displayName: String): PublicGroupListing? {
        val o = postJson(
            "/groups/public/join",
            JSONObject().put("groupId", groupId).put("keyHash", keyHash).put("displayName", displayName),
        ) ?: return null
        val g = o.optJSONObject("group") ?: return null
        return listingFrom(g)
    }

    fun fetchPublicGroups(): List<PublicGroupListing> {
        val o = getJson("/groups/public") ?: return emptyList()
        val arr = o.optJSONArray("groups") ?: return emptyList()
        val out = mutableListOf<PublicGroupListing>()
        for (i in 0 until arr.length()) listingFrom(arr.getJSONObject(i))?.let { out += it }
        return out
    }

    // ---- v0.4 Kik Live ----

    fun liveStart(
        liveId: String,
        hostKeyHash: String,
        username: String,
        displayName: String,
        title: String,
        visibility: String,
        groupId: String,
        liveKeyB64: String,
    ): LiveStream? {
        val o = postJson(
            "/live/start",
            JSONObject()
                .put("liveId", liveId)
                .put("hostKeyHash", hostKeyHash)
                .put("username", username)
                .put("displayName", displayName)
                .put("title", title)
                .put("visibility", visibility)
                .put("groupId", groupId)
                .put("liveKeyB64", liveKeyB64),
        ) ?: return null
        val s = o.optJSONObject("stream") ?: return null
        return liveFrom(s)
    }

    /** Returns the viewer count, or -1 on failure (incl. stream gone). */
    fun liveHeartbeat(liveId: String, hostKeyHash: String): Int {
        val o = postJson(
            "/live/heartbeat",
            JSONObject().put("liveId", liveId).put("hostKeyHash", hostKeyHash),
        ) ?: return -1
        return o.optInt("viewerCount", -1)
    }

    fun liveEnd(liveId: String, hostKeyHash: String): Boolean =
        post("/live/end", JSONObject().put("liveId", liveId).put("hostKeyHash", hostKeyHash))

    /** Joins a stream; null on failure, including 409 "stream full" (cap 8). */
    fun liveJoin(liveId: String, viewerKeyHash: String, displayName: String): LiveStream? {
        val o = postJson(
            "/live/join",
            JSONObject().put("liveId", liveId).put("viewerKeyHash", viewerKeyHash)
                .put("displayName", displayName),
        ) ?: return null
        val s = o.optJSONObject("stream") ?: return null
        return liveFrom(s)
    }

    fun liveLeave(liveId: String, viewerKeyHash: String): Boolean =
        post("/live/leave", JSONObject().put("liveId", liveId).put("viewerKeyHash", viewerKeyHash))

    /** Public streams by default; pass groupId for that group's streams, or
     *  liveId to fetch one stream (host/viewer count polling). */
    fun liveList(groupId: String? = null, liveId: String? = null): List<LiveStream> {
        val path = when {
            liveId != null -> "/live/list?liveId=${enc(liveId)}"
            groupId != null -> "/live/list?groupId=${enc(groupId)}"
            else -> "/live/list"
        }
        val o = getJson(path) ?: return emptyList()
        val arr = o.optJSONArray("streams") ?: return emptyList()
        val out = mutableListOf<LiveStream>()
        for (i in 0 until arr.length()) liveFrom(arr.getJSONObject(i))?.let { out += it }
        return out
    }

    private fun liveFrom(o: JSONObject): LiveStream? {
        val liveId = o.optString("liveId", "")
        val key = o.optString("liveKeyB64", "")
        if (liveId.isEmpty() || key.isEmpty()) return null
        val viewers = mutableListOf<LiveViewer>()
        val arr = o.optJSONArray("viewers")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val v = arr.getJSONObject(i)
                val hash = v.optString("keyHash", "")
                if (hash.isNotEmpty()) viewers += LiveViewer(hash, v.optString("displayName", "Viewer"))
            }
        }
        return LiveStream(
            liveId = liveId,
            hostKeyHash = o.optString("hostKeyHash", ""),
            username = o.optString("username", ""),
            displayName = o.optString("displayName", ""),
            title = o.optString("title", "Live"),
            visibility = o.optString("visibility", "public"),
            groupId = o.optString("groupId", ""),
            liveKeyB64 = key,
            startedAt = o.optLong("startedAt", 0),
            viewerCount = o.optInt("viewerCount", viewers.size),
            viewers = viewers,
        )
    }

    private fun listingFrom(o: JSONObject): PublicGroupListing? {
        val groupId = o.optString("groupId", "")
        val key = o.optString("groupKeyB64", "")
        if (groupId.isEmpty() || key.isEmpty()) return null
        val members = mutableListOf<GroupMember>()
        val arr = o.optJSONArray("members")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val m = arr.getJSONObject(i)
                val hash = m.optString("keyHash", "")
                if (hash.isNotEmpty()) {
                    members += GroupMember(groupId, hash, m.optString("displayName", "Member"), "")
                }
            }
        }
        return PublicGroupListing(
            groupId = groupId,
            name = o.optString("name", "Group"),
            topic = o.optString("topic", ""),
            creatorKeyHash = o.optString("creatorKeyHash", ""),
            groupKeyB64 = key,
            members = members,
        )
    }
}
