package dev.beacon.core.network.realtime

import dev.beacon.core.data.AuthMethod
import dev.beacon.core.data.ServerSettings
import dev.beacon.core.data.SessionStore
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * C1 · voice call end-to-end proof (gap-analysis §C) against a raw-socket
 * WebSocket server — mockwebserver3 5.5.1 carries no WebSocket support, so the
 * handshake, the auth frame (realtime.py:369-375), `bridge.ready` (:510), the
 * mic append (realtime.py:134-137) and the `bridge.respond` trigger
 * (realtime.ts:413) are exercised on real bytes.
 */
class RealtimeCallClientIntegrationTest {

    private var server: ServerSocket? = null
    private var client: RealtimeCallClient? = null

    @After
    fun tearDown() {
        client?.end()
        runCatching { server?.close() }
    }

    private fun sessionFor(url: String): SessionStore {
        val session = mockk<SessionStore>()
        every { session.instanceUrlSnapshot() } returns url
        every { session.settingsSnapshot() } returns ServerSettings(serverUrl = url, authMethod = AuthMethod.Password)
        every { session.credentialFor(url) } returns "session-jwt"
        return session
    }

    @Test
    fun auth_then_ready_marks_phase_ready() {
        val serverSocket = ServerSocket(0)
        server = serverSocket
        val port = serverSocket.localPort
        val receivedAuth = AtomicReference<JsonObject?>()

        thread {
            val socket = serverSocket.accept()
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val head = readHttpHeadText(input)
            output.write(handshakeResponse(extractKey(head)).toByteArray())
            output.flush()
            // The client's first text frame is the auth (realtime.py:369-375).
            val (opcode, payload) = readWsFrame(input)
            assertEquals(0x1, opcode) // text
            receivedAuth.set(Json.parseToJsonElement(String(payload)) as? JsonObject)
            writeWsText(output, """{"type":"bridge.ready","model":"gpt-4o-realtime","voice":"alloy","sample_rate":24000}""")
            runCatching { readWsFrame(input) } // hold until teardown
            runCatching { socket.close() }
        }

        val call = RealtimeCallClient(OkHttpClient(), sessionFor("http://127.0.0.1:$port"), Json { ignoreUnknownKeys = true })
        client = call
        assertTrue(call.start())

        awaitTrue { call.phase.value is CallPhase.Ready }
        val auth = receivedAuth.get()
        assertNotNull("server received an auth frame", auth)
        assertEquals("auth", (auth!!["type"] as JsonPrimitive).content)
        assertEquals("session-jwt", (auth["token"] as JsonPrimitive).content)
        val ready = call.phase.value as CallPhase.Ready
        assertEquals("gpt-4o-realtime", ready.model)
        assertEquals("alloy", ready.voice)
    }

    @Test
    fun feedMic_sends_base64_append() {
        val serverSocket = ServerSocket(0)
        server = serverSocket
        val port = serverSocket.localPort
        val receivedAppend = AtomicReference<JsonObject?>()

        thread {
            val socket = serverSocket.accept()
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val head = readHttpHeadText(input)
            output.write(handshakeResponse(extractKey(head)).toByteArray())
            output.flush()
            readWsFrame(input) // auth
            writeWsText(output, """{"type":"bridge.ready","model":"m","voice":"v","sample_rate":24000}""")
            // The client's next frame is the mic append (realtime.py:134-137).
            val (opcode, payload) = readWsFrame(input)
            assertEquals(0x1, opcode)
            receivedAppend.set(Json.parseToJsonElement(String(payload)) as? JsonObject)
            runCatching { readWsFrame(input) }
            runCatching { socket.close() }
        }

        val call = RealtimeCallClient(OkHttpClient(), sessionFor("http://127.0.0.1:$port"), Json { ignoreUnknownKeys = true })
        client = call
        call.start()
        awaitTrue { call.phase.value is CallPhase.Ready }
        call.feedMic(byteArrayOf(1, 2, 3, 4))

        awaitTrue { receivedAppend.get() != null }
        val append = receivedAppend.get()!!
        assertEquals("input_audio_buffer.append", (append["type"] as JsonPrimitive).content)
        val pcm = Base64.getDecoder().decode((append["audio"] as JsonPrimitive).content)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), pcm)
    }

    @Test
    fun feedMic_drops_while_muted() {
        val serverSocket = ServerSocket(0)
        server = serverSocket
        val port = serverSocket.localPort
        val receivedAppend = AtomicReference<JsonObject?>()

        thread {
            val socket = serverSocket.accept()
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val head = readHttpHeadText(input)
            output.write(handshakeResponse(extractKey(head)).toByteArray())
            output.flush()
            readWsFrame(input) // auth
            writeWsText(output, """{"type":"bridge.ready","model":"m","voice":"v","sample_rate":24000}""")
            val (opcode, payload) = readWsFrame(input)
            assertEquals(0x1, opcode)
            receivedAppend.set(Json.parseToJsonElement(String(payload)) as? JsonObject)
            runCatching { readWsFrame(input) }
            runCatching { socket.close() }
        }

        val call = RealtimeCallClient(OkHttpClient(), sessionFor("http://127.0.0.1:$port"), Json { ignoreUnknownKeys = true })
        client = call
        call.start()
        awaitTrue { call.phase.value is CallPhase.Ready }
        call.setMuted(true)
        call.feedMic(byteArrayOf(9, 9)) // dropped — no frame should arrive
        Thread.sleep(200)
        assertEquals(null, receivedAppend.get())
    }

    @Test
    fun transcription_triggers_bridge_respond() {
        val serverSocket = ServerSocket(0)
        server = serverSocket
        val port = serverSocket.localPort
        val receivedRespond = AtomicReference<JsonObject?>()

        thread {
            val socket = serverSocket.accept()
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val head = readHttpHeadText(input)
            output.write(handshakeResponse(extractKey(head)).toByteArray())
            output.flush()
            readWsFrame(input) // auth
            writeWsText(output, """{"type":"bridge.ready","model":"m","voice":"v","sample_rate":24000}""")
            writeWsText(output, """{"type":"conversation.item.input_audio_transcription.completed","item_id":"item1","transcript":"hello"}""")
            // The client responds with bridge.respond {item_id} (realtime.ts:413).
            val (opcode, payload) = readWsFrame(input)
            assertEquals(0x1, opcode)
            receivedRespond.set(Json.parseToJsonElement(String(payload)) as? JsonObject)
            runCatching { readWsFrame(input) }
            runCatching { socket.close() }
        }

        val call = RealtimeCallClient(OkHttpClient(), sessionFor("http://127.0.0.1:$port"), Json { ignoreUnknownKeys = true })
        client = call
        call.start()

        awaitTrue { receivedRespond.get() != null }
        val respond = receivedRespond.get()!!
        assertEquals("bridge.respond", (respond["type"] as JsonPrimitive).content)
        assertEquals("item1", (respond["item_id"] as JsonPrimitive).content)
        // The transcript surfaced for the overlay.
        assertEquals("hello", call.transcripts.value.user)
    }

    @Test
    fun wrong_sample_rate_fails() {
        val serverSocket = ServerSocket(0)
        server = serverSocket
        val port = serverSocket.localPort

        thread {
            val socket = serverSocket.accept()
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            val head = readHttpHeadText(input)
            output.write(handshakeResponse(extractKey(head)).toByteArray())
            output.flush()
            readWsFrame(input) // auth
            writeWsText(output, """{"type":"bridge.ready","model":"m","voice":"v","sample_rate":16000}""")
            runCatching { readWsFrame(input) }
            runCatching { socket.close() }
        }

        val call = RealtimeCallClient(OkHttpClient(), sessionFor("http://127.0.0.1:$port"), Json { ignoreUnknownKeys = true })
        client = call
        call.start()

        awaitTrue { call.phase.value is CallPhase.Failed }
        assertTrue((call.phase.value as CallPhase.Failed).message.contains("16000"))
    }

    // ---- raw WebSocket plumbing (mirrors TetherClientIntegrationTest) --------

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
        org.junit.Assert.fail("timed out after ${timeoutMs}ms")
    }
}