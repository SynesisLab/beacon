package dev.beacon.core.network.tether

import dev.beacon.core.data.AuthMethod
import dev.beacon.core.data.ServerSettings
import dev.beacon.core.data.SessionStore
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * B16 tether wire tests (gap-analysis §B16). Pure decode/build contracts
 * against the server source: hello payload (routers/tether.py:41-58) and the
 * binary frame codec (utils/tether.py:110-133 — `!I` header-length ‖
 * header-JSON ‖ data, header ≤4096, stream is a 36-char UUID, sequence ≥0).
 */
class TetherClientTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun client(): TetherClient = TetherClient(
        client = okhttp3.OkHttpClient(),
        session = mockk<SessionStore>(relaxed = true),
        json = json,
    )

    // ---- hello payload (routers/tether.py:41-58) ---------------------------

    @Test
    fun hello_matches_wire_shape() {
        val hello = client().buildHello("session-jwt", "Beacon · Pixel 8")

        assertEquals("hello", (hello["type"] as JsonPrimitive).content)
        assertEquals(2, (hello["version"] as JsonPrimitive).content.toInt())
        assertEquals(256 * 1024, (hello["window"] as JsonPrimitive).content.toInt())
        assertEquals(
            listOf("open_terminal"),
            (hello["services"] as JsonArray).map { (it as JsonPrimitive).content },
        )
        assertEquals(0, (hello["connections"] as JsonArray).size)
        assertEquals(true, (hello["notifications"] as JsonPrimitive).content.toBoolean())
        assertEquals("session-jwt", (hello["token"] as JsonPrimitive).content)
        assertEquals("Beacon · Pixel 8", (hello["name"] as JsonPrimitive).content)
        // connection_id must be a UUID (tether.py:58 — str(UUID(...))).
        assertNotNull(UUID.fromString((hello["connection_id"] as JsonPrimitive).content))
    }

    // ---- frame codec (utils/tether.py:117-133) -----------------------------

    private fun frame(header: String, data: ByteArray = byteArrayOf()): ByteArray {
        val headerBytes = header.toByteArray()
        val out = ByteArray(4 + headerBytes.size + data.size)
        val len = headerBytes.size
        out[0] = ((len shr 24) and 0xFF).toByte()
        out[1] = ((len shr 16) and 0xFF).toByte()
        out[2] = ((len shr 8) and 0xFF).toByte()
        out[3] = (len and 0xFF).toByte()
        headerBytes.copyInto(out, 4)
        data.copyInto(out, 4 + len)
        return out
    }

    private val uuid = "12345678-1234-1234-1234-123456789abc" // 36 chars

    @Test
    fun decodeFrame_returns_header_and_data() {
        val decoded = client().decodeFrame(
            frame("""{"stream":"$uuid","sequence":3,"type":"notification"}""", "payload".toByteArray()),
        )
        assertNotNull(decoded)
        decoded!!
        assertEquals("notification", (decoded.first["type"] as JsonPrimitive).content)
        assertEquals(3, (decoded.first["sequence"] as JsonPrimitive).content.toInt())
        assertEquals("payload", String(decoded.second))
    }

    @Test
    fun decodeFrame_allows_empty_data() {
        val decoded = client().decodeFrame(frame("""{"stream":"$uuid","sequence":0,"type":"window"}"""))
        assertNotNull(decoded)
        assertEquals(0, decoded!!.second.size)
    }

    @Test
    fun decodeFrame_big_endian_length() {
        // A 300-byte header proves big-endian `!I` parsing: little-endian
        // would read 0x0000012C as 0x2C010000 (> 4096) and reject.
        val prefix = """{"stream":"$uuid","sequence":0,"type":"n","pad":""""
        val suffix = "\"}"
        val header = prefix + "x".repeat(300 - prefix.length - suffix.length) + suffix
        assertEquals(300, header.toByteArray().size)
        assertNotNull(client().decodeFrame(frame(header)))
    }

    @Test
    fun decodeFrame_rejects_short_packet() {
        assertNull(client().decodeFrame(byteArrayOf(0, 0, 0)))
    }

    @Test
    fun decodeFrame_rejects_oversized_header() {
        assertNull(client().decodeFrame(frame("x".repeat(4097))))
    }

    @Test
    fun decodeFrame_rejects_truncated_header() {
        // Claims 200 bytes of header but the packet carries only 50 after
        // the length prefix — length > raw.size - 4 (utils/tether.py:118-120).
        val raw = ByteArray(54)
        raw[0] = 0; raw[1] = 0; raw[2] = 0; raw[3] = 200.toByte()
        assertNull(client().decodeFrame(raw))
    }

    @Test
    fun decodeFrame_rejects_bad_stream() {
        // 35 chars — not a UUID.
        assertNull(client().decodeFrame(frame("""{"stream":"12345678-1234-1234-1234-123456789ab","sequence":0}""")))
        assertNull(client().decodeFrame(frame("""{"sequence":0}""")))
    }

    @Test
    fun decodeFrame_rejects_bad_sequence() {
        assertNull(client().decodeFrame(frame("""{"stream":"$uuid","sequence":-1}""")))
        assertNull(client().decodeFrame(frame("""{"stream":"$uuid"}""")))
    }

    @Test
    fun decodeFrame_rejects_non_object_header() {
        assertNull(client().decodeFrame(frame("not json")))
        assertNull(client().decodeFrame(frame("[1,2,3]")))
    }

    // ---- device name (pure) -------------------------------------------------

    @Test
    fun device_name_trims_and_caps() {
        assertEquals("Beacon", tetherDeviceName(null))
        assertEquals("Beacon", tetherDeviceName("   "))
        assertEquals("Beacon · Pixel 8", tetherDeviceName(" Pixel 8 "))
        assertEquals(100, tetherDeviceName("m".repeat(200)).length)
        assertTrue(tetherDeviceName("m".repeat(200)).startsWith("Beacon · m"))
    }

    // ---- token gating (SessionStore contract) -------------------------------

    @Test
    fun token_for_same_origin_returns_credential() {
        val session = mockk<SessionStore>()
        every { session.settingsSnapshot() } returns
            ServerSettings(serverUrl = "https://host", authMethod = AuthMethod.Password)
        every { session.credentialFor("https://host") } returns "jwt"
        assertEquals("jwt", client(session).tokenFor("https://host"))
    }

    @Test
    fun token_for_cross_origin_is_null() {
        val session = mockk<SessionStore>()
        every { session.settingsSnapshot() } returns
            ServerSettings(serverUrl = "https://host", authMethod = AuthMethod.Password)
        every { session.credentialFor("https://other") } returns "other-jwt"
        // The credential never rides to a different server.
        assertNull(client(session).tokenFor("https://other"))
    }

    private fun client(session: SessionStore): TetherClient =
        TetherClient(okhttp3.OkHttpClient(), session, json)
}