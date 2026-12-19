package dev.beacon.core.rfb

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import kotlin.math.abs

/**
 * B17 RFB client — the transport-agnostic port of noVNC's rfb.js state
 * machine (reference: /tmp/opencode/novnc/rfb.js, master).
 *
 * The consumer (the machine desktop WS client, or a test) drives it:
 *  - [start] begins the handshake (the SERVER speaks first — nothing is sent);
 *  - [feed] delivers one WS binary frame; the client parses it, decodes rects
 *    into [display], and emits outbound bytes through [send];
 *  - [resumeAuthentication] supplies the VNCAuth password after a
 *    [Listener.onCredentialsRequired] pause (novnc sendCredentials →
 *    _resumeAuthentication → setTimeout(initMsg, 0), rfb.js:434/:2314);
 *  - [socketClosed] mirrors novnc's _socketClose (rfb.js:652).
 *
 * Everything is pure JVM — no Android imports — so RfbClientTest replays
 * captured byte streams byte-exact.
 *
 * RESUME SEMANTICS (the hard part): every handler pre-checks [RfbStream.need]
 * before consuming; when short it rewinds exactly what it consumed (novnc's
 * rQwait goback) and returns false, so the next [feed] re-invokes the handler
 * from scratch. Stateful rect decoders are the exception — they keep their own
 * partial state and resume mid-rect (the FBU header/rect-header stay consumed;
 * [normalMsg] forces msgType 0 while [fbuRects] > 0, rfb.js:2561).
 *
 * DEVIATIONS FROM novnc (deliberate):
 *  - no WebCodecs H264 decoder → encodingH264 is never advertised;
 *  - no display.pending()/flush() backpressure (Beacon draws synchronously);
 *  - version is stored as TENTHS (33/37/38) instead of JS floats, so the
 *    `>= 3.7` / `>= 3.8` comparisons become `>= 37` / `>= 38`;
 *  - clipboard UTF-8 decoding is lenient (replacement chars) instead of
 *    throwing on malformed input.
 */
internal class RfbClient(
    private val display: RfbDisplay,
    private val send: (ByteArray) -> Unit,
    private val listener: Listener,
) {

    /** novnc CustomEvent surface (rfb.js dispatch sites noted per method). */
    interface Listener {
        /** "bell" event (rfb.js:2582). */
        fun onBell()
        /** "clipboard" event (rfb.js:2345 standard, :2483 extended provide). */
        fun onClipboard(text: String)
        /** "credentialsrequired" event (rfb.js:1779) — VNCAuth needs a password. */
        fun onCredentialsRequired()
        /** "securityfailure" event (rfb.js:1629 reason, :2131 status-only). */
        fun onSecurityFailure(status: Int, reason: String?)
        /** _fail (rfb.js:955) — permanent failure; [reason] is the novnc message. */
        fun onFailure(reason: String)
        /** "connect" event (rfb.js:930) — handshake complete, first FBU pending. */
        fun onConnected()
    }

    enum class ConnState { IDLE, CONNECTING, CONNECTED, DISCONNECTED }

    /** novnc `_rfbInitState` values (rfb.js:2272-2279). */
    private enum class InitState {
        NONE, PROTOCOL_VERSION, SECURITY, AUTHENTICATION,
        SECURITY_RESULT, SECURITY_REASON, CLIENT_INIT, SERVER_INIT,
    }

    var connState: ConnState = ConnState.IDLE
        private set

    /** novnc `resizeSession` option (rfb.js:300/:359) — consumer enables it. */
    var resizeSession: Boolean = false

    // ---- novnc constructor defaults (rfb.js:119-147, :296-305) ----
    private var rfbVersion = 0          // tenths: 33 / 37 / 38
    private var rfbMaxVersion = 38
    private var authScheme = -1
    private var password: String? = null // novnc: undefined until sendCredentials
    private var shared = true
    private var repeaterID = ""
    private var viewOnly = false
    private var qualityLevel = 6
    private var compressionLevel = 2

    private var initState = InitState.NONE
    private var fbWidth = 0
    private var fbHeight = 0
    private var fbName = ""
    private var fbDepth = 24
    private var supportsFence = false
    private var supportsContinuousUpdates = false
    private var enabledContinuousUpdates = false
    private var qemuExtKeyEventSupported = false
    private var extendedPointerEventSupported = false
    private var supportsSetDesktopSize = false
    private var pendingRemoteResize = false
    private var screenID = 0
    private var screenFlags = 0
    private var rfbXvpVer = 0
    private var securityContext = ""
    private var securityStatus = 0

    private var clipboardText: String? = null
    private val clipboardServerCapabilitiesFormats = HashMap<Int, Boolean>()
    private val clipboardServerCapabilitiesActions = HashMap<Int, Boolean>()

    private val stream = RfbStream()
    private val out = ByteArrayOutputStream()

    // FBU state (novnc `_FBU`, rfb.js:2617-2664)
    private var fbuRects = 0
    private var fbuX = 0
    private var fbuY = 0
    private var fbuWidth = 0
    private var fbuHeight = 0
    private var fbuEncoding: Int? = null

    /** novnc `_decoders` (rfb.js:249-258) minus H264 (no WebCodecs in Beacon). */
    private val decoders: Map<Int, RfbRectDecoder> = mapOf(
        RfbEncodings.ENCODING_RAW to RawRectDecoder(),
        RfbEncodings.ENCODING_COPY_RECT to CopyRectRectDecoder(),
        RfbEncodings.ENCODING_RRE to RreRectDecoder(),
        RfbEncodings.ENCODING_HEXTILE to HextileRectDecoder(),
        RfbEncodings.ENCODING_ZLIB to ZlibRectDecoder(),
        RfbEncodings.ENCODING_TIGHT to TightRectDecoder(),
        RfbEncodings.ENCODING_TIGHT_PNG to TightPngRectDecoder(),
        RfbEncodings.ENCODING_ZRLE to ZrleRectDecoder(),
        RfbEncodings.ENCODING_JPEG to JpegRectDecoder(),
    )

    // ------------------------------------------------------------------
    // Public API — consumer-driven
    // ------------------------------------------------------------------

    /** novnc _socketOpen (rfb.js:641): begin the handshake. Server speaks first. */
    fun start() {
        connState = ConnState.CONNECTING
        initState = InitState.PROTOCOL_VERSION
    }

    /** Delivers one WS binary frame (novnc sock.js onmessage → _handleMessage). */
    fun feed(bytes: ByteArray) {
        stream.append(bytes)
        handleMessage()
    }

    /**
     * novnc sendCredentials (rfb.js:434) → _resumeAuthentication (:2314).
     * The VNCAuth challenge is still buffered (the password check precedes
     * rQshiftBytes), so re-running the message loop completes the handshake.
     */
    fun resumeAuthentication(password: String) {
        this.password = password
        handleMessage()
    }

    /** novnc _socketClose (rfb.js:652). */
    fun socketClosed() {
        when (connState) {
            ConnState.CONNECTING -> fail("Connection closed")
            ConnState.CONNECTED -> connState = ConnState.DISCONNECTED
            ConnState.DISCONNECTED -> fail("Unexpected server disconnect when already disconnected")
            ConnState.IDLE -> fail("Unexpected server disconnect before connecting")
        }
    }

    // ------------------------------------------------------------------
    // Consumer senders (novnc public methods)
    // ------------------------------------------------------------------

    /**
     * novnc sendKey (rfb.js:465). [scancode] is the XT scancode (Beacon passes
     * it directly — no DOM code map); 0 means "no scancode" → plain keysym
     * event. When the server advertised QEMUExtendedKeyEvent AND a scancode is
     * known, the extended wire form is used.
     */
    fun sendKey(keysym: Int, scancode: Int, down: Boolean) {
        if (connState != ConnState.CONNECTED || viewOnly) return
        if (qemuExtKeyEventSupported && scancode != 0) {
            qemuExtendedKeyEvent(keysym, down, scancode)
        } else {
            if (keysym == 0) return
            keyEvent(keysym, if (down) 1 else 0)
        }
    }

    /**
     * novnc _sendMouse (rfb.js:1206) minus the display absX/absY conversion —
     * the consumer passes final wire coordinates. Throws on the illegal
     * 0x8000 mask bit, exactly like novnc.
     */
    fun sendPointerEvent(x: Int, y: Int, mask: Int) {
        if (connState != ConnState.CONNECTED || viewOnly) return
        if (mask and 0x8000 != 0) {
            throw IllegalArgumentException("Illegal mouse button mask (mask: $mask)")
        }
        val extendedMouseButtons = mask and 0x7f80
        if (extendedPointerEventSupported && extendedMouseButtons != 0) {
            extendedPointerEvent(x, y, mask)
        } else {
            pointerEvent(x, y, mask)
        }
    }

    /**
     * novnc clipboardPasteFrom (rfb.js:500). When the server advertised the
     * extended clipboard with text+notify, the text goes through
     * extendedClipboardNotify; otherwise it is encoded ISO-8859-1 per code
     * point (> 0xFF → '?') and sent as a standard ClientCutText.
     */
    fun clipboardPasteFrom(text: String) {
        if (connState != ConnState.CONNECTED || viewOnly) return
        if (clipboardServerCapabilitiesFormats[RfbEncodings.CLIPBOARD_FORMAT_TEXT] == true &&
            clipboardServerCapabilitiesActions[RfbEncodings.CLIPBOARD_ACTION_NOTIFY] == true
        ) {
            clipboardText = text
            extendedClipboardNotify(listOf(RfbEncodings.CLIPBOARD_FORMAT_TEXT))
        } else {
            val data = ByteArray(text.length)
            var i = 0
            for (codePoint in text) {
                var code = codePoint.code
                if (code > 0xff) code = 0x3f // '?'
                data[i++] = code.toByte()
            }
            clientCutText(data, extended = false)
        }
    }

    /**
     * novnc _requestRemoteResize (rfb.js:788) with the consumer supplying the
     * target size (novnc reads it from the display element). Guards:
     * resizeSession, viewOnly, !supportsSetDesktopSize, pendingRemoteResize,
     * same-size. The 100ms rate-limit timer is a UI concern — the consumer
     * re-calls on viewport change.
     */
    fun requestRemoteResize(width: Int, height: Int) {
        if (!resizeSession) return
        if (viewOnly) return
        if (!supportsSetDesktopSize) return
        if (pendingRemoteResize) return
        if (width == fbWidth && height == fbHeight) return
        pendingRemoteResize = true
        setDesktopSize(width, height, screenID, screenFlags)
    }

    /** novnc _xvpOp (rfb.js:3019) — no-op until the server sent XVP_INIT. */
    fun xvpOp(ver: Int, op: Int) {
        if (rfbXvpVer < ver) return
        xvpOpMsg(ver, op)
    }

    // ------------------------------------------------------------------
    // Message loop (novnc _handleMessage / _initMsg / _normalMsg)
    // ------------------------------------------------------------------

    private fun handleMessage() {
        if (!stream.need(1)) return
        when (connState) {
            ConnState.CONNECTED -> {
                // novnc rfb.js:996-1006 — keeps processing even after _fail
                // (the `default` case of _normalMsg returns true on purpose).
                while (true) {
                    if (!normalMsg()) return
                    if (!stream.need(1)) return
                }
            }
            ConnState.CONNECTING -> {
                while (connState == ConnState.CONNECTING) {
                    if (!initMsg()) return
                }
            }
            else -> { /* IDLE / DISCONNECTED: novnc logs only */ }
        }
    }

    /** novnc _initMsg dispatcher (rfb.js:2280-2310). */
    private fun initMsg(): Boolean = when (initState) {
        InitState.PROTOCOL_VERSION -> negotiateProtocolVersion()
        InitState.SECURITY -> negotiateSecurity()
        InitState.AUTHENTICATION -> negotiateAuthentication()
        InitState.SECURITY_RESULT -> handleSecurityResult()
        InitState.SECURITY_REASON -> handleSecurityReason()
        InitState.CLIENT_INIT -> {
            push8(if (shared) 1 else 0) // ClientInitialisation shared flag
            flush()
            initState = InitState.SERVER_INIT
            true
        }
        InitState.SERVER_INIT -> negotiateServerInit()
        InitState.NONE -> fail("Unknown init state (state: ${initState.name})")
    }

    /** novnc _negotiateProtocolVersion (rfb.js:1496-1547). */
    private fun negotiateProtocolVersion(): Boolean {
        if (!stream.need(12)) return false
        val sversion = String(stream.take(12), Charsets.ISO_8859_1).substring(4, 11)
        val isRepeater: Boolean
        when (sversion) {
            "000.000" -> isRepeater = true          // UltraVNC repeater
            "003.003", "003.006" -> { rfbVersion = 33; isRepeater = false }
            "003.007" -> { rfbVersion = 37; isRepeater = false }
            "003.008", "003.889", "004.000", "004.001", "005.000" -> {
                rfbVersion = 38; isRepeater = false
            }
            else -> return fail("Invalid server version $sversion")
        }
        if (isRepeater) {
            var id = "ID:$repeaterID"
            while (id.length < 250) id += "\u0000"
            pushString(id)
            flush()
            return true // stay in ProtocolVersion; the repeater sends the real version next
        }
        if (rfbVersion > rfbMaxVersion) rfbVersion = rfbMaxVersion
        val cversion = "00${rfbVersion / 10}.00${rfbVersion % 10}"
        pushString("RFB $cversion\n")
        flush()
        initState = InitState.SECURITY
        return true
    }

    /** novnc _negotiateSecurity (rfb.js:1565-1614). */
    private fun negotiateSecurity(): Boolean {
        if (rfbVersion >= 37) {
            // Server sends the supported list; client decides (SERVER order wins).
            if (!stream.need(1)) return false
            val numTypes = stream.u8()
            if (!stream.need(numTypes)) { stream.rewind(1); return false }
            if (numTypes == 0) {
                initState = InitState.SECURITY_REASON
                securityContext = "no security types"
                securityStatus = 1
                return true
            }
            val types = stream.take(numTypes)
            authScheme = -1
            for (type in types) {
                val t = type.toInt() and 0xFF
                if (isSupportedSecurityType(t)) { authScheme = t; break }
            }
            if (authScheme == -1) {
                return fail("Unsupported security types (types: ${types.joinToString(",")})")
            }
            push8(authScheme)
            flush()
        } else {
            // Server decides (pre-3.7).
            if (!stream.need(4)) return false
            authScheme = stream.u32()
            if (authScheme == 0) {
                initState = InitState.SECURITY_REASON
                securityContext = "authentication scheme"
                securityStatus = 1
                return true
            }
        }
        initState = InitState.AUTHENTICATION
        return true
    }

    /** novnc _negotiateAuthentication (rfb.js:2072-2113) — None + VNCAuth only. */
    private fun negotiateAuthentication(): Boolean = when (authScheme) {
        RfbEncodings.SECURITY_NONE -> {
            if (rfbVersion >= 38) initState = InitState.SECURITY_RESULT
            else initState = InitState.CLIENT_INIT
            true
        }
        RfbEncodings.SECURITY_VNC_AUTH -> negotiateStdVNCAuth()
        else -> fail("Unsupported auth scheme (scheme: $authScheme)")
    }

    /** novnc _negotiateStdVNCAuth (rfb.js:1775-1792). */
    private fun negotiateStdVNCAuth(): Boolean {
        if (!stream.need(16)) return false
        val pw = password
        if (pw == null) {
            listener.onCredentialsRequired()
            return false // challenge stays buffered for resumeAuthentication
        }
        val challenge = stream.take(16)
        val response = RfbDes.challengeResponse(pw, challenge)
        pushBytes(response)
        flush()
        initState = InitState.SECURITY_RESULT
        return true
    }

    /** novnc _handleSecurityResult (rfb.js:2115-2138). */
    private fun handleSecurityResult(): Boolean {
        if (!stream.need(4)) return false
        val status = stream.u32()
        if (status == 0) {
            initState = InitState.CLIENT_INIT
            return true
        }
        if (rfbVersion >= 38) {
            initState = InitState.SECURITY_REASON
            securityContext = "security result"
            securityStatus = status
            return true
        }
        listener.onSecurityFailure(status, null)
        return fail("Security handshake failed")
    }

    /** novnc _handleSecurityReason (rfb.js:1616-1645). */
    private fun handleSecurityReason(): Boolean {
        if (!stream.need(4)) return false
        val strlen = stream.u32()
        var reason = ""
        if (strlen > 0) {
            if (!stream.need(strlen)) { stream.rewind(4); return false }
            reason = String(stream.take(strlen), Charsets.ISO_8859_1)
        }
        if (reason != "") {
            listener.onSecurityFailure(securityStatus, reason)
            return fail("Security negotiation failed on $securityContext (reason: $reason)")
        }
        listener.onSecurityFailure(securityStatus, null)
        return fail("Security negotiation failed on $securityContext")
    }

    /** novnc _negotiateServerInit (rfb.js:2140-2226). */
    private fun negotiateServerInit(): Boolean {
        if (!stream.need(24)) return false
        val width = stream.u16()
        val height = stream.u16()
        stream.u8()  // bpp
        val depth = stream.u8()
        stream.u8()  // bigEndian
        stream.u8()  // trueColor
        stream.u16(); stream.u16(); stream.u16() // red/green/blue max
        stream.u8(); stream.u8(); stream.u8()    // red/green/blue shift
        stream.skip(3)                           // padding
        val nameLength = stream.u32()
        if (!stream.need(nameLength)) { stream.rewind(24); return false }
        val name = decodeUTF8(stream.take(nameLength), allowLatin1 = true)
        // NB: the TightVNC extended ServerInit header (rfb.js:2170-2192) is
        // UNREACHABLE for Beacon — _rfbTightVNC is only set via Tight auth,
        // which Beacon does not offer.

        setDesktopName(name)
        resize(width, height)

        fbDepth = 24
        if (fbName == "Intel(r) AMT KVM") fbDepth = 8

        pixelFormat(fbDepth, true)
        sendEncodings()
        fbUpdateRequest(false, 0, 0, fbWidth, fbHeight)

        connState = ConnState.CONNECTED
        listener.onConnected()
        return true
    }

    /** novnc _sendEncodings (rfb.js:2228-2270) — preference order. */
    private fun sendEncodings() {
        val encs = mutableListOf<Int>()
        encs.add(RfbEncodings.ENCODING_COPY_RECT)
        if (fbDepth == 24) {
            // encodingH264 skipped — no WebCodecs in Beacon (rfb.js:2235).
            encs.add(RfbEncodings.ENCODING_TIGHT)
            encs.add(RfbEncodings.ENCODING_TIGHT_PNG)
            encs.add(RfbEncodings.ENCODING_ZRLE)
            encs.add(RfbEncodings.ENCODING_JPEG)
            encs.add(RfbEncodings.ENCODING_HEXTILE)
            encs.add(RfbEncodings.ENCODING_RRE)
            encs.add(RfbEncodings.ENCODING_ZLIB)
        }
        encs.add(RfbEncodings.ENCODING_RAW)
        encs.add(RfbEncodings.PSEUDO_QUALITY_LEVEL0 + qualityLevel)
        encs.add(RfbEncodings.PSEUDO_COMPRESS_LEVEL0 + compressionLevel)
        encs.add(RfbEncodings.PSEUDO_DESKTOP_SIZE)
        encs.add(RfbEncodings.PSEUDO_LAST_RECT)
        encs.add(RfbEncodings.PSEUDO_QEMU_EXTENDED_KEY_EVENT)
        encs.add(RfbEncodings.PSEUDO_QEMU_LED_EVENT)
        encs.add(RfbEncodings.PSEUDO_EXTENDED_DESKTOP_SIZE)
        encs.add(RfbEncodings.PSEUDO_XVP)
        encs.add(RfbEncodings.PSEUDO_FENCE)
        encs.add(RfbEncodings.PSEUDO_CONTINUOUS_UPDATES)
        encs.add(RfbEncodings.PSEUDO_DESKTOP_NAME)
        encs.add(RfbEncodings.PSEUDO_EXTENDED_CLIPBOARD)
        encs.add(RfbEncodings.PSEUDO_EXTENDED_MOUSE_BUTTONS)
        if (fbDepth == 24) {
            encs.add(RfbEncodings.PSEUDO_VMWARE_CURSOR)
            encs.add(RfbEncodings.PSEUDO_CURSOR)
        }
        clientEncodings(encs)
    }

    // ------------------------------------------------------------------
    // Normal messages (novnc _normalMsg, rfb.js:2559-2615)
    // ------------------------------------------------------------------

    private fun normalMsg(): Boolean {
        val msgType: Int
        if (fbuRects > 0) {
            msgType = 0 // mid-FBU resume: force FBU without consuming (rfb.js:2561)
        } else {
            msgType = stream.u8()
        }
        return when (msgType) {
            0 -> { // FramebufferUpdate
                val ret = framebufferUpdate()
                if (ret && !enabledContinuousUpdates) {
                    fbUpdateRequest(true, 0, 0, fbWidth, fbHeight)
                }
                ret
            }
            1 -> fail("Unexpected SetColorMapEntries message") // _handleSetColourMapMsg
            2 -> { listener.onBell(); true }
            3 -> handleServerCutText()
            150 -> { // EndOfContinuousUpdates
                val first = !supportsContinuousUpdates
                supportsContinuousUpdates = true
                enabledContinuousUpdates = false
                if (first) {
                    enabledContinuousUpdates = true
                    updateContinuousUpdates()
                }
                true
            }
            248 -> handleServerFenceMsg()
            250 -> handleXvpMsg()
            else -> {
                fail("Unexpected server message (type $msgType)")
                true // novnc quirk (rfb.js:2613): fail but keep the loop running
            }
        }
    }

    /** novnc _framebufferUpdate (rfb.js:2617-2664). */
    private fun framebufferUpdate(): Boolean {
        if (fbuRects == 0) {
            if (!stream.need(3)) { stream.rewind(1); return false } // goback msgType
            stream.skip(1) // padding
            fbuRects = stream.u16()
        }
        while (fbuRects > 0) {
            if (fbuEncoding == null) {
                if (!stream.need(12)) return false // rect header; fbuRects>0 forces resume
                fbuX = stream.u16()
                fbuY = stream.u16()
                fbuWidth = stream.u16()
                fbuHeight = stream.u16()
                fbuEncoding = stream.u32() // encodings are SIGNED
            }
            if (!handleRect()) return false
            fbuRects--
            fbuEncoding = null
        }
        return true
    }

    /** novnc _handleRect (rfb.js:2666-2702). */
    private fun handleRect(): Boolean {
        return when (fbuEncoding) {
            RfbEncodings.PSEUDO_LAST_RECT -> { fbuRects = 1; true }
            RfbEncodings.PSEUDO_VMWARE_CURSOR -> handleVMwareCursor()
            RfbEncodings.PSEUDO_CURSOR -> handleCursor()
            RfbEncodings.PSEUDO_QEMU_EXTENDED_KEY_EVENT -> {
                qemuExtKeyEventSupported = true; true
            }
            RfbEncodings.PSEUDO_DESKTOP_NAME -> handleDesktopName()
            RfbEncodings.PSEUDO_DESKTOP_SIZE -> { resize(fbuWidth, fbuHeight); true }
            RfbEncodings.PSEUDO_EXTENDED_DESKTOP_SIZE -> handleExtendedDesktopSize()
            RfbEncodings.PSEUDO_EXTENDED_MOUSE_BUTTONS -> {
                extendedPointerEventSupported = true; true
            }
            RfbEncodings.PSEUDO_QEMU_LED_EVENT -> handleLedEvent()
            else -> handleDataRect()
        }
    }

    /** novnc _handleDataRect (rfb.js:2976-2993). */
    private fun handleDataRect(): Boolean {
        val encoding = fbuEncoding ?: return false
        val decoder = decoders[encoding]
            ?: return fail("Unsupported encoding (encoding: $encoding)")
        return try {
            decoder.decodeRect(fbuX, fbuY, fbuWidth, fbuHeight, stream, display, fbDepth)
        } catch (e: Exception) {
            fail("Error decoding rect: ${e.message}")
        }
    }

    /** novnc _handleVMwareCursor (rfb.js:2704-2818). */
    private fun handleVMwareCursor(): Boolean {
        val hotx = fbuX
        val hoty = fbuY
        val w = fbuWidth
        val h = fbuHeight
        if (!stream.need(1)) return false
        val cursorType = stream.u8()
        stream.u8() // padding
        val rgba: ByteArray
        if (cursorType == 0) {
            // Classic cursor: andMask + xorMask per pixel.
            val pixelMask = 0xffffff00.toInt()
            if (!stream.need(w * h * 4 * 2)) { stream.rewind(2); return false }
            val andMask = IntArray(w * h) { stream.u32() }
            val xorMask = IntArray(w * h) { stream.u32() }
            rgba = ByteArray(w * h * 4)
            for (pixel in 0 until w * h) {
                val and = andMask[pixel]
                val xor = xorMask[pixel]
                val o = pixel * 4
                if (and == 0) {
                    // Fully opaque pixel.
                    rgba[o] = ((xor shr 8) and 0xff).toByte()   // r
                    rgba[o + 1] = ((xor shr 16) and 0xff).toByte() // g
                    rgba[o + 2] = ((xor shr 24) and 0xff).toByte() // b
                    rgba[o + 3] = 0xff.toByte()                 // a = 0xff
                } else if (and and pixelMask == pixelMask) {
                    // Only screen value matters, no mouse colouring.
                    when {
                        xor == 0 -> { /* transparent */ }
                        else -> {
                            rgba[o] = 0; rgba[o + 1] = 0; rgba[o + 2] = 0
                            rgba[o + 3] = 0xff.toByte() // opaque black
                        }
                    }
                } else {
                    rgba[o] = 0; rgba[o + 1] = 0; rgba[o + 2] = 0
                    rgba[o + 3] = 0xff.toByte() // opaque black
                }
            }
        } else if (cursorType == 1) {
            // Alpha cursor.
            if (!stream.need(w * h * 4)) { stream.rewind(2); return false }
            rgba = ByteArray(w * h * 4)
            for (pixel in 0 until w * h) {
                val data = stream.u32()
                val o = pixel * 4
                rgba[o] = ((data shr 24) and 0xff).toByte()   // r
                rgba[o + 1] = ((data shr 16) and 0xff).toByte() // g
                rgba[o + 2] = ((data shr 8) and 0xff).toByte()  // b
                rgba[o + 3] = (data and 0xff).toByte()          // a
            }
        } else {
            return false // unsupported cursor type — novnc Log.Warn + return false
        }
        display.updateCursor(rgba, hotx, hoty, w, h)
        return true
    }

    /** novnc _handleCursor (rfb.js:2820-2855) — pseudo-encoding Cursor. */
    private fun handleCursor(): Boolean {
        val hotx = fbuX
        val hoty = fbuY
        val w = fbuWidth
        val h = fbuHeight
        val pixelsLength = w * h * 4
        val maskLength = ((w + 7) / 8) * h
        val bytes = pixelsLength + maskLength
        if (!stream.need(bytes)) return false
        val pixels = stream.take(pixelsLength)
        val mask = stream.take(maskLength)
        val rgba = ByteArray(w * h * 4)
        var pixIdx = 0
        for (y in 0 until h) {
            for (x in 0 until w) {
                val maskIdx = y * ((w + 7) / 8) + (x / 8)
                val alpha = if ((mask[maskIdx].toInt() and 0xFF shl (x % 8)) and 0x80 != 0) 255 else 0
                rgba[pixIdx] = pixels[pixIdx + 2]       // r (BGRX wire)
                rgba[pixIdx + 1] = pixels[pixIdx + 1]   // g
                rgba[pixIdx + 2] = pixels[pixIdx]       // b
                rgba[pixIdx + 3] = alpha.toByte()
                pixIdx += 4
            }
        }
        display.updateCursor(rgba, hotx, hoty, w, h)
        return true
    }

    /** novnc _handleDesktopName (rfb.js:2857-2874). */
    private fun handleDesktopName(): Boolean {
        if (!stream.need(4)) return false
        val length = stream.u32()
        if (!stream.need(length)) { stream.rewind(4); return false }
        val name = decodeUTF8(stream.take(length), allowLatin1 = true)
        setDesktopName(name)
        return true
    }

    /** novnc _handleLedEvent (rfb.js:2876-2889). */
    private fun handleLedEvent(): Boolean {
        if (!stream.need(1)) return false
        val data = stream.u8()
        // ScrollLock (data & 1) not needed by Beacon.
        return true // remoteCapsLock/remoteNumLock are UI-sync concerns
    }

    /** novnc _handleExtendedDesktopSize (rfb.js:2891-2974). */
    private fun handleExtendedDesktopSize(): Boolean {
        if (!stream.need(4)) return false
        val numberOfScreens = stream.peekByteAt(0)
        val bytes = 4 + (numberOfScreens * 16)
        if (!stream.need(bytes)) return false
        val firstUpdate = !supportsSetDesktopSize
        supportsSetDesktopSize = true
        stream.skip(1) // number-of-screens
        stream.skip(3) // padding
        for (i in 0 until numberOfScreens) {
            if (i == 0) {
                screenID = stream.u32()
                stream.skip(2) // x-position
                stream.skip(2) // y-position
                stream.skip(2) // width
                stream.skip(2) // height
                screenFlags = stream.u32()
            } else {
                stream.skip(16)
            }
        }
        // x-position indicates the reason: 0 = server resized, 1 = this client
        // requested, 2 = another client requested.
        if (fbuX == 1) pendingRemoteResize = false
        if (fbuX == 1 && fbuY != 0) {
            // Resize error (y = 1 prohibited / 2 out of resources / 3 invalid
            // layout) — novnc Log.Warn only; the consumer keeps the old size.
        } else {
            resize(fbuWidth, fbuHeight)
        }
        // novnc auto-requests a resize to the client viewport here (rfb.js:2963,
        // :2967); Beacon's consumer calls requestRemoteResize() instead.
        return true
    }

    /** novnc _handleServerCutText (rfb.js:2326-2492) — standard + extended. */
    private fun handleServerCutText(): Boolean {
        if (!stream.need(7)) { stream.rewind(1); return false } // goback msgType
        stream.skip(3) // padding
        val length = stream.i32()
        if (!stream.need(abs(length))) { stream.rewind(8); return false }
        if (length >= 0) {
            // Standard message.
            val text = String(stream.take(length), Charsets.ISO_8859_1)
            if (viewOnly) return true
            listener.onClipboard(text)
        } else {
            // Extended message.
            val extLength = abs(length)
            val flags = stream.u32()
            val formats = flags and 0x0000FFFF
            val actions = flags and 0xFF000000.toInt()
            val isCaps = actions and RfbEncodings.CLIPBOARD_ACTION_CAPS != 0
            when {
                isCaps -> {
                    clipboardServerCapabilitiesFormats.clear()
                    clipboardServerCapabilitiesActions.clear()
                    for (i in 0..15) {
                        val index = 1 shl i
                        if (formats and index != 0) {
                            clipboardServerCapabilitiesFormats[index] = true
                            stream.u32() // format size — ignored (no unsolicited clipboard)
                        }
                    }
                    for (i in 24..31) {
                        val index = 1 shl i
                        clipboardServerCapabilitiesActions[index] = actions and index != 0
                    }
                    val clientActions = listOf(
                        RfbEncodings.CLIPBOARD_ACTION_CAPS,
                        RfbEncodings.CLIPBOARD_ACTION_REQUEST,
                        RfbEncodings.CLIPBOARD_ACTION_PEEK,
                        RfbEncodings.CLIPBOARD_ACTION_NOTIFY,
                        RfbEncodings.CLIPBOARD_ACTION_PROVIDE,
                    )
                    extendedClipboardCaps(clientActions, mapOf(RfbEncodings.CLIPBOARD_FORMAT_TEXT to 0))
                }
                actions == RfbEncodings.CLIPBOARD_ACTION_REQUEST -> {
                    if (viewOnly) return true
                    if (clipboardText != null &&
                        clipboardServerCapabilitiesActions[RfbEncodings.CLIPBOARD_ACTION_PROVIDE] == true
                    ) {
                        if (formats and RfbEncodings.CLIPBOARD_FORMAT_TEXT != 0) {
                            extendedClipboardProvide(
                                listOf(RfbEncodings.CLIPBOARD_FORMAT_TEXT),
                                listOf(clipboardText!!),
                            )
                        }
                    }
                }
                actions == RfbEncodings.CLIPBOARD_ACTION_PEEK -> {
                    if (viewOnly) return true
                    if (clipboardServerCapabilitiesActions[RfbEncodings.CLIPBOARD_ACTION_NOTIFY] == true) {
                        val text = clipboardText
                        extendedClipboardNotify(
                            if (text != null) listOf(RfbEncodings.CLIPBOARD_FORMAT_TEXT) else emptyList(),
                        )
                    }
                }
                actions == RfbEncodings.CLIPBOARD_ACTION_NOTIFY -> {
                    if (viewOnly) return true
                    if (clipboardServerCapabilitiesActions[RfbEncodings.CLIPBOARD_ACTION_REQUEST] == true) {
                        if (formats and RfbEncodings.CLIPBOARD_FORMAT_TEXT != 0) {
                            extendedClipboardRequest(listOf(RfbEncodings.CLIPBOARD_FORMAT_TEXT))
                        }
                    }
                }
                actions == RfbEncodings.CLIPBOARD_ACTION_PROVIDE -> {
                    if (viewOnly) return true
                    if (formats and RfbEncodings.CLIPBOARD_FORMAT_TEXT == 0) return true
                    clipboardText = null // ignore what we had client-side
                    val zlibStream = stream.take(extLength - 4)
                    val inflator = RfbInflater()
                    inflator.setInput(zlibStream)
                    var textData: ByteArray? = null
                    for (i in 0..15) {
                        val format = 1 shl i
                        if (formats and format != 0) {
                            val sizeArray = inflator.inflate(4)
                            val size = (sizeArray[0].toInt() and 0xFF shl 24) or
                                    (sizeArray[1].toInt() and 0xFF shl 16) or
                                    (sizeArray[2].toInt() and 0xFF shl 8) or
                                    (sizeArray[3].toInt() and 0xFF)
                            val chunk = inflator.inflate(size)
                            if (format == RfbEncodings.CLIPBOARD_FORMAT_TEXT) textData = chunk
                        }
                    }
                    inflator.setInput(null)
                    if (textData != null) {
                        var text = decodeUTF8(textData, allowLatin1 = true)
                        if (text.isNotEmpty() && text[text.length - 1] == '\u0000') {
                            text = text.substring(0, text.length - 1)
                        }
                        text = text.replace("\r\n", "\n")
                        listener.onClipboard(text)
                    }
                }
                else -> return fail("Unexpected action in extended clipboard message: $actions")
            }
        }
        return true
    }

    /** novnc _handleServerFenceMsg (rfb.js:2494-2534). */
    private fun handleServerFenceMsg(): Boolean {
        if (!stream.need(8)) { stream.rewind(1); return false } // goback msgType
        stream.skip(3) // padding
        val flags = stream.u32()
        val length = stream.u8()
        if (!stream.need(length)) { stream.rewind(9); return false } // goback msgType+hdr
        val payload = if (length > 64) {
            // novnc clamps bad payload lengths to 64 (rfb.js:2502-2505).
            String(stream.take(64), Charsets.ISO_8859_1)
        } else {
            String(stream.take(length), Charsets.ISO_8859_1)
        }
        supportsFence = true
        if (flags and (1 shl 31) == 0) {
            return fail("Unexpected fence response")
        }
        // Filter out unsupported flags (syncNext, bit 2, is FIXME in novnc too).
        val filtered = flags and ((1 shl 0) or (1 shl 1))
        clientFence(filtered, payload)
        return true
    }

    /** novnc _handleXvpMsg (rfb.js:2536-2557). */
    private fun handleXvpMsg(): Boolean {
        if (!stream.need(3)) { stream.rewind(1); return false } // goback msgType
        stream.skip(1) // padding
        val xvpVer = stream.u8()
        val xvpMsg = stream.u8()
        when (xvpMsg) {
            0 -> { /* XVP_FAIL — novnc Log.Error only, does NOT fail */ }
            1 -> {
                rfbXvpVer = xvpVer
                // novnc _setCapability("power", true) — Beacon reads rfbXvpVer.
            }
            else -> return fail("Illegal server XVP message (msg: $xvpMsg)")
        }
        return true
    }

    // ------------------------------------------------------------------
    // State helpers
    // ------------------------------------------------------------------

    /** novnc _fail (rfb.js:955-977) — returns false; Beacon skips 'disconnecting'. */
    private fun fail(reason: String): Boolean {
        listener.onFailure(reason)
        connState = ConnState.DISCONNECTED
        return false
    }

    private fun setDesktopName(name: String) {
        fbName = name
        display.desktopName(name)
    }

    /** novnc _resize (rfb.js:3003-3017) minus clip/scale/expected-size UI bits. */
    private fun resize(width: Int, height: Int) {
        fbWidth = width
        fbHeight = height
        display.resize(width, height)
        updateContinuousUpdates()
    }

    /** novnc _updateContinuousUpdates (rfb.js:2995-3000). */
    private fun updateContinuousUpdates() {
        if (!enabledContinuousUpdates) return
        enableContinuousUpdates(true, 0, 0, fbWidth, fbHeight)
    }

    /** novnc _isSupportedSecurityType (rfb.js:1549-1563) — Beacon: None + VNCAuth. */
    private fun isSupportedSecurityType(type: Int): Boolean =
        type == RfbEncodings.SECURITY_NONE || type == RfbEncodings.SECURITY_VNC_AUTH

    /** novnc decodeUTF8 (util.js) — UTF-8 with Latin1 fallback on malformed input. */
    private fun decodeUTF8(bytes: ByteArray, allowLatin1: Boolean): String {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (e: CharacterCodingException) {
            if (allowLatin1) String(bytes, Charsets.ISO_8859_1) else throw e
        }
    }

    // ------------------------------------------------------------------
    // Send buffer (novnc sock.js sQpush* + flush)
    // ------------------------------------------------------------------

    private fun push8(v: Int) { out.write(v and 0xFF) }

    private fun push16(v: Int) {
        out.write((v shr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun push32(v: Int) {
        out.write((v shr 24) and 0xFF)
        out.write((v shr 16) and 0xFF)
        out.write((v shr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun pushBytes(bytes: ByteArray) { out.write(bytes) }

    /** novnc sQpushString — Latin1 (each char code & 0xFF). */
    private fun pushString(s: String) { out.write(s.toByteArray(Charsets.ISO_8859_1)) }

    private fun flush() {
        if (out.size() > 0) {
            send(out.toByteArray())
            out.reset()
        }
    }

    // ------------------------------------------------------------------
    // Wire senders (novnc RFB.messages, rfb.js:3076-3391)
    // ------------------------------------------------------------------

    private fun pixelFormat(depth: Int, trueColor: Boolean) {
        val bpp = if (depth > 16) 32 else if (depth > 8) 16 else 8
        val bits = depth / 3 // Math.floor(depth/3)
        push8(0) // msg-type
        push8(0); push8(0); push8(0) // padding
        push8(bpp)
        push8(depth)
        push8(0) // little-endian
        push8(if (trueColor) 1 else 0)
        push16((1 shl bits) - 1) // red-max
        push16((1 shl bits) - 1) // green-max
        push16((1 shl bits) - 1) // blue-max
        push8(bits * 0) // red-shift
        push8(bits * 1) // green-shift
        push8(bits * 2) // blue-shift
        push8(0); push8(0); push8(0) // padding
        flush()
    }

    private fun clientEncodings(encodings: List<Int>) {
        push8(2) // msg-type
        push8(0) // padding
        push16(encodings.size)
        for (e in encodings) push32(e)
        flush()
    }

    private fun fbUpdateRequest(incremental: Boolean, x: Int, y: Int, w: Int, h: Int) {
        push8(3) // msg-type
        push8(if (incremental) 1 else 0)
        push16(x)
        push16(y)
        push16(w)
        push16(h)
        flush()
    }

    private fun keyEvent(keysym: Int, down: Int) {
        push8(4) // msg-type
        push8(down)
        push16(0) // padding
        push32(keysym)
        flush()
    }

    private fun qemuExtendedKeyEvent(keysym: Int, down: Boolean, keycode: Int) {
        val upperByte = keycode shr 8
        val lowerByte = keycode and 0x00ff
        val rfbKeycode = if (upperByte == 0xe0 && lowerByte < 0x7f) lowerByte or 0x80 else keycode
        push8(255) // msg-type
        push8(0)   // sub msg-type
        push16(if (down) 1 else 0)
        push32(keysym)
        push32(rfbKeycode)
        flush()
    }

    private fun pointerEvent(x: Int, y: Int, mask: Int) {
        push8(5) // msg-type
        push8(mask and 0x7f) // marker bit must be 0
        push16(x)
        push16(y)
        flush()
    }

    private fun extendedPointerEvent(x: Int, y: Int, mask: Int) {
        push8(5) // msg-type
        val higherBits = (mask shr 7) and 0xff
        if (higherBits and 0xfc != 0) {
            throw IllegalArgumentException("Invalid mouse button mask: $mask")
        }
        val lowerBits = (mask and 0x7f) or 0x80 // marker bit = 1
        push8(lowerBits)
        push16(x)
        push16(y)
        push8(higherBits)
        flush()
    }

    private fun clientCutText(data: ByteArray, extended: Boolean) {
        push8(6) // msg-type
        push8(0); push8(0); push8(0) // padding
        val length = if (extended) -data.size else data.size // toUnsigned32bit
        push32(length)
        pushBytes(data)
        flush()
    }

    /** novnc _buildExtendedClipboardFlags (rfb.js:3149-3168). */
    private fun buildExtendedClipboardFlags(actions: List<Int>, formats: List<Int>): ByteArray {
        var actionFlag = 0
        for (a in actions) actionFlag = actionFlag or a
        var formatFlag = 0
        for (f in formats) formatFlag = formatFlag or f
        return byteArrayOf(
            ((actionFlag shr 24) and 0xff).toByte(), // Actions
            0, 0,                                    // Reserved
            (formatFlag and 0xff).toByte(),          // Formats (low byte)
        )
    }

    private fun extendedClipboardProvide(formats: List<Int>, inData: List<String>) {
        // Deflate the data and their sizes (novnc rfb.js:3170-3206).
        val dataToDeflate = ByteArrayOutputStream()
        for (i in formats.indices) {
            val format = formats[i]
            require(format == RfbEncodings.CLIPBOARD_FORMAT_TEXT) {
                "Unsupported extended clipboard format for Provide message."
            }
            // Lone \r or \n → \r\n per rfbproto.
            val normalized = inData[i].replace(Regex("\r\n|\r|\n"), "\r\n")
            val text = (normalized + "\u0000").toByteArray(Charsets.UTF_8)
            push32Into(dataToDeflate, text.size)
            dataToDeflate.write(text)
        }
        val deflatedData = RfbZlib.deflate(dataToDeflate.toByteArray())
        val data = ByteArrayOutputStream()
        data.write(buildExtendedClipboardFlags(listOf(RfbEncodings.CLIPBOARD_ACTION_PROVIDE), formats))
        data.write(deflatedData)
        clientCutText(data.toByteArray(), extended = true)
    }

    private fun extendedClipboardNotify(formats: List<Int>) {
        clientCutText(buildExtendedClipboardFlags(listOf(RfbEncodings.CLIPBOARD_ACTION_NOTIFY), formats), true)
    }

    private fun extendedClipboardRequest(formats: List<Int>) {
        clientCutText(buildExtendedClipboardFlags(listOf(RfbEncodings.CLIPBOARD_ACTION_REQUEST), formats), true)
    }

    private fun extendedClipboardCaps(actions: List<Int>, formats: Map<Int, Int>) {
        val formatKeys = formats.keys.sorted()
        val data = ByteArrayOutputStream()
        data.write(buildExtendedClipboardFlags(actions, emptyList()))
        var formatFlag = 0
        for (key in formatKeys) {
            push32Into(data, formats[key]!!)
            formatFlag = formatFlag or (1 shl key) // update our format flags
        }
        // Patch the format byte (data[3]) now that all keys are known.
        val arr = data.toByteArray()
        arr[3] = (formatFlag and 0xff).toByte()
        clientCutText(arr, extended = true)
    }

    private fun push32Into(out: ByteArrayOutputStream, v: Int) {
        out.write((v shr 24) and 0xFF)
        out.write((v shr 16) and 0xFF)
        out.write((v shr 8) and 0xFF)
        out.write(v and 0xFF)
    }

    private fun setDesktopSize(width: Int, height: Int, id: Int, flags: Int) {
        push8(251) // msg-type
        push8(0)   // padding
        push16(width)
        push16(height)
        push8(1) // number-of-screens
        push8(0) // padding
        push32(id)
        push16(0) // x-position
        push16(0) // y-position
        push16(width)
        push16(height)
        push32(flags)
        flush()
    }

    private fun clientFence(flags: Int, payload: String) {
        push8(248) // msg-type
        push8(0); push8(0); push8(0) // padding
        push32(flags)
        push8(payload.toByteArray(Charsets.ISO_8859_1).size)
        pushString(payload)
        flush()
    }

    private fun enableContinuousUpdates(enable: Boolean, x: Int, y: Int, w: Int, h: Int) {
        push8(150) // msg-type
        push8(if (enable) 1 else 0)
        push16(x)
        push16(y)
        push16(w)
        push16(h)
        flush()
    }

    private fun xvpOpMsg(ver: Int, op: Int) {
        push8(250) // msg-type
        push8(0)   // padding
        push8(ver)
        push8(op)
        flush()
    }
}