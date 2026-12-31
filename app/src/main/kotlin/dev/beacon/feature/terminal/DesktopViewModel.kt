package dev.beacon.feature.terminal

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.beacon.core.api.MachinesApi
import dev.beacon.core.network.machine.DesktopFrame
import dev.beacon.core.network.machine.DesktopFrames
import dev.beacon.core.network.machine.MachineAuth
import dev.beacon.core.network.machine.MachineSocket
import dev.beacon.core.network.machine.MachineSocketEvent
import dev.beacon.core.rfb.RfbClient
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/**
 * B17 · machine desktop — the consumer that drives BOTH desktop transports
 * over one [MachineSocket] (Desktop.svelte's connect/disconnect, lines
 * 56-154):
 *
 *  - **vnc** (default): [RfbClient] parses the RFB stream and decodes rects
 *    into [canvas]; input goes through [RfbClient.sendPointerEvent]/
 *    [RfbClient.sendKey].
 *  - **frames**: [DesktopFrames.parse] decodes JPEG rects into [canvas];
 *    input goes out as JSON (`{type:'mouse'|'key'|'paste'|'frameAck',…}`,
 *    native.py `Input`).
 *
 * RECONNECT (Desktop.svelte:132-145): close 4xxx → fatal "Desktop access
 * denied. Reopen this tab."; any other close/transport failure → "Reconnecting…"
 * and retry with 250 ms doubling capped at 5000 ms, reset to 250 on a live
 * frame / RFB connect.
 *
 * The canvas is a plain field (not state): the screen collects [DesktopCanvas.
 * version] and redraws [DesktopCanvas.currentBitmap].
 */
@HiltViewModel
class DesktopViewModel @Inject constructor(
    private val machines: MachinesApi,
    private val socket: MachineSocket,
) : ViewModel() {

    enum class Phase { Loading, Connecting, Live, Error, Denied }

    data class DesktopUi(
        val phase: Phase = Phase.Loading,
        val transport: String = "vnc",
        val error: String? = null,
        val status: String? = null,
        val desktopName: String? = null,
        val clipboardAvailable: Boolean = true,
        val audioAvailable: Boolean = false,
        val hideCursor: Boolean = false,
        /** VNCAuth challenge arrived — the screen shows a password dialog. */
        val credentialsRequired: Boolean = false,
    )

    private val _ui = MutableStateFlow(DesktopUi())
    val ui: StateFlow<DesktopUi> = _ui.asStateFlow()

    /** The shared drawing surface — both transports write here. */
    val canvas = DesktopCanvas()

    private var machineId: String? = null
    private var currentTransport = "vnc"
    private var rfb: RfbClient? = null
    private var generation = 0
    private var retryDelay = 250
    private var retryJob: Job? = null
    private var eventJob: Job? = null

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
        rfb = null
        _ui.value = _ui.value.copy(phase = Phase.Connecting, error = null, credentialsRequired = false)
        viewModelScope.launch {
            val flags = runCatching { machines.machineFeatures(id) }.getOrNull()
            if (myGeneration != generation) return@launch
            if (flags != null && !flags.desktopSupported) {
                _ui.value = _ui.value.copy(phase = Phase.Error, error = "This machine has no desktop.")
                return@launch
            }
            val info = runCatching { machines.desktopInfo(id) }.getOrNull()
            if (myGeneration != generation) return@launch
            if (info == null) {
                _ui.value = _ui.value.copy(phase = Phase.Error, error = "Could not read desktop capabilities.")
                return@launch
            }
            currentTransport = info.transportOrDefault
            _ui.value = _ui.value.copy(
                transport = currentTransport,
                clipboardAvailable = info.clipboardAvailable,
                audioAvailable = info.audioAvailable,
                hideCursor = info.hideCursor,
            )
            openSocket(id, myGeneration)
        }
    }

    private suspend fun openSocket(id: String, myGeneration: Int) {
        val url = runCatching { machines.machineSocketUrl(id, "desktop/stream") }.getOrNull()
        if (url == null) {
            _ui.value = _ui.value.copy(phase = Phase.Error, error = "Could not resolve the desktop socket.")
            return
        }
        // MachineSocket has one event consumer. Join the previous attempt's
        // collector before replacing the socket; connect-time events are
        // buffered until the new collector starts.
        eventJob?.cancelAndJoin()
        eventJob = null
        // First-message auth (machines.py:816-848); the token is the CURRENT
        // session JWT read at request time — MachineSocket resolves it (the
        // blank token falls through to tokenFor). Desktop.svelte passes no
        // resume/instance_user_id/model_id and no chat_id.
        val opened = socket.connect(url, MachineAuth.FirstMessage(token = "", chatId = ""))
        if (!opened) {
            scheduleRetry(myGeneration)
            return
        }
        eventJob = viewModelScope.launch {
            socket.events.collect { event ->
                if (myGeneration != generation) return@collect
                onEvent(event, myGeneration)
            }
        }
    }

    private fun onEvent(event: MachineSocketEvent, myGeneration: Int) {
        when (event) {
            is MachineSocketEvent.Opened -> {
                if (currentTransport == "vnc") startRfb(myGeneration)
                // frames: the server sends the first frame on its own
                // (FrameWindow starts ready); nothing to send on open.
            }

            is MachineSocketEvent.Binary -> {
                if (currentTransport == "vnc") rfb?.feed(event.bytes)
                else drawFrame(event.bytes)
            }

            is MachineSocketEvent.Text -> { /* the desktop stream sends no text frames */ }

            is MachineSocketEvent.Closed -> onClose(event.code, myGeneration)

            is MachineSocketEvent.TransportFailure -> {
                Timber.d("desktop-socket: transport failure %s", event.message)
                onClose(null, myGeneration)
            }
        }
    }

    private fun startRfb(myGeneration: Int) {
        val client = RfbClient(
            canvas,
            { bytes -> socket.sendBytes(bytes) },
            object : RfbClient.Listener {
                override fun onBell() { /* sound deferred */ }

                override fun onClipboard(text: String) { /* clipboard deferred */ }

                override fun onCredentialsRequired() {
                    _ui.value = _ui.value.copy(credentialsRequired = true)
                }

                override fun onSecurityFailure(status: Int, reason: String?) {
                    _ui.value = _ui.value.copy(
                        phase = Phase.Error,
                        error = reason ?: "Desktop connection failed.",
                    )
                }

                override fun onFailure(reason: String) {
                    _ui.value = _ui.value.copy(phase = Phase.Error, error = reason)
                }

                override fun onConnected() {
                    retryDelay = 250
                    _ui.value = _ui.value.copy(
                        phase = Phase.Live,
                        status = null,
                        desktopName = canvas.name.value,
                    )
                }
            },
        )
        rfb = client
        client.start()
    }

    private fun drawFrame(bytes: ByteArray) {
        when (val frame = DesktopFrames.parse(bytes)) {
            is DesktopFrame.JpegRect -> {
                canvas.drawJpeg(frame.width, frame.height, frame.x, frame.y, frame.w, frame.h, frame.jpeg)
                ackFrame()
                retryDelay = 250
                _ui.value = _ui.value.copy(phase = Phase.Live, status = null)
            }

            is DesktopFrame.H264Full -> {
                // Beacon has no WebCodecs/H.264 decoder — skip the picture
                // (FrameCanvas.svelte:72 `if (!h264) return`) but still ack so
                // the server keeps the window flowing.
                ackFrame()
            }

            is DesktopFrame.Invalid -> {
                _ui.value = _ui.value.copy(phase = Phase.Error, error = frame.reason)
            }
        }
    }

    /** `{type:'frameAck', window:3, h264:false}` (Desktop.svelte:97 — Beacon
     *  never decodes video, so h264 is always false). */
    private fun ackFrame() {
        socket.send("""{"type":"frameAck","window":3,"h264":false}""")
    }

    private fun onClose(code: Int?, myGeneration: Int) {
        rfb = null
        if (code != null && code in 4000..4999) {
            _ui.value = _ui.value.copy(
                phase = Phase.Denied,
                error = "Desktop access denied. Reopen this tab.",
                status = null,
            )
            return
        }
        _ui.value = _ui.value.copy(status = "Reconnecting…")
        scheduleRetry(myGeneration)
    }

    private fun scheduleRetry(myGeneration: Int) {
        retryJob?.cancel()
        retryJob = viewModelScope.launch {
            delay(retryDelay.toLong())
            retryDelay = minOf(retryDelay * 2, 5000)
            if (myGeneration == generation) connect()
        }
    }

    /** VNCAuth password (novnc sendCredentials → _resumeAuthentication). */
    fun resumeAuthentication(password: String) {
        _ui.value = _ui.value.copy(credentialsRequired = false)
        rfb?.resumeAuthentication(password)
    }

    /** The overlay's Retry button (Desktop.svelte:217-220) — force a fresh
     *  connect regardless of the current phase. */
    fun retry() {
        connect()
    }

    // ── Input (transport-aware) ───────────────────────────────────────────

    /** Pointer state — [buttons] is the DOM bitmask (1 left, 2 right, 4
     *  middle, 8 back, 16 forward), matching NativeDesktop.svelte's frames
     *  payload. RFB uses a different bit order, so convert only at that
     *  boundary (noVNC _convertButtonMask). */
    fun sendPointer(x: Int, y: Int, buttons: Int) {
        if (currentTransport == "vnc") {
            rfb?.sendPointerEvent(x, y, domButtonsToRfb(buttons))
        } else {
            socket.send("""{"type":"mouse","x":$x,"y":$y,"buttons":$buttons}""")
        }
    }

    /** Key event. [keysym] != 0 for special keys (VNC); printable characters
     *  carry keysym 0 and use [unicodeChar] instead (novnc reads event.key). */
    fun sendKey(domCode: String?, keysym: Int, unicodeChar: Int, down: Boolean) {
        if (currentTransport == "vnc") {
            val ks = keysym.takeIf { it != 0 } ?: unicodeChar
            if (ks != 0) rfb?.sendKey(ks, 0, down)
        } else {
            domCode?.let { socket.send("""{"type":"key","code":"$it","down":$down}""") }
        }
    }

    /** Paste — frames sends `{type:'paste', text, shift}`; VNC synthesises
     *  Ctrl+V (Desktop.svelte:155-167). */
    fun sendPaste(text: String, shift: Boolean = false) {
        if (currentTransport == "vnc") {
            rfb?.clipboardPasteFrom(text)
        } else {
            socket.send("""{"type":"paste","text":${jsonString(text)},"shift":$shift}""")
        }
    }

    /** Release all keys/buttons (native.py `{type:'release'}`; novnc blur). */
    fun sendRelease() {
        if (currentTransport != "vnc") socket.send("""{"type":"release"}""")
    }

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
        socket.disconnect()
        rfb = null
    }
}