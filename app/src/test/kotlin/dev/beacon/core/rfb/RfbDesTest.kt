package dev.beacon.core.rfb

import org.junit.Assert.assertArrayEquals
import org.junit.Test

/**
 * B17 VNCAuth DES vectors (gap-analysis §B17). Ground truth is noVNC's
 * genDES (des.js DESECBCipher) run over challenge 00112233445566778899aabbccddeeff,
 * cross-checked against Java's standard DES (FIPS KAT). See RfbDes KDoc for the
 * bit-reversal equivalence proof.
 */
class RfbDesTest {

    private val challenge = hex("00112233445566778899aabbccddeeff")

    private fun hex(s: String): ByteArray =
        s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun genDes_vectors() {
        assertArrayEquals(hex("f19b50471f60f42298e5c0147db50e1e"), RfbDes.challengeResponse("secret", challenge))
        assertArrayEquals(hex("b7b9c87777661a7a2299733209bfdfce"), RfbDes.challengeResponse("password", challenge))
        assertArrayEquals(hex("e1a8537d7c1afaa13f975e73eaec5b88"), RfbDes.challengeResponse("abc", challenge))
        // Empty password -> all-zero key (parity-irrelevant, so every DES reads it the same).
        assertArrayEquals(hex("74f4ae777aa431e89ca4757b2414f4d7"), RfbDes.challengeResponse("", challenge))
    }

    @Test
    fun passwords_longer_than_eight_chars_truncate() {
        val long = RfbDes.challengeResponse("secret extra", challenge)
        val first8 = RfbDes.challengeResponse("secret ex", challenge)
        assertArrayEquals(first8, long)
        assertArrayEquals(hex("3db797af35280fde8cad4bf50bdbde49"), long)
    }

    @Test
    fun non_ascii_characters_use_only_the_low_byte() {
        // U+0140 followed by "xyz" — only the low byte 0x40 of the first char matters.
        assertArrayEquals(hex("71a27fa8dd9678750d4959d22fab9efb"), RfbDes.challengeResponse("\u0140xyz", challenge))
        assertArrayEquals(hex("87c83522f0dbb041eb4c24626e468f12"), RfbDes.challengeResponse("\u017f", challenge))
    }

    @Test
    fun platform_cipher_is_standard_des_fips_kat() {
        // Password chars = revbits(133457799BBCDFF1); challengeResponse reverses
        // them again, so the platform cipher must produce the FIPS KAT ciphertext.
        val password = "\u00C8\u002C\u00EA\u009E\u00D9\u003D\u00FB\u008F"
        assertArrayEquals(
            hex("85e813540f0ab405"),
            RfbDes.challengeResponse(password, hex("0123456789ABCDEF"))
        )
    }
}