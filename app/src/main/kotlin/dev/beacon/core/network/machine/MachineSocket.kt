package dev.beacon.core.network.machine

import dev.beacon.core.data.SessionStore
import dev.beacon.core.data.sameOrigin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.receiveAsFlow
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
 * (desktop 250→5000 doubling, fatal on 4xxx; terminal 1000→10000 doubling,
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
    /** Transport open. For FirstMessage auth, the auth frame is queued before
     *  this event so consumer resize/ping frames follow it on the wire. */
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

    private data class GenerationEvent(
        val generation: Int,
        val event: MachineSocketEvent,
    )

    // OkHttp invokes listeners before connect returns and possibly before a
    // collector starts. A channel retains those events instead of dropping
    // them like a SharedFlow with no subscribers. Each socket has one owner,
    // so a single-consumer channel matches the existing lifecycle.
    private val _events = Channel<GenerationEvent>(Channel.UNLIMITED)
    val events: Flow<MachineSocketEvent> = _events.receiveAsFlow().mapNotNull { buffered ->
        // Do not let events queued by a replaced socket leak into a retry's
        // new collector. The callback guards use this same generation value.
        buffered.event.takeIf { buffered.generation == generation }
    }

    private var webSocket: WebSocket? = null

    /** Bumped on every connect/disconnect so callbacks from a replaced or
     *  closed socket are ignored (OkHttp serializes per socket, not across). */
    @Volatile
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
        val request = Request.Builder().url(webSocketUrl(url)).build()
        val ws = client.newWebSocket(request, object : WebSocketListener() {
            // OkHttp 5: onOpen carries the handshake Response (not just the socket).
            override fun onOpen(socket: WebSocket, response: Response) {
                if (myGeneration != generation) return
                // The auth frame must be the FIRST text frame. In particular a
                // terminal consumer may send resize/ping as soon as Opened is
                // observed, so do not publish Opened before this send.
                if (effectiveAuth is MachineAuth.FirstMessage) {
                    socket.send(buildAuth(effectiveAuth).toString())
                }
                _state.value = MachineSocketState.Open
                emitEvent(myGeneration, MachineSocketEvent.Opened)
            }

            override fun onMessage(socket: WebSocket, text: String) {
                if (myGeneration != generation) return
                emitEvent(myGeneration, MachineSocketEvent.Text(text))
            }

            override fun onMessage(socket: WebSocket, bytes: ByteString) {
                if (myGeneration != generation) return
                emitEvent(myGeneration, MachineSocketEvent.Binary(bytes.toByteArray()))
            }

            override fun onFailure(socket: WebSocket, t: Throwable, response: Response?) {
                if (myGeneration != generation) return
                Timber.d("machine-socket: failure %s", t.message)
                _state.value = MachineSocketState.Closed(null, t.message)
                emitEvent(myGeneration, MachineSocketEvent.TransportFailure(t.message.orEmpty()))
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
                emitEvent(myGeneration, MachineSocketEvent.Closed(code, reason))
            }
        })
        webSocket = ws
        return true
    }

    private fun emitEvent(myGeneration: Int, event: MachineSocketEvent) {
        val result = _events.trySend(GenerationEvent(myGeneration, event))
        check(result.isSuccess) { "Machine socket event channel is closed: $event" }
    }

    /** Rewrite only the leading HTTP(S) scheme; never alter a path or an
     *  existing WebSocket scheme. */
    internal fun webSocketUrl(url: String): String = when {
        url.startsWith("http://") -> "ws://" + url.substring("http://".length)
        url.startsWith("https://") -> "wss://" + url.substring("https://".length)
        else -> url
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
        // machineSocketUrl returns ws(s), while SessionStore origins are
        // http(s). Normalize only for credential lookup; never put the token
        // in the WebSocket URL or send it cross-origin.
        val credentialUrl = when {
            url.startsWith("ws://") -> "http://" + url.substring("ws://".length)
            url.startsWith("wss://") -> "https://" + url.substring("wss://".length)
            else -> url
        }
        val settings = session.settingsSnapshot()
        if (settings.serverUrl.isNotBlank() && !sameOrigin(settings.serverUrl, credentialUrl)) return null
        return session.credentialFor(credentialUrl)
    }
}

