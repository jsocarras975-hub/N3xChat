package com.n3xchat.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Stores the user's identity. The X25519 private key never sits on disk in
 * the clear: it is encrypted with an AES-256 key that lives in the Android
 * Keystore (hardware-backed where the device supports it), and only the
 * ciphertext is kept in SharedPreferences.
 */
class IdentityStore(context: Context) {
    private val prefs = context.getSharedPreferences("n3xchat_identity", Context.MODE_PRIVATE)

    companion object {
        // v0.3: the hosted N3xChat server (Cloudflare Worker, always on).
        // A fresh install works with zero setup, Kik-style - nobody has
        // to run their own relay. Self-hosting stays possible by setting
        // a custom URL in Profile (advanced).
        const val DEFAULT_RELAY_URL = "https://n3xchat-relay.n3xuskonc3ptz.workers.dev"
        // The v0.1/v0.2 placeholder. Installs that still hold it (never
        // configured, or saved from the Profile screen untouched) are
        // migrated to the hosted default in the relayUrl getter below.
        private const val LEGACY_PLACEHOLDER_RELAY_URL = "https://your-relay-server.example:8787"
        private const val KEY_ALIAS = "n3xchat_identity_key"
        private const val K_NAME = "display_name"
        private const val K_PUB = "public_key"
        private const val K_PRIV = "private_key_enc"
        private const val K_RELAY = "relay_url"
        private const val K_USERNAME = "username"
        private const val K_BIO = "bio"
        private const val K_AVATAR_EMOJI = "avatar_emoji"
        private const val K_AVATAR_COLOR = "avatar_color"
    }

    /** Kik-style @username. Empty means NOT in the directory (opt-in). */
    var username: String
        get() = prefs.getString(K_USERNAME, "") ?: ""
        set(value) = prefs.edit().putString(K_USERNAME, value.trim().removePrefix("@").lowercase()).apply()

    var bio: String
        get() = prefs.getString(K_BIO, "") ?: ""
        set(value) = prefs.edit().putString(K_BIO, value).apply()

    var avatarEmoji: String
        get() = prefs.getString(K_AVATAR_EMOJI, "😀") ?: "😀"
        set(value) = prefs.edit().putString(K_AVATAR_EMOJI, value).apply()

    var avatarColor: String
        get() = prefs.getString(K_AVATAR_COLOR, "#22D3EE") ?: "#22D3EE"
        set(value) = prefs.edit().putString(K_AVATAR_COLOR, value).apply()

    val hasIdentity: Boolean get() = prefs.contains(K_PUB)

    var displayName: String
        get() = prefs.getString(K_NAME, "") ?: ""
        set(value) = prefs.edit().putString(K_NAME, value).apply()

    var relayUrl: String
        get() {
            // A custom URL the user actually set always wins. Anything
            // else (unset, empty, or the old placeholder) resolves to
            // the hosted default.
            val saved = prefs.getString(K_RELAY, null)
            return if (saved.isNullOrBlank() || saved == LEGACY_PLACEHOLDER_RELAY_URL) {
                DEFAULT_RELAY_URL
            } else {
                saved
            }
        }
        set(value) = prefs.edit().putString(K_RELAY, value.trim().trimEnd('/')).apply()

    val publicKey: ByteArray?
        get() = prefs.getString(K_PUB, null)?.let { Crypto.unb64(it) }

    fun createIdentity(name: String) {
        val pair = Crypto.generateKeyPair()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keystoreKey())
        val sealed = cipher.iv + cipher.doFinal(pair.privateKey)
        prefs.edit()
            .putString(K_NAME, name)
            .putString(K_PUB, Crypto.b64(pair.publicKey))
            .putString(K_PRIV, Crypto.b64(sealed))
            .apply()
    }

    fun privateKey(): ByteArray {
        val sealed = Crypto.unb64(prefs.getString(K_PRIV, null) ?: error("no identity"))
        val iv = sealed.copyOfRange(0, 12)
        val ct = sealed.copyOfRange(12, sealed.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, iv))
        return cipher.doFinal(ct)
    }

    fun myKeyHash(): String = Crypto.keyHash(publicKey ?: error("no identity"))

    /** Encrypts an arbitrary secret (e.g. a created bot's private key) with
     *  the same Android Keystore key that protects the user's own private
     *  key. Returns base64(iv + ciphertext). */
    fun encryptSecret(secret: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keystoreKey())
        return Crypto.b64(cipher.iv + cipher.doFinal(secret))
    }

    fun decryptSecret(sealedB64: String): ByteArray {
        val sealed = Crypto.unb64(sealedB64)
        val iv = sealed.copyOfRange(0, 12)
        val ct = sealed.copyOfRange(12, sealed.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keystoreKey(), GCMParameterSpec(128, iv))
        return cipher.doFinal(ct)
    }

    private fun keystoreKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }
}
