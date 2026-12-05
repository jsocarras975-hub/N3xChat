package com.n3xchat.app

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class Envelope(val from: String, val nonceB64: String, val ciphertextB64: String, val ts: Long)

/**
 * Talks to the N3xChat relay: a store-and-forward box that only ever sees
 * public-key hashes and ciphertext. Every call is best-effort - if the relay
 * URL is still the placeholder or the server is down, calls fail quietly and
 * the app keeps working locally.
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

    private fun post(path: String, body: JSONObject): Boolean {
        return try {
            val conn = open(path, "POST")
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            conn.responseCode in 200..299
        } catch (e: Exception) {
            false
        }
    }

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
}
