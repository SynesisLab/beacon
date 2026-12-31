package dev.beacon.feature.terminal

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.beacon.core.api.BrowserSession
import dev.beacon.core.api.MachinesApi
import dev.beacon.core.network.machine.DesktopFrame
import dev.beacon.core.network.machine.DesktopFrames
import dev.beacon.core.network.machine.MachineAuth
import dev.beacon.core.network.machine.MachineSocket
import dev.beacon.core.network.machine.MachineSocketEvent
import dev.beacon.core.network.machine.MachineSocketState
import dev.beacon.core.rfb.RfbClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import timber.log.Timber
import javax.inject.Inject

/**
 * B17 · the machine browser — the Chrome WS stream consumer
 * (ChromeBrowser.svelte parity).
 *
 * LIFECYCLE (browser.ts:15-28 + Tabs.svelte stopSession): [bind] creates the
 * browser session (POST browser/sessions; the machine server hard-codes
 * `mode:'chrome'`, so the chrome WS stream is the only path — the proxy-mode
 * iframe is deferred). Leaving the screen DELETEs the session (tab-close
 * semantics) so the server does not accumulate Chrome tabs.
 *
 * TWO SOCKETS (ChromeBrowser.svelte:57-105 + 193-296):
 *  - **stream** (`{viewUrl}/stream`, URL-token auth): the control channel.
 *    On open the client announces `frames` + `quality` + `visibility` +
 *    `viewport` (chrome.py:811-877); the server answers `{type:'state',…}`
 *    (URL bar + back/forward + `transport`) and then either binary JPEG rects
 *    (after `frames`, ack-gated via `frameAck {window:3}`) or legacy JSON
 *    `{type:'frame', data:base64}` frames.
 *  - **vnc** (`{viewUrl}/vnc`): opened ONLY when a state message reports
 *    `transport:'vnc'` (the machine has an X display — chrome.py:653). RFB
 *    rides this second socket through [RfbClient]; the stream socket keeps
 *    carrying state updates.
 *
 * RETRY (ChromeBrowser.svelte:255-277): close 4000 → "Browser opened in
 * another viewer."; other 4xxx → "Browser session expired. Reopen this tab."
 * — both FATAL (no retry). Any other close/transport failure → retry ≤3
 * attempts at min(1000·2^(n-1), 10000) ms. The VNC socket retries ≤3 at
 * 2000 ms (ChromeBrowser.svelte:83-98). Both sockets carry a 15 s connection
 * timeout (closed when no frame/state has arrived).
 *
 * The canvas is a plain field (not state): the screen collects
 * [DesktopCanvas.version] and redraws [DesktopCanvas.currentBitmap].
 */
@HiltViewModel
class BrowserViewModel @Inject constructor(
    private val machines: MachinesApi,
    private val json: Json,
    private val sockets: javax.inject.Provider<MachineSocket>,
) : ViewModel() {

    enum class Phase { Loading, Connecting, Live, Error }

    data class BrowserUi(
        val phase: Phase = Phase.Loading,
        /** The current page URL (address bar) — from state messages. */
        val url: String = "",
        val title: String = "",
        val canGoBack: Boolean = false,
        val canGoForward: Boolean = false,
        val error: String? = null,
        val status: String? = null,
        /** "frames" | "vnc" once a state message arrives; "" before. */
        val transport: String = "",
        /** VNCAuth challenge arrived — the screen shows a password dialog. */
        val credentialsRequired: Boolean = false,
    )

    private val _ui = MutableStateFlow(BrowserUi())
    val ui: StateFlow<BrowserUi> = _ui.asStateFlow()

    /** The shared drawing surface — both transports write here. */
    val canvas = DesktopCanvas()

    /** One key event, pre-mapped by the screen (Android KeyEvent → protocol). */
    data class KeyInput(
        val domCode: String?,
        val keysym: Int,
        val unicodeChar: Int,
        val windowsVK: Int,
        val modifiers: Int,
        val down: Boolean,
        /** DOM values supplied by [BrowserKeys]; defaults keep VNC/desktop callers simple. */
        val key: String? = null,
        val text: String? = null,
        val commands: List<String> = emptyList(),
    )

    private val stream = sockets.get()
    private var vncSocket: MachineSocket? = null

    private var machineId: String? = null
    private var session: BrowserSession? = null
    private var viewUrl: String? = null
    private var currentUrl = ""
    private var pendingNavigation: String? = null
    private var transport = ""
    private var hasConnected = false
    private var generation = 0
    private var attempts = 0
    private var vncAttempts = 0
    private var retryJob: Job? = null
    private var eventJob: Job? = null
    private var timeoutJob: Job? = null
    private var vncRetryJob: Job? = null
    private var vncEventJob: Job? = null
    private var vncTimeoutJob: Job? = null
    private var rfb: RfbClient? = null
    private var viewportWidth = 1024
    private var viewportHeight = 768
    private var viewportMobile = false

    /** Called by the screen (LaunchedEffect) with the route's machine id. */
    fun bind(machineId: String) {
        if (this.machineId == machineId && _ui.value.phase != Phase.Loading) return
        this.machineId = machineId
        connect()
    }

    private fun connect() {
        val id = machineId ?: return
        val myGeneration = ++generation
        retryJob?.cancel()
        eventJob?.cancel()
        timeoutJob?.cancel()
        stopVnc()
        rfb = null
        _ui.value = _ui.value.copy(
            phase = Phase.Connecting,
            status = "Connecting…",
            error = null,
            credentialsRequired = false,
        )
        viewModelScope.launch {
            // browser.ts:15-28 — create once, reuse across retries (the Chrome
            // tab outlives a dropped stream).
            val created = session ?: runCatching { machines.createBrowserSession(id) }.getOrNull()
            if (myGeneration != generation) return@launch
            if (created == null) {
                _ui.value = _ui.value.copy(
                    phase = Phase.Error,
                    status = null,
                    error = "Could not create a browser session.",
                )
                return@launch
            }
            session = created
            currentUrl = created.url
            _ui.value = _ui.value.copy(url = created.url, title = created.title)
            openStream(id, created, myGeneration)
        }
    }

    private suspend fun openStream(id: String, session: BrowserSession, myGeneration: Int) {
        val resolved = runCatching { machines.browserViewUrl(id, session) }.getOrNull()
        if (resolved == null) {
            _ui.value = _ui.value.copy(phase = Phase.Error, status = null, error = "Could not resolve the browser view.")
            return
        }
        viewUrl = resolved
        // MachineSocket exposes a single-consumer channel. The previous
        // attempt's collector may still be unwinding after cancellation; join
        // it before opening the replacement socket so the two collectors never
        // overlap. Events emitted by connect itself are buffered by MachineSocket.
        eventJob?.cancelAndJoin()
        eventJob = null
        // Each attempt gets its own first-frame/state window. A previous
        // successful connection must not disable the next attempt's timeout.
        hasConnected = false
        // URL-token auth (machines.py:481-500): the token rides the URL path,
        // NO first-message auth. MachineSocket.connect flips http→ws.
        val opened = stream.connect("$resolved/stream", MachineAuth.UrlToken)
        if (!opened) {
            // A false return means no socket/event will arrive. Use the same
            // increment/cap/retry path as a transport close.
            onStreamClose(null, myGeneration)
            return
        }
        // 15 s connection timeout (ChromeBrowser.svelte:200) — closed when no
        // frame/state has arrived, which feeds the retry path.
        timeoutJob?.cancel()
        timeoutJob = viewModelScope.launch {
            delay(15_000)
            if (myGeneration == generation && !hasConnected) {
                stream.disconnect()
                // MachineSocket.disconnect suppresses its own close callback;
                // explicitly enter the retry path for this timed-out attempt.
                onStreamClose(null, myGeneration)
            }
        }
        eventJob = viewModelScope.launch {
            stream.events.collect { event ->
                if (myGeneration != generation) return@collect
                onStreamEvent(event, myGeneration)
            }
        }
    }

    private suspend fun onStreamEvent(event: MachineSocketEvent, myGeneration: Int) {
        when (event) {
            is MachineSocketEvent.Opened -> {
                // ChromeBrowser.svelte:203-215 — announce capabilities on open.
                stream.send("""{"type":"frames"}""")
                stream.send("""{"type":"quality","quality":"balanced"}""")
                stream.send("""{"type":"visibility","visible":true}""")
                sendViewport()
                pendingNavigation?.let {
                    stream.send("""{"type":"navigate","url":${jsonString(it)}}""")
                    pendingNavigation = null
                }
            }

            is MachineSocketEvent.Binary -> {
                markConnected()
                drawFrame(event.bytes)
            }

            is MachineSocketEvent.Text -> onText(event.text, myGeneration)

            is MachineSocketEvent.Closed -> onStreamClose(event.code, myGeneration)

            is MachineSocketEvent.TransportFailure -> {
                Timber.d("browser-socket: transport failure %s", event.message)
                onStreamClose(null, myGeneration)
            }
        }
    }

    /** First frame/state arrived — clears the timeout, resets the retry count
     *  (ChromeBrowser.svelte:229-243). */
    private fun markConnected() {
        hasConnected = true
        attempts = 0
        timeoutJob?.cancel()
        _ui.value = _ui.value.copy(status = null, phase = Phase.Live)
    }

    private suspend fun onText(text: String, myGeneration: Int) {
        val msg = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return
        when (msg["type"]?.jsonPrimitive?.content) {
            "state" -> {
                markConnected()
                val url = msg["url"]?.jsonPrimitive?.content.orEmpty()
                val title = msg["title"]?.jsonPrimitive?.content.orEmpty()
                val error = msg["error"]?.jsonPrimitive?.content.orEmpty()
                val t = msg["transport"]?.jsonPrimitive?.content ?: "jpeg"
                transport = t
                currentUrl = url
                _ui.value = _ui.value.copy(
                    url = url,
                    title = title,
                    canGoBack = msg["canGoBack"]?.jsonPrimitive?.booleanOrNull == true,
                    canGoForward = msg["canGoForward"]?.jsonPrimitive?.booleanOrNull == true,
                    error = error.ifBlank { null },
                    // The web clears the status unless the transport is vnc
                    // (ChromeBrowser.svelte:242).
                    status = if (t == "vnc") _ui.value.status else null,
                    transport = t,
                )
                if (t == "vnc") startVnc(myGeneration)
            }

            "frame" -> {
                // Legacy JSON frame (the server sends these only until the
                // client announces `frames`): a base64 JPEG full picture.
                markConnected()
                val data = msg["data"]?.jsonPrimitive?.content.orEmpty()
                val w = msg["width"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
                val h = msg["height"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
                drawJpegBase64(data, w, h)
            }
        }
    }

    private fun drawFrame(bytes: ByteArray) {
        when (val frame = DesktopFrames.parse(bytes)) {
            is DesktopFrame.JpegRect -> {
                canvas.drawJpeg(frame.width, frame.height, frame.x, frame.y, frame.w, frame.h, frame.jpeg)
                ackFrame()
            }

            is DesktopFrame.H264Full -> {
                // Beacon has no WebCodecs/H.264 decoder — skip the picture but
                // still ack so the server keeps the window flowing.
                ackFrame()
            }

            is DesktopFrame.Invalid -> {
                _ui.value = _ui.value.copy(error = frame.reason)
            }
        }
    }

    /** `{type:'frameAck', window:3}` (ChromeBrowser.svelte:233) — chrome.py
     *  reads only `window` (no h264 field, unlike the desktop's native.py). */
    private fun ackFrame() {
        stream.send("""{"type":"frameAck","window":3}""")
    }

    private fun drawJpegBase64(data: String, width: Int, height: Int) {
        val jpeg = runCatching { android.util.Base64.decode(data, android.util.Base64.DEFAULT) }.getOrNull()
            ?: return
        if (width > 0 && height > 0 && (canvas.width != width || canvas.height != height)) {
            canvas.resize(width, height)
        }
        canvas.drawJpeg(width, height, 0, 0, width, height, jpeg)
    }

    private fun onStreamClose(code: Int?, myGeneration: Int) {
        timeoutJob?.cancel()
        timeoutJob = null
        stopVnc()
        transport = ""
        if (code != null && code in 4000..4999) {
            _ui.value = _ui.value.copy(
                phase = Phase.Error,
                status = null,
                error = if (code == 4000) "Browser opened in another viewer."
                else "Browser session expired. Reopen this tab.",
            )
            return
        }
        if (++attempts >= 3) {
            _ui.value = _ui.value.copy(phase = Phase.Error, status = null, error = "Chrome connection failed.")
            return
        }
        _ui.value = _ui.value.copy(error = null, status = if (hasConnected) "Reconnecting…" else "Connecting…")
        retryJob?.cancel()
        retryJob = viewModelScope.launch {
            delay(retryDelayMs(attempts))
            if (myGeneration == generation) connect()
        }
    }

    // ── VNC fallback (ChromeBrowser.svelte:57-105) ────────────────────────

    private suspend fun startVnc(myGeneration: Int) {
        if (vncSocket != null || transport != "vnc") return
        val url = viewUrl ?: return
        // A VNC retry replaces the MachineSocket instance. Join the old
        // single-consumer collector before connecting its replacement.
        vncEventJob?.cancelAndJoin()
        vncEventJob = null
        val channel = sockets.get()
        val opened = channel.connect("$url/vnc", MachineAuth.UrlToken)
        if (!opened) {
            onVncClose(null, myGeneration)
            return
        }
        vncSocket = channel
        vncTimeoutJob?.cancel()
        vncTimeoutJob = viewModelScope.launch {
            delay(15_000)
            if (myGeneration == generation && rfb?.connState != RfbClient.ConnState.CONNECTED) {
                channel.disconnect()
                onVncClose(null, myGeneration)
            }
        }
        vncEventJob = viewModelScope.launch {
            channel.events.collect { event ->
                if (myGeneration != generation) return@collect
                onVncEvent(event, myGeneration)
            }
        }
    }

    private fun onVncEvent(event: MachineSocketEvent, myGeneration: Int) {
        when (event) {
            is MachineSocketEvent.Opened -> startRfb(myGeneration)
            is MachineSocketEvent.Binary -> rfb?.feed(event.bytes)
            is MachineSocketEvent.Text -> { /* the VNC socket sends no text frames */ }
            is MachineSocketEvent.Closed -> onVncClose(event.code, myGeneration)
            is MachineSocketEvent.TransportFailure -> onVncClose(null, myGeneration)
        }
    }

    private fun startRfb(myGeneration: Int) {
        val channel = vncSocket ?: return
        val client = RfbClient(
            canvas,
            { bytes -> channel.sendBytes(bytes) },
            object : RfbClient.Listener {
                override fun onBell() { /* sound deferred */ }

                override fun onClipboard(text: String) { /* clipboard deferred */ }

                override fun onCredentialsRequired() {
                    _ui.value = _ui.value.copy(credentialsRequired = true)
                }

                override fun onSecurityFailure(status: Int, reason: String?) {
                    _ui.value = _ui.value.copy(error = reason ?: "Browser connection failed.")
                }

                override fun onFailure(reason: String) {
                    _ui.value = _ui.value.copy(error = reason)
                }

                override fun onConnected() {
                    // ChromeBrowser.svelte:77-81 — clear the timeout, reset the
                    // retry count, clear the status.
                    vncAttempts = 0
                    vncTimeoutJob?.cancel()
                    _ui.value = _ui.value.copy(status = null)
                }
            },
        )
        rfb = client
        client.start()
    }

    private fun onVncClose(code: Int?, myGeneration: Int) {
        vncTimeoutJob?.cancel()
        vncTimeoutJob = null
        stopVnc()
        if (code != null && code in 4000..4999) {
            _ui.value = _ui.value.copy(
                phase = Phase.Error,
                status = null,
                error = "Browser opened in another viewer. Reopen this tab.",
            )
            return
        }
        if (++vncAttempts >= 3) {
            _ui.value = _ui.value.copy(phase = Phase.Error, status = null, error = "Chrome display connection failed.")
            return
        }
        _ui.value = _ui.value.copy(status = "Reconnecting…")
        vncRetryJob?.cancel()
        vncRetryJob = viewModelScope.launch {
            delay(2000)
            if (myGeneration == generation) startVnc(myGeneration)
        }
    }

    private fun stopVnc() {
        vncEventJob?.cancel()
        vncTimeoutJob?.cancel()
        vncSocket?.disconnect()
        vncSocket = null
        rfb = null
    }

    /** VNCAuth password (novnc sendCredentials → _resumeAuthentication). */
    fun resumeAuthentication(password: String) {
        _ui.value = _ui.value.copy(credentialsRequired = false)
        rfb?.resumeAuthentication(password)
    }

    // ── Commands (ChromeBrowser.svelte:106-112) ───────────────────────────

    /** Sends a chrome-protocol command when the stream socket is open; a
     *  navigate issued before the socket opens is queued (pendingNavigation). */
    private fun command(json: String) {
        if (stream.state.value == MachineSocketState.Open) stream.send(json)
    }

    fun navigate(value: String) {
        val input = value.trim()
        if (input.isEmpty()) return
        val absolute = parseAddress(input) ?: run {
            _ui.value = _ui.value.copy(error = "Enter an HTTP or HTTPS URL without credentials.")
            return
        }
        currentUrl = absolute
        _ui.value = _ui.value.copy(url = absolute, error = null)
        if (stream.state.value == MachineSocketState.Open) {
            stream.send("""{"type":"navigate","url":${jsonString(absolute)}}""")
        } else {
            pendingNavigation = absolute
        }
        // browser.ts persist (Browser.svelte:168) — fire-and-forget.
        session?.let { sess ->
            viewModelScope.launch {
                runCatching {
                    machines.patchBrowserSession(
                        machineId.orEmpty(),
                        sess.id,
                        kotlinx.serialization.json.buildJsonObject {
                            put("url", absolute)
                            put("title", hostOf(absolute))
                        },
                    )
                }
            }
        }
    }

    fun goBack() = command("""{"type":"back"}""")

    fun goForward() = command("""{"type":"forward"}""")

    fun reload() = command("""{"type":"reload"}""")

    /** The screen reports its container size (CSS px = dp) — chrome.py clamps
     *  to 240..2560 × 200..2160 (chrome.py:842-843). */
    fun setViewport(width: Int, height: Int, mobile: Boolean = false) {
        viewportWidth = width
        viewportHeight = height
        viewportMobile = mobile
        if (stream.state.value == MachineSocketState.Open) sendViewport()
    }

    private fun sendViewport() {
        stream.send(
            """{"type":"viewport","width":$viewportWidth,"height":$viewportHeight,"mobile":$viewportMobile}"""
        )
    }

    // ── Input (transport-aware) ───────────────────────────────────────────

    /** Pointer — [event] is the DOM mouse event name ("mousePressed" /
     *  "mouseReleased" / "mouseMoved"). [buttons] and [button] come from the
     *  shared pointer tracker; frames/Chrome use the DOM mask directly while
     *  VNC converts it to RFB's bit order. */
    fun sendMouse(
        event: String,
        x: Int,
        y: Int,
        buttons: Int = if (event == "mousePressed") 1 else 0,
        button: String = "left",
    ) {
        if (transport == "vnc") {
            rfb?.sendPointerEvent(x, y, domButtonsToRfb(buttons))
            return
        }
        val clickCount = if (event == "mouseMoved") 0 else 1
        stream.send(
            """{"type":"mouse","event":"$event","x":$x,"y":$y,"button":"$button",""" +
                """"buttons":$buttons,"clickCount":$clickCount,"modifiers":0}"""
        )
    }

    /** Key event. [KeyInput.keysym] != 0 for special keys (VNC); printable
     *  characters carry keysym 0 and use [KeyInput.unicodeChar] instead. The
     *  chrome transport sends `text` on keyDown only (ChromeBrowser.svelte:
     *  187-190) and derives the DOM `key` from the character or the code. */
    fun sendKey(input: KeyInput) {
        if (transport == "vnc") {
            val ks = input.keysym.takeIf { it != 0 } ?: input.unicodeChar
            if (ks != 0) rfb?.sendKey(ks, 0, input.down)
            return
        }
        val printable = input.unicodeChar != 0 && input.keysym == 0
        val key = input.key ?: if (printable) input.unicodeChar.toChar().toString() else keyNameFor(input.domCode)
        val unmodified = input.modifiers and (2 or 4) == 0
        val text = input.text ?: if (input.down && printable && unmodified) {
            input.unicodeChar.toChar().toString()
        } else {
            null
        }
        val payload = buildJsonObject {
            put("type", "key")
            put("event", if (input.down) "keyDown" else "keyUp")
            put("code", input.domCode.orEmpty())
            put("key", key)
            if (input.commands.isNotEmpty()) {
                put("commands", JsonArray(input.commands.map { JsonPrimitive(it) }))
            }
            text?.let { put("text", it) }
            put("windowsVirtualKeyCode", input.windowsVK)
            put("modifiers", input.modifiers)
        }
        stream.send(payload.toString())
    }

    /** DOM key name for a DOM code (ChromeBrowser.svelte:160 maps the four
     *  modifier keys; everything else uses the code as the key). */
    private fun keyNameFor(domCode: String?): String = when (domCode) {
        "Space" -> " "
        "ShiftLeft", "ShiftRight" -> "Shift"
        "ControlLeft", "ControlRight" -> "Control"
        "AltLeft", "AltRight" -> "Alt"
        "MetaLeft", "MetaRight" -> "Meta"
        else -> domCode.orEmpty()
    }

    /** Address parsing (Browser.svelte:120-131): scheme detection, local-host
     *  default (http), relative resolution against the current URL, and the
     *  http/https + no-credentials validation. Null when invalid. */
    private fun parseAddress(input: String): String? = parseAddress(input, currentUrl)

    companion object {
        /** ChromeBrowser.svelte's 1 s doubling delay, capped at 10 s. Attempts
         *  are one-based; the coerce also keeps a stale/duplicate close harmless. */
        internal fun retryDelayMs(attempt: Int): Long {
            val exponent = (attempt.coerceAtLeast(1) - 1).coerceAtMost(10)
            return minOf(1000L shl exponent, 10_000L)
        }

        /** Pure address parsing — see [parseAddress]. [currentUrl] is the
         *  base for relative ("/path", "?query", "#frag") inputs. */
        internal fun parseAddress(input: String, currentUrl: String): String? {
            // A relative input ("/path", "?query", "#frag") needs a base — the
            // web throws here (Browser.svelte:125 `new URL(input, currentUrl)`
            // with an empty currentUrl). Reject instead of building "https:///…".
            if (Regex("^[/?#]").containsMatchIn(input) && currentUrl.isEmpty()) return null
            val hasScheme = Regex("^[a-z][a-z\\d+.-]*:", RegexOption.IGNORE_CASE).containsMatchIn(input) &&
                !Regex("^[^/]+:\\d+(?:[/?#]|$)", RegexOption.IGNORE_CASE).containsMatchIn(input)
            val local = Regex("^(localhost|127\\.0\\.0\\.1|0\\.0\\.0\\.0|\\[::1\\])(?=[:/?#]|$)", RegexOption.IGNORE_CASE)
                .containsMatchIn(input)
            val candidate = when {
                Regex("^[/?#]").containsMatchIn(input) && currentUrl.isNotEmpty() -> {
                    if (input.startsWith("?")) {
                        // java.net.URI.resolve drops the base's last path segment
                        // for a query-only reference (RFC 2396 lineage); inherit
                        // the base's full path like the web's URL constructor
                        // (Browser.svelte:125 `new URL(input, currentUrl)`).
                        currentUrl.substringBefore('?') + "?" + input.removePrefix("?")
                    } else {
                        runCatching { java.net.URI(currentUrl).resolve(input).toString() }.getOrNull()
                    }
                }
                hasScheme -> input
                local -> "http://$input"
                else -> "https://$input"
            } ?: return null
            val uri = runCatching { java.net.URI(candidate) }.getOrNull() ?: return null
            if (uri.scheme !in listOf("http", "https")) return null
            if (uri.userInfo != null) return null
            return uri.toString()
        }
    }

    private fun hostOf(url: String): String =
        runCatching { java.net.URI(url).host }.getOrNull().orEmpty()

    private fun jsonString(s: String): String = buildString {
        append('"')
        for (c in s) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
        }
        append('"')
    }

    override fun onCleared() {
        retryJob?.cancel()
        eventJob?.cancel()
        timeoutJob?.cancel()
        vncRetryJob?.cancel()
        vncEventJob?.cancel()
        vncTimeoutJob?.cancel()
        stream.disconnect()
        vncSocket?.disconnect()
        rfb = null
        // Tab-close semantics (Tabs.svelte:556-561 stopSession): DELETE the
        // session so the server does not accumulate Chrome tabs. Fire-and-
        // forget on a fresh scope — viewModelScope may already be cancelled.
        val id = machineId
        val sid = session?.id
        if (id != null && sid != null) {
            CoroutineScope(Dispatchers.IO).launch {
                runCatching { machines.deleteBrowserSession(id, sid) }
            }
        }
    }
}