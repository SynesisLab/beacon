package dev.beacon.core.encryption

import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * B13 encrypted-channel crypto (gap-analysis): AES-GCM over the relay's 32-byte
 * bind key. The relay REQUIRES the bound key to decode to exactly 32 bytes
 * (socket/encryption.py:305-307 `require(len(base64.b64decode(key)) == 32)`),
 * i.e. AES-256. The web runs the same shape inside a vendored WASM Session
 * (src/lib/encryption/vendor/encryption_bg.wasm); Beacon ports the symmetric
 * core here — a per-member 32-byte key, AES-GCM message packets. Pure: no
 * socket, no state — the ViewModel drives it.
 */
object E2eeCrypto {

    private val random = SecureRandom()

    /** A fresh 32-byte (AES-256) key, base64-encoded for the relay's bind. */
    fun generateKeyBase64(): String {
        val key = KeyGenerator.getInstance("AES").apply { init(256, random) }.generateKey().encoded
        return Base64.getEncoder().encodeToString(key)
    }

    /** AES-GCM encrypt: `base64(iv ‖ ciphertext+tag)`. The IV is random per
     *  packet so identical plaintexts never produce identical packets. */
    fun encrypt(keyBase64: String, plaintext: String): String {
        val key = SecretKeySpec(Base64.getDecoder().decode(keyBase64), "AES")
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        }
        val body = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(iv + body)
    }

    /** AES-GCM decrypt; null on a malformed packet or a wrong key (the GCM tag
     *  fails) — the UI renders, never crashes. */
    fun decrypt(keyBase64: String, packet: String): String? = runCatching {
        val key = SecretKeySpec(Base64.getDecoder().decode(keyBase64), "AES")
        val raw = Base64.getDecoder().decode(packet)
        val iv = raw.copyOfRange(0, 12)
        val body = raw.copyOfRange(12, raw.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        }
        String(cipher.doFinal(body), Charsets.UTF_8)
    }.getOrNull()
}