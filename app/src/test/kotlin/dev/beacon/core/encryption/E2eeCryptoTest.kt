package dev.beacon.core.encryption

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * B13 encrypted-channel crypto rules (gap-analysis). The relay REQUIRES the
 * bound key to base64-decode to exactly 32 bytes (socket/encryption.py:305-307
 * `require(len(base64.b64decode(key)) == 32)`) — AES-256. These pin the
 * symmetric core Beacon ports from the web's vendored WASM Session
 * (src/lib/encryption/vendor/): key shape, AES-GCM round-trip, wrong-key and
 * malformed-packet tolerance (the UI renders, never crashes), and per-packet
 * IV randomness.
 */
class E2eeCryptoTest {

    @Test
    fun `generated key decodes to exactly 32 bytes`() {
        repeat(20) {
            val key = E2eeCrypto.generateKeyBase64()
            assertEquals(32, Base64.getDecoder().decode(key).size)
        }
    }

    @Test
    fun `generated keys are unique`() {
        val keys = (1..50).map { E2eeCrypto.generateKeyBase64() }.toSet()
        assertEquals(50, keys.size)
    }

    @Test
    fun `encrypt decrypt round-trips`() {
        val key = E2eeCrypto.generateKeyBase64()
        val plaintexts = listOf(
            "hello",
            "",
            "multi\nline\npacket",
            "unicode ✨ — em dash — quotes \"and\" 'ticks'",
            "x".repeat(4096),
        )
        for (plaintext in plaintexts) {
            val packet = E2eeCrypto.encrypt(key, plaintext)
            assertEquals(plaintext, E2eeCrypto.decrypt(key, packet))
        }
    }

    @Test
    fun `identical plaintexts produce different packets (random IV)`() {
        val key = E2eeCrypto.generateKeyBase64()
        val packets = (1..10).map { E2eeCrypto.encrypt(key, "same text") }.toSet()
        assertEquals(10, packets.size)
    }

    @Test
    fun `wrong key fails the GCM tag — null, not a crash`() {
        val key = E2eeCrypto.generateKeyBase64()
        val other = E2eeCrypto.generateKeyBase64()
        val packet = E2eeCrypto.encrypt(key, "secret")
        assertNull(E2eeCrypto.decrypt(other, packet))
    }

    @Test
    fun `malformed packets decode to null`() {
        val key = E2eeCrypto.generateKeyBase64()
        // Not base64 at all.
        assertNull(E2eeCrypto.decrypt(key, "!!!not-base64!!!"))
        // Base64 but shorter than the 12-byte IV.
        assertNull(E2eeCrypto.decrypt(key, Base64.getEncoder().encodeToString(ByteArray(4))))
        // Valid base64 + IV but truncated ciphertext (GCM tag fails).
        val truncated = Base64.getEncoder().encodeToString(ByteArray(12) + byteArrayOf(1, 2, 3))
        assertNull(E2eeCrypto.decrypt(key, truncated))
        // Empty string.
        assertNull(E2eeCrypto.decrypt(key, ""))
    }

    @Test
    fun `packet is base64 of iv plus ciphertext plus tag`() {
        val key = E2eeCrypto.generateKeyBase64()
        val raw = Base64.getDecoder().decode(E2eeCrypto.encrypt(key, "hello"))
        // 12-byte IV + ciphertext (5 bytes) + 16-byte GCM tag.
        assertTrue(raw.size == 12 + 5 + 16)
    }
}