package dev.beacon.core.rfb

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * B17 VNC VNCAuth challenge response (gap-analysis §B17).
 *
 * Wire contract: noVNC `genDES` (rfb.js:3067-3072) — the password's raw
 * character codes (first 8, zero-padded to 8 bytes) are the DES key material,
 * and DES-ECB encrypts the server's 16-byte challenge. The legacy DES lineage
 * behind noVNC (Flashlight VNC / Widget Workshop, des.js) reads key bits
 * LSB-first within each byte, which is provably equivalent to STANDARD DES over
 * the bit-reversed key bytes:
 *   - des.js DES(revbits(K)) == Java DES(K) on the FIPS vector
 *     (key 133457799BBCDFF1 / pt 0123456789ABCDEF -> 85e813540f0ab405);
 *   - Java DES(revbits(chars)) reproduces all four genDES vectors
 *     ("secret"/"password"/"abc"/"" against challenge 0011..eeff).
 * Parity bits are irrelevant — DES's PC-1 never selects them, so "raw char
 * codes" and "parity ignored" are the same thing. Beacon therefore uses the
 * platform cipher instead of porting the bit-sliced code: standard
 * DES-ECB/NoPadding with each password character byte reversed.
 *
 * Characters beyond 0xFF behave identically to `code and 0xFF` (only bits 0..7
 * are read), matching des.js's `& (1<<m)` with m <= 7. Passwords longer than 8
 * characters are truncated to the first 8 (des.js reads indices 0..7 only).
 */
object RfbDes {

    /** Encrypts the server's VNCAuth challenge with the password-derived key. */
    fun challengeResponse(password: String, challenge: ByteArray): ByteArray {
        require(challenge.size % 8 == 0) { "challenge must be block-aligned" }
        val key = ByteArray(8)
        for (i in 0 until minOf(password.length, 8)) {
            val c = password[i].code
            var reversed = 0
            for (b in 0 until 8) {
                if ((c ushr b) and 1 != 0) reversed = reversed or (1 shl (7 - b))
            }
            key[i] = reversed.toByte()
        }
        val cipher = Cipher.getInstance("DES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "DES"))
        return cipher.doFinal(challenge)
    }
}