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
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * B16 tether end-to-end proof (gap-analysis §B16) against a raw-socket
 * WebSocket server — mockwebserver3 5.5.1 carries no WebSocket support, so
 * the handshake, the hello text frame (routers/tether.py:41-58) and the
 * `ready` ack (:86-88) are exercised on real bytes.
 */
class TetherClientIntegrationTest {

    private var server: ServerSocket? = null
    private var client: TetherClient? = null

    @After
    fun tearDown() {
        client?.disconnect()
        runCatching { server?.close() }
    }

    @Test
    fun hello_then_ready_marks_presence_connected() {
        val serverSocket = ServerSocket(0)
        server = serverSocket
        val port = serverSocket.localPort
        val receivedHello = AtomicReference<JsonObject?>()

        thread {
            val socket = serverSocket.accept()
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val head = readHttpHeadText(input)
            output.write(handshakeResponse(extractKey(head)).toByteArray())
            output.flush()
            // The client's first text frame is the hello.
            val (opcode, payload) = readWsFrame(input)
            assertEquals(0x1, opcode) // text
            receivedHello.set(Json.parseToJsonElement(String(payload)) as? JsonObject)
            writeWsText(output, """{"type":"ready","notifications":true,"window":262144,"max_concurrent_streams":64}""")
            // Hold the connection open until the test tears down.
            runCatching { readWsFrame(input) }
            runCatching { socket.close() }
        }

        val session = mockk<SessionStore>()
        val url = "http://127.0.0.1:$port"
        every { session.instanceUrlSnapshot() } returns url
        every { session.settingsSnapshot() } returns
            ServerSettings(serverUrl = url, authMethod = AuthMethod.Password)
        every { session.credentialFor(url) } returns "session-jwt"

        val tether = TetherClient(OkHttpClient(), session, Json { ignoreUnknownKeys = true })
        client = tether
        assertTrue(tether.connect("Beacon · test"))

        awaitTrue { tether.presence.value.connected }
        val hello = receivedHello.get()
        assertNotNull("server received a hello frame", hello)
        assertEquals("hello", (hello!!["type"] as JsonPrimitive).content)
        assertEquals(2, (hello["version"] as JsonPrimitive).content.toInt())
        assertEquals("open_terminal", ((hello["services"] as JsonArray)[0] as JsonPrimitive).content)
        assertEquals("session-jwt", (hello["token"] as JsonPrimitive).content)
        assertEquals("Beacon · test", (hello["name"] as JsonPrimitive).content)
        assertEquals("Beacon · test", tether.presence.value.name)
        // No join here: the server thread blocks on the held connection until
        // tearDown() disconnects the client (which unblocks its read).
    }

    @Test
    fun close_4001_records_the_code() {
        val serverSocket = ServerSocket(0)
        server = serverSocket
        val port = serverSocket.localPort

        val serverThread = thread {
            val socket = serverSocket.accept()
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val head = readHttpHeadText(input)
            output.write(handshakeResponse(extractKey(head)).toByteArray())
            output.flush()
            readWsFrame(input) // consume the hello
            writeWsClose(output, 4001) // the server's single error close (tether.py:173)
            runCatching { readWsFrame(input) } // the client's close response
            Thread.sleep(300)
            runCatching { socket.close() }
        }

        val session = mockk<SessionStore>()
        val url = "http://127.0.0.1:$port"
        every { session.instanceUrlSnapshot() } returns url
        every { session.settingsSnapshot() } returns
            ServerSettings(serverUrl = url, authMethod = AuthMethod.Password)
        every { session.credentialFor(url) } returns "session-jwt"

        val tether = TetherClient(OkHttpClient(), session, Json { ignoreUnknownKeys = true })
        client = tether
        tether.connect("Beacon · test")

        awaitTrue { tether.lastCloseCode.value == 4001 }
        assertEquals(4001, tether.lastCloseCode.value)
        serverThread.join(5_000)
    }

    // ---- raw WebSocket plumbing ---------------------------------------------

    private fun readHttpHeadText(input: DataInputStream): String {
        val buffer = StringBuilder()
        while (true) {
            val b = input.read().toByte()
            buffer.append(b.toInt().toChar())
            if (buffer.endsWith("\r\n\r\n")) return buffer.toString()
        }
    }

    private fun extractKey(head: String): String = head.lineSequence()
        .firstOrNull { it.lowercase().startsWith("sec-websocket-key:") }
        ?.substringAfter(':')?.trim().orEmpty()

    private fun handshakeResponse(key: String): String {
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
        )
        return "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n\r\n"
    }

    /** Reads one (possibly masked) WebSocket frame; returns opcode ‖ payload. */
    private fun readWsFrame(input: DataInputStream): Pair<Int, ByteArray> {
        val b0 = input.read().toByte().toInt()
        val b1 = input.read().toByte().toInt()
        val opcode = b0 and 0x0F
        val masked = (b1 and 0x80) != 0
        var len = b1 and 0x7F
        if (len == 126) {
            len = (input.read() shl 8) or input.read()
        } else if (len == 127) {
            len = 0
            repeat(8) { len = (len shl 8) or input.read() }
        }
        val mask = if (masked) ByteArray(4) { input.read().toByte() } else null
        val payload = ByteArray(len) { input.read().toByte() }
        if (mask != null) {
            payload.forEachIndexed { i, b -> payload[i] = (b.toInt() xor mask[i % 4].toInt()).toByte() }
        }
        return opcode to payload
    }

    private fun writeWsText(output: OutputStream, text: String) {
        writeWsFrame(output, 0x1, text.toByteArray())
    }

    private fun writeWsClose(output: OutputStream, code: Int) {
        writeWsFrame(output, 0x8, byteArrayOf((code shr 8).toByte(), (code and 0xFF).toByte()))
    }

    private fun writeWsFrame(output: OutputStream, opcode: Int, payload: ByteArray) {
        output.write(opcode or 0x80) // FIN set; server frames are unmasked.
        when {
            payload.size < 126 -> output.write(payload.size)
            payload.size <= 0xFFFF -> {
                output.write(126)
                output.write((payload.size shr 8) and 0xFF)
                output.write(payload.size and 0xFF)
            }
            else -> {
                output.write(127)
                repeat(8) { shift -> output.write((payload.size shr (56 - shift * 8)) and 0xFF) }
            }
        }
        output.write(payload)
        output.flush()
    }

    private fun awaitTrue(timeoutMs: Long = 5_000, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(25)
        }
        fail("timed out after ${timeoutMs}ms")
    }
}