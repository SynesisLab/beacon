package dev.beacon.core.network.machine

import dev.beacon.core.data.SessionStore
import dev.beacon.core.data.sameOrigin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import timber.log.Timber
import javax.inject.Inject

/**
 * B17 machine WebSocket — the first raw (non-Socket.IO) WS consumer for
 * machine surfaces: desktop stream/audio, browser view, terminal execute.
 *
 * TWO auth modes (definitive, verified):
 *
 * 1. FIRST-MESSAGE auth for machine sockets (src/lib/apis/machines/socket.ts:
 *    :38-64; backend routers/machines.py:816-848 `_resolve_authenticated_
 *    connection`): on open the client sends
 *    `{...resume?, type:'auth', instance_user_id?, model_id?, token, chat_id}`
 *    as its first text frame; the server waits 10 s and closes 4001 on a
 *    timeout/malformed payload. [token] is the CURRENT session JWT read at
 *    request time (index.ts:196-204 "Panels outlive Tether's token rotations").
 *
 * 2. URL-TOKEN auth for the browser VIEW socket (machines.py:481-500
 *    `browser_ws`): the token rides the URL path
 *    (`/browser/view/{sid}/{browser_token}/{kind}`) and the server
 *    authenticates BEFORE accept — NO first-message auth. 403 → close 4001.
 *
 * Close codes (machines.py:850-880 + socket.ts:65-118):
 * 4001 auth dead/invalid · 4003 tools disabled · 4004 machine not found ·
 * 1013 tether offline (id prefixed `tether:`). Retry policy is per-consumer
 * (desktop 250→5000 doubling, fatal on 4xxx; terminal 1000→30000 doubling,
 * no retry on 1000/4xxx; chrome 1000·2^(n-1) capped 10000, ≤3 attempts) —
 * this class exposes ONE attempt + the definitive close code.
 *
 * Pattern: TetherClient (generation counter guards replaced sockets; OkHttp 5
 * onOpen carries the handshake Response).
 */
sealed interface MachineAuth {
    /**
     * First-message auth (machines.py:816-848). [resume] fields ride the SAME
     * auth object (socket.ts:52-60 spreads `...resume` before the type field):
     * `{resume:true, cursor, flow_control?, process_info?}` — used by terminal
     * streams, not by desktop/browser (Desktop.svelte:86,108 pass no resume).
     */
    data class FirstMessage(
        val token: String,
        val chatId: String = "",
        val instanceUserId: String? = null,
        val modelId: String? = null,
        val resume: Resume? = null,
    ) : MachineAuth

    data class Resume(
        val cursor: Int,
        val flowControl: Boolean = false,
        val processInfo: Boolean = false,
    )

    /** URL-token auth (browser view) — the token rides the URL, no auth frame. */
    data object UrlToken : MachineAuth
}

/** One server frame or connection outcome. Binary frames are the desktop/
 *  browser payloads; text frames are control messages (terminal JSON). */
sealed interface MachineSocketEvent {
    /** Auth frame sent + handshake done; the stream is usable now. */
    data object Opened : MachineSocketEvent

    data class Text(val text: String) : MachineSocketEvent

    data class Binary(val bytes: ByteArray) : MachineSocketEvent

    /** Peer-initiated close — [code] is definitive for the retry policy.
     *  [reason] is the server's close reason (diagnostics only). */
    data class Closed(val code: Int, val reason: String) : MachineSocketEvent

    /** Transport failure (onFailure) — NO close code; callers retry. */
    data class TransportFailure(val message: String) : MachineSocketEvent
}

/** Connection lifecycle. [Closed.code] is null when the last drop was a
 *  transport failure (onFailure) — never a server-side code. */
sealed interface MachineSocketState {
    data object Idle : MachineSocketState
    data object Connecting : MachineSocketState
    data object Open : MachineSocketState
    data class Closed(val code: Int?, val reason: String?) : MachineSocketState
}

/**
 * One machine socket session. NOT a singleton — each consumer (desktop
 * screen, browser screen, terminal) owns one instance and drives its own
 * reconnect loop. [connect] returns false when no session credential exists
 * (nothing opened; caller retries later), mirroring TetherClient.connect.
 */
class MachineSocket @Inject constructor(
    private val client: OkHttpClient,
    private val session: SessionStore,
) {
    private val _state = MutableStateFlow<MachineSocketState>(MachineSocketState.Idle)
    val state: StateFlow<MachineSocketState> = _state

    private val _events = MutableSharedFlow<MachineSocketEvent>(extraBufferCapacity = 256)
    val events: SharedFlow<MachineSocketEvent> = _events

    private var webSocket: WebSocket? = null

    /** Bumped on every connect/disconnect so callbacks from a replaced or
     *  closed socket are ignored (OkHttp serializes per socket, not across). */
    private var generation = 0

    /** Opens [url] — accepts either scheme (MachinesApi.machineSocketUrl
     *  returns ws(s):// already; browserViewUrl keeps http(s):// because the
     *  frame-proxy iframe rides it). The scheme flips ONLY at request
     *  construction (TetherClient.connect pattern: replaceFirst) —
     *  tokenFor gates on the ORIGINAL origin because sameOrigin is strict
     *  about schemes. Idempotent: a second connect replaces the first. */
    fun connect(url: String, auth: MachineAuth): Boolean {
        val myGeneration = ++generation
        webSocket?.close(1000, null)
        webSocket = null
        _state.value = MachineSocketState.Connecting
        val token = (auth as? MachineAuth.FirstMessage)?.token?.takeIf { it.isNotBlank() }
            ?: tokenFor(url)
            ?: return false.also {
                _state.value = MachineSocketState.Idle
            }
        val effectiveAuth = if (auth is MachineAuth.FirstMessage) auth.copy(token = token.trim()) else auth
        val request = Request.Builder().url(url.replaceFirst("http", "ws")).build()
        val ws = client.newWebSocket(request, object : WebSocketListener() {
            // OkHttp 5: onOpen carries the handshake Response (not just the socket).
            override fun onOpen(socket: WebSocket, response: Response) {
                if (myGeneration != generation) return
                _state.value = MachineSocketState.Open
                _events.tryEmit(MachineSocketEvent.Opened)
                if (effectiveAuth is MachineAuth.FirstMessage) {
                    socket.send(buildAuth(effectiveAuth).toString())
                }
            }

            override fun onMessage(socket: WebSocket, text: String) {
                if (myGeneration != generation) return
                _events.tryEmit(MachineSocketEvent.Text(text))
            }

            override fun onMessage(socket: WebSocket, bytes: ByteString) {
                if (myGeneration != generation) return
                _events.tryEmit(MachineSocketEvent.Binary(bytes.toByteArray()))
            }

            override fun onFailure(socket: WebSocket, t: Throwable, response: Response?) {
                if (myGeneration != generation) return
                Timber.d("machine-socket: failure %s", t.message)
                _state.value = MachineSocketState.Closed(null, t.message)
                _events.tryEmit(MachineSocketEvent.TransportFailure(t.message.orEmpty()))
            }

            override fun onClosing(socket: WebSocket, code: Int, reason: String) {
                if (myGeneration != generation) return
                // The code is definitive here (peer-initiated close); onClosed
                // confirms the handshake. Recording both keeps the retry
                // policy fed whichever path the close takes (TetherClient).
                _state.value = MachineSocketState.Closed(code, reason)
            }

            override fun onClosed(socket: WebSocket, code: Int, reason: String) {
                if (myGeneration != generation) return
                _state.value = MachineSocketState.Closed(code, reason)
                _events.tryEmit(MachineSocketEvent.Closed(code, reason))
            }
        })
        webSocket = ws
        return true
    }

    /** Manual close (screen leaving / ViewModel clearing). 1000 = normal. */
    fun disconnect() {
        ++generation
        webSocket?.close(1000, null)
        webSocket = null
        _state.value = MachineSocketState.Idle
    }

    fun send(text: String) {
        webSocket?.send(text)
    }

    fun sendBytes(bytes: ByteArray) {
        webSocket?.send(ByteString.of(*bytes))
    }

    /** The auth first-message payload (pure — socket.ts:52-60). Token is
     *  trimmed server-side expectation ("Panels outlive Tether's token
     *  rotations" reads the CURRENT jwt at request time). */
    internal fun buildAuth(auth: MachineAuth.FirstMessage): JsonObject = buildJsonObject {
        auth.resume?.let { resume ->
            put("resume", true)
            put("cursor", resume.cursor)
            if (resume.flowControl) put("flow_control", true)
            if (resume.processInfo) put("process_info", true)
        }
        put("type", "auth")
        auth.instanceUserId?.let { put("instance_user_id", it) }
        auth.modelId?.let { put("model_id", it) }
        put("token", auth.token)
        put("chat_id", auth.chatId)
    }

    /** The bearer credential for the instance origin (null cross-origin —
     *  the token never rides to a different server). Same rule as
     *  TetherClient.tokenFor. Internal for tests. */
    internal fun tokenFor(url: String): String? {
        val settings = session.settingsSnapshot()
        if (settings.serverUrl.isNotBlank() && !sameOrigin(settings.serverUrl, url)) return null
        return session.credentialFor(url)
    }
}

