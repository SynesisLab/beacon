package dev.beacon.core.network.tether

import dev.beacon.core.data.SessionStore
import dev.beacon.core.data.sameOrigin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import timber.log.Timber
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** One tether presence row (a relay service the device offers). */
data class TetherConnectionRow(val service: String, val name: String, val type: String)

/** The live tether presence (what the device offers + whether it is connected). */
data class TetherPresence(
    val connected: Boolean = false,
    val name: String? = null,
    val services: List<String> = emptyList(),
    val connections: List<TetherConnectionRow> = emptyList(),
)

/**
 * B16 tether (gap-analysis): the realtime config-changes websocket feed
 * (`WS /api/v1/tether/connect`, routers/tether.py:34). Gated by
 * `features.tether` (main.py:2498 — ENABLE_WEBSOCKET_SUPPORT AND single-worker
 * or redis). Wire proofs: docs/protocol-notes.md §Tether.
 *
 * The handshake (tether.py:41-58): the client sends a `hello` JSON text frame
 * {type, version, window, services, connections, notifications, token,
 * connection_id, name}; the server replies `ready` {type, notifications,
 * window, max_concurrent_streams}. After that the connection carries BINARY
 * stream frames (`!I` header-length ‖ header-JSON ‖ data, utils/tether.py:
 * :110-133) for the offered services (terminal/mcp/openai/openapi).
 *
 * Beacon offers the terminal service (it has a terminal surface); the
 * connection keeps the server's model cache fresh (changed() → drop cached
 * models + notify open pages, tether.py:25-31).
 */
@Singleton
class TetherClient @Inject constructor(
    private val client: OkHttpClient,
    private val session: SessionStore,
    private val json: Json,
) {
    private val _presence = MutableStateFlow(TetherPresence())
    val presence: StateFlow<TetherPresence> = _presence

    /**
     * The close code of the last server-side close, or null when the last
     * drop was a transport failure (onFailure, no code). The server's error
     * close is 4001 for BOTH handshake rejection and expired session
     * (tether.py:173, :100, :119) — the coordinator treats it as "credentials
     * dead" (same signal as the M4 401 path). 1000 = replaced by a newer
     * connection (:85) or a redis refresh failure (:111); 1011 = hub-internal
     * (utils/tether.py:310, :380) — those retry.
     */
    private val _lastCloseCode = MutableStateFlow<Int?>(null)
    val lastCloseCode: StateFlow<Int?> = _lastCloseCode

    /**
     * Monotonic drop counter — bumped on EVERY onFailure/onClosed (even when
     * the presence was already false, so a transport failure that never
     * reached `ready` still emits through combine for the coordinator's
     * retry policy).
     */
    private val _drops = MutableStateFlow(0)
    val drops: StateFlow<Int> = _drops

    private var webSocket: WebSocket? = null
    private val connectionId: String = UUID.randomUUID().toString()

    /** Bumped on every connect/disconnect so callbacks from a replaced or
     *  closed socket are ignored (OkHttp serializes per socket, not across). */
    private var generation = 0

    /** Opens the tether feed. [deviceName] is the 1–100-char presence name
     *  (tether.py:61-63). Idempotent: a second connect replaces the first
     *  (the server also replaces by connection_id, tether.py:78-81).
     *  Returns false when no session credential exists yet (nothing opened —
     *  the coordinator retries later). */
    fun connect(deviceName: String): Boolean {
        val myGeneration = ++generation
        webSocket?.close(1000, null)
        webSocket = null
        _lastCloseCode.value = null
        val url = session.instanceUrlSnapshot() ?: return false
        val token = tokenFor(url) ?: return false
        val hello = buildHello(token, deviceName)
        val request = Request.Builder().url(url.replaceFirst("http", "ws") + "/api/v1/tether/connect").build()
        _presence.update { it.copy(connected = false, name = deviceName) }
        val ws = client.newWebSocket(request, object : WebSocketListener() {
            // OkHttp 5: onOpen carries the handshake Response (not just the socket).
            override fun onOpen(socket: WebSocket, response: Response) {
                if (myGeneration != generation) return
                socket.send(hello.toString())
            }

            override fun onMessage(socket: WebSocket, text: String) {
                if (myGeneration != generation) return
                handleText(text)
            }

            override fun onMessage(socket: WebSocket, bytes: ByteString) {
                if (myGeneration != generation) return
                handleFrame(bytes.toByteArray())
            }

            override fun onFailure(socket: WebSocket, t: Throwable, response: Response?) {
                if (myGeneration != generation) return
                Timber.d("tether: failure %s", t.message)
                _lastCloseCode.value = null
                _drops.update { it + 1 }
                _presence.update { it.copy(connected = false) }
            }

            override fun onClosing(socket: WebSocket, code: Int, reason: String) {
                if (myGeneration != generation) return
                // The code is definitive here (peer-initiated close); onClosed
                // confirms the handshake. Recording both keeps the retry
                // policy fed whichever path the close takes.
                _lastCloseCode.value = code
            }

            override fun onClosed(socket: WebSocket, code: Int, reason: String) {
                if (myGeneration != generation) return
                _lastCloseCode.value = code
                _drops.update { it + 1 }
                _presence.update { it.copy(connected = false) }
            }
        })
        webSocket = ws
        return true
    }

    /** Closes the tether feed (manual — the coordinator does not retry this). */
    fun disconnect() {
        ++generation
        webSocket?.close(1000, null)
        webSocket = null
        _lastCloseCode.value = null
        _presence.update { it.copy(connected = false) }
    }

    /**
     * The hello payload (pure — wire shape, tether.py:41-58). Version 2 (the
     * service-list version; v1 predates services, :47). The window is the
     * default 256 KiB (clamped server-side to WINDOW = 4 MiB, :44-46).
     */
    fun buildHello(token: String, deviceName: String): JsonObject = buildJsonObject {
        put("type", "hello")
        put("version", 2)
        put("window", 256 * 1024)
        put("services", JsonArray(listOf(JsonPrimitive("open_terminal"))))
        put("connections", JsonArray(emptyList()))
        put("notifications", true)
        put("token", token)
        put("connection_id", connectionId)
        put("name", deviceName)
    }

    /** The `ready` ack (tether.py:86-88): {type, notifications, window,
     *  max_concurrent_streams}. Marks the presence connected. */
    private fun handleText(text: String) {
        val element = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return
        if ((element["type"] as? JsonPrimitive)?.content == "ready") {
            _presence.update { it.copy(connected = true) }
        }
    }

    /** A binary stream frame (pure decode — utils/tether.py:117-133):
     *  `!I` header-length ‖ header-JSON ‖ data. Null on a malformed frame. */
    fun decodeFrame(raw: ByteArray): Pair<JsonObject, ByteArray>? {
        if (raw.size < 4) return null
        val length = ((raw[0].toInt() and 0xFF) shl 24) or
            ((raw[1].toInt() and 0xFF) shl 16) or
            ((raw[2].toInt() and 0xFF) shl 8) or
            (raw[3].toInt() and 0xFF)
        if (length > 4096 || length > raw.size - 4) return null
        val headerText = String(raw, 4, length, Charsets.UTF_8)
        val header = runCatching { json.parseToJsonElement(headerText) as? JsonObject }.getOrNull() ?: return null
        val stream = (header["stream"] as? JsonPrimitive)?.content
        val sequence = (header["sequence"] as? JsonPrimitive)?.content?.toIntOrNull()
        if (stream == null || stream.length != 36 || sequence == null || sequence < 0) return null
        return header to raw.copyOfRange(4 + length, raw.size)
    }

    private fun handleFrame(raw: ByteArray) {
        val decoded = decodeFrame(raw) ?: return
        // Stream frames ride to the offered services (terminal/mcp). B17 wires
        // the machine/terminal consumers; B16 keeps the feed live + present.
        Timber.v("tether: frame stream=%s seq=%s", decoded.first["stream"], decoded.first["sequence"])
    }

    /** The bearer credential for the instance origin (null cross-origin —
     *  the token never rides to a different server). Internal for tests. */
    internal fun tokenFor(url: String): String? {
        val settings = session.settingsSnapshot()
        if (settings.serverUrl.isNotBlank() && !sameOrigin(settings.serverUrl, url)) return null
        return session.credentialFor(url)
    }
}