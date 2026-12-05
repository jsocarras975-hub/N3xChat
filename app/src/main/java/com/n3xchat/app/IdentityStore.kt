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
        const val DEFAULT_RELAY_URL = "https://your-relay-server.example:8787"
        private const val KEY_ALIAS = "n3xchat_identity_key"
        private const val K_NAME = "display_name"
        private const val K_PUB = "public_key"
        private const val K_PRIV = "private_key_enc"
        private const val K_RELAY = "relay_url"
    }

    val hasIdentity: Boolean get() = prefs.contains(K_PUB)

    var displayName: String
        get() = prefs.getString(K_NAME, "") ?: ""
        set(value) = prefs.edit().putString(K_NAME, value).apply()

    var relayUrl: String
        get() = prefs.getString(K_RELAY, DEFAULT_RELAY_URL) ?: DEFAULT_RELAY_URL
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
