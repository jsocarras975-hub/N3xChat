package com.n3xchat.app

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.generators.X25519KeyPairGenerator
import org.bouncycastle.crypto.params.X25519KeyGenerationParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * N3xChat v1 cryptography, stated plainly:
 * - Each user has a Curve25519 (X25519) keypair, generated on-device.
 * - For each contact pair, an X25519 ECDH shared secret is derived and
 *   hashed with SHA-256 to form an AES-256 key.
 * - Each message body is encrypted with AES-256-GCM using a fresh random
 *   12-byte nonce. The relay only ever sees ciphertext.
 * This is NOT the Signal protocol and has no double ratchet: the same
 * pairwise key encrypts every message in both directions (the per-message
 * nonce is what keeps each encryption unique).
 */
object Crypto {
    private val random = SecureRandom()

    fun b64(bytes: ByteArray): String =
        Base64.getEncoder().encodeToString(bytes)

    fun unb64(text: String): ByteArray =
        Base64.getDecoder().decode(text.trim())

    data class KeyPair(val publicKey: ByteArray, val privateKey: ByteArray)

    fun generateKeyPair(): KeyPair {
        val gen = X25519KeyPairGenerator()
        gen.init(X25519KeyGenerationParameters(random))
        val pair = gen.generateKeyPair()
        val pub = (pair.public as X25519PublicKeyParameters).encoded
        val priv = (pair.private as X25519PrivateKeyParameters).encoded
        return KeyPair(pub, priv)
    }

    /** Stable public identifier for a key: hex SHA-256 of the public key. */
    fun keyHash(publicKey: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(publicKey)
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** AES-256 key for a contact pair: SHA-256 of the X25519 shared secret. */
    fun sharedKey(myPrivate: ByteArray, theirPublic: ByteArray): SecretKeySpec {
        val agreement = X25519Agreement()
        agreement.init(X25519PrivateKeyParameters(myPrivate, 0))
        val shared = ByteArray(agreement.agreementSize)
        agreement.calculateAgreement(X25519PublicKeyParameters(theirPublic, 0), shared, 0)
        val keyBytes = MessageDigest.getInstance("SHA-256").digest(shared)
        return SecretKeySpec(keyBytes, "AES")
    }

    /** v0.2: a raw AES-256 key (used as a group key) from raw bytes. */
    fun rawKey(keyBytes: ByteArray): SecretKeySpec {
        require(keyBytes.size == 32) { "raw key must be 32 bytes" }
        return SecretKeySpec(keyBytes, "AES")
    }

    fun rawKeyB64(keyB64: String): SecretKeySpec = rawKey(unb64(keyB64))

    /** v0.2: generate a fresh random 32-byte group key, base64-encoded. */
    fun newGroupKeyB64(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return b64(bytes)
    }

    fun newGroupId(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    data class Sealed(val nonce: ByteArray, val ciphertext: ByteArray)

    fun encrypt(key: SecretKeySpec, plaintext: String): Sealed {
        val nonce = ByteArray(12)
        random.nextBytes(nonce)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return Sealed(nonce, ct)
    }

    fun decrypt(key: SecretKeySpec, nonce: ByteArray, ciphertext: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, nonce))
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }
}
