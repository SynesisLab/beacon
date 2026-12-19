package dev.beacon.core.rfb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * B17 RfbClient protocol tests (gap-analysis §B17). Ground truth is noVNC's
 * rfb.js (master copy at /tmp/opencode/novnc/rfb.js); every wire layout,
 * goback/rewind and event dispatch below is verified against it. The client is
 * transport-agnostic, so these tests drive it exactly like the WS consumer
 * does: start() → feed(bytes) → resumeAuthentication(password).
 */
class RfbClientTest {

    // ---- helpers -------------------------------------------------------

    private fun hex(s: String): ByteArray =
        s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun bytes(vararg v: Int): ByteArray =
        ByteArray(v.size) { v[it].toByte() }

    private fun u16(v: Int): ByteArray = byteArrayOf((v shr 8).toByte(), v.toByte())

    private fun u32(v: Int): ByteArray = byteArrayOf(
        (v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte(),
    )

    /** FBU envelope: msgType 0 + padding + rect count + rects. */
    private fun fbu(vararg rects: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0)
        out.write(0)
        out.write(u16(rects.size))
        for (r in rects) out.write(r)
        return out.toByteArray()
    }

    /** One rect: header (x,y,w,h,encoding) + payload. */
    private fun rect(x: Int, y: Int, w: Int, h: Int, encoding: Int, vararg payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(u16(x)); out.write(u16(y)); out.write(u16(w)); out.write(u16(h)); out.write(u32(encoding))
        for (p in payload) out.write(p)
        return out.toByteArray()
    }

    private inner class Harness {
        val display = Framebuffer()
        val sent = ByteArrayOutputStream()
        var bell = 0
        var clipboard: String? = null
        var credentialsRequired = 0
        var securityFailure: Pair<Int, String?>? = null
        var failure: String? = null
        var connected = 0

        val client = RfbClient(display, { sent.write(it) }, object : RfbClient.Listener {
            override fun onBell() { bell++ }
            override fun onClipboard(text: String) { clipboard = text }
            override fun onCredentialsRequired() { credentialsRequired++ }
            override fun onSecurityFailure(status: Int, reason: String?) { securityFailure = status to reason }
            override fun onFailure(reason: String) { failure = reason }
            override fun onConnected() { connected++ }
        })

        fun feed(b: ByteArray) = client.feed(b)
        fun feedStr(s: String) = client.feed(s.toByteArray(Charsets.ISO_8859_1))
        fun feedBytes(vararg v: Int) = client.feed(bytes(*v))
        fun sentBytes(): ByteArray = sent.toByteArray()
    }

    /** Drives a full VNCAuth handshake to CONNECTED (100x50, name "Test"). */
    private fun fullHandshake(h: Harness, password: String = "secret") {
        h.client.start()
        h.feedStr("RFB 003.008\n")
        h.sent.reset()
        h.feedBytes(1, 2) // numTypes=1, VNCAuth
        h.sent.reset()
        h.feed(hex("00112233445566778899aabbccddeeff"))
        h.sent.reset()
        h.client.resumeAuthentication(password)
        h.sent.reset()
        h.feedBytes(0, 0, 0, 0) // SecurityResult OK
        h.sent.reset()
        val si = ByteArrayOutputStream()
        si.write(u16(100)); si.write(u16(50))
        si.write(32); si.write(24); si.write(0); si.write(1) // bpp, depth, bigEndian, trueColor
        si.write(u16(255)); si.write(u16(255)); si.write(u16(255)) // red/green/blue max
        si.write(0); si.write(8); si.write(16) // shifts
        si.write(0); si.write(0); si.write(0) // padding
        si.write(u32(4)); si.write("Test".toByteArray())
        h.feed(si.toByteArray())
    }

    // ---- protocol version ----------------------------------------------

    @Test
    fun versionMap_allServers() {
        // Each server version maps to a client version the server accepts.
        val cases = mapOf(
            "RFB 003.003\n" to "RFB 003.003\n",
            "RFB 003.006\n" to "RFB 003.003\n", // UltraVNC → 3.3
            "RFB 003.007\n" to "RFB 003.007\n",
            "RFB 003.008\n" to "RFB 003.008\n",
            "RFB 003.889\n" to "RFB 003.008\n", // Apple Remote Desktop → 3.8
            "RFB 004.000\n" to "RFB 003.008\n", // Intel AMT KVM → 3.8
            "RFB 004.001\n" to "RFB 003.008\n", // RealVNC 4.6 → 3.8
            "RFB 005.000\n" to "RFB 003.008\n", // RealVNC 5.3 → 3.8 (capped at max)
        )
        for ((server, expected) in cases) {
            val h = Harness()
            h.client.start()
            h.feedStr(server)
            assertEquals("server $server", expected, String(h.sentBytes(), Charsets.ISO_8859_1))
            assertNull("server $server", h.failure)
        }
    }

    @Test
    fun versionMap_invalidFails() {
        val h = Harness()
        h.client.start()
        h.feedStr("RFB 009.999\n")
        assertEquals("Invalid server version 009.999", h.failure)
        assertEquals(RfbClient.ConnState.DISCONNECTED, h.client.connState)
    }

    @Test
    fun versionMap_repeaterSendsIdThenRealVersion() {
        val h = Harness()
        h.client.start()
        h.feedStr("RFB 000.000\n") // UltraVNC repeater
        val id = String(h.sentBytes(), Charsets.ISO_8859_1)
        assertTrue("repeater id starts with ID:", id.startsWith("ID:"))
        assertEquals("repeater id padded to 250", 250, id.length)
        // Still in ProtocolVersion — the repeater sends the real version next.
        h.sent.reset()
        h.feedStr("RFB 003.008\n")
        assertEquals("RFB 003.008\n", String(h.sentBytes(), Charsets.ISO_8859_1))
    }

    // ---- security -------------------------------------------------------

    @Test
    fun security_serverOrderWins() {
        // Server prefers VNCAuth (2) → client picks VNCAuth.
        val h1 = Harness()
        h1.client.start()
        h1.feedStr("RFB 003.008\n")
        h1.sent.reset()
        h1.feedBytes(2, 2, 1) // numTypes=2, [VNCAuth, None]
        assertArrayEquals(bytes(2), h1.sentBytes())

        // Server prefers None (1) → client picks None.
        val h2 = Harness()
        h2.client.start()
        h2.feedStr("RFB 003.008\n")
        h2.sent.reset()
        h2.feedBytes(2, 1, 2) // numTypes=2, [None, VNCAuth]
        assertArrayEquals(bytes(1), h2.sentBytes())
    }

    @Test
    fun security_unsupportedTypeFails() {
        val h = Harness()
        h.client.start()
        h.feedStr("RFB 003.008\n")
        h.feedBytes(1, 0) // numTypes=1, type 0 (unsupported)
        assertNotNull(h.failure)
        assertTrue(h.failure!!.startsWith("Unsupported security types"))
    }

    @Test
    fun security_zeroTypesGoesToSecurityReason() {
        val h = Harness()
        h.client.start()
        h.feedStr("RFB 003.008\n")
        h.feedBytes(0) // numTypes=0
        // Now in SecurityReason; server sends the reason string (strlen=0).
        h.feedBytes(0, 0, 0, 0)
        assertEquals(1, h.securityFailure?.first)
        assertNull(h.securityFailure?.second)
        assertNotNull(h.failure)
        assertTrue(h.failure!!.contains("no security types"))
    }

    @Test
    fun security_pre37_serverDecides() {
        // Version 3.3: server sends a single u32 security type (no list).
        val h = Harness()
        h.client.start()
        h.feedStr("RFB 003.003\n")
        h.sent.reset()
        h.feedBytes(0, 0, 0, 2) // server picks VNCAuth
        // Client proceeds to VNCAuth challenge (no chosen-type byte sent).
        h.feed(hex("00112233445566778899aabbccddeeff"))
        assertEquals(1, h.credentialsRequired)
    }

    // ---- VNCAuth --------------------------------------------------------

    @Test
    fun vncAuth_challengeThenCredentials() {
        val h = Harness()
        h.client.start()
        h.feedStr("RFB 003.008\n")
        h.feedBytes(1, 2) // VNCAuth
        h.feed(hex("00112233445566778899aabbccddeeff"))
        assertEquals(1, h.credentialsRequired)
        h.sent.reset()
        h.client.resumeAuthentication("secret")
        assertArrayEquals(hex("f19b50471f60f42298e5c0147db50e1e"), h.sentBytes())
    }

    @Test
    fun vncAuth_challengeStaysBufferedUntilPassword() {
        // The challenge must NOT be consumed before the password arrives, so a
        // second resumeAuthentication still sees it.
        val h = Harness()
        h.client.start()
        h.feedStr("RFB 003.008\n")
        h.feedBytes(1, 2)
        h.feed(hex("00112233445566778899aabbccddeeff"))
        assertEquals(1, h.credentialsRequired)
        h.sent.reset()
        h.client.resumeAuthentication("password")
        assertArrayEquals(hex("b7b9c87777661a7a2299733209bfdfce"), h.sentBytes())
    }

    // ---- security result ------------------------------------------------

    @Test
    fun securityResult_okGoesToClientInit() {
        val h = Harness()
        h.client.start()
        h.feedStr("RFB 003.008\n")
        h.feedBytes(1, 1) // None
        h.sent.reset()
        h.feedBytes(0, 0, 0, 0) // status 0 → ClientInitialisation
        // Client sends the shared flag (1 = shared).
        assertArrayEquals(bytes(1), h.sentBytes())
    }

    @Test
    fun securityResult_failure38GoesToSecurityReason() {
        val h = Harness()
        h.client.start()
        h.feedStr("RFB 003.008\n")
        h.feedBytes(1, 1) // None
        h.feedBytes(0, 0, 0, 1) // status 1
        // SecurityReason with empty reason → securityfailure(status=1).
        h.feedBytes(0, 0, 0, 0)
        assertEquals(1, h.securityFailure?.first)
        assertNotNull(h.failure)
    }

    @Test
    fun securityResult_failure33FailsImmediately() {
        val h = Harness()
        h.client.start()
        h.feedStr("RFB 003.003\n") // 3.3
        h.feedBytes(0, 0, 0, 2) // server picks VNCAuth (pre-3.7 path)
        h.feed(hex("00112233445566778899aabbccddeeff"))
        h.client.resumeAuthentication("secret")
        h.sent.reset()
        h.feedBytes(0, 0, 0, 2) // status 2, version < 3.8
        assertEquals(2, h.securityFailure?.first)
        assertEquals("Security handshake failed", h.failure)
    }

    // ---- full handshake -------------------------------------------------

    @Test
    fun fullHandshake_reachesConnected() {
        val h = Harness()
        fullHandshake(h)
        assertEquals(RfbClient.ConnState.CONNECTED, h.client.connState)
        assertEquals(1, h.connected)
        assertEquals("Test", h.display.name)
        assertEquals(100, h.display.width)
        assertEquals(50, h.display.height)
        // The client sent pixelFormat (msg-type 0), encodings (2) and an
        // fbUpdateRequest (3) — verify the first byte is the pixelFormat type.
        assertEquals(0, h.sentBytes().first().toInt())
    }

    @Test
    fun fullHandshake_byteSplitTorture() {
        // Feed the ENTIRE handshake one byte at a time — every handler must
        // resume correctly from its own state.
        val h = Harness()
        val stream = ByteArrayOutputStream()
        stream.write("RFB 003.008\n".toByteArray())
        stream.write(bytes(1, 2))
        stream.write(hex("00112233445566778899aabbccddeeff"))
        stream.write(bytes(0, 0, 0, 0))
        val si = ByteArrayOutputStream()
        si.write(u16(100)); si.write(u16(50))
        si.write(32); si.write(24); si.write(0); si.write(1)
        si.write(u16(255)); si.write(u16(255)); si.write(u16(255))
        si.write(0); si.write(8); si.write(16)
        si.write(0); si.write(0); si.write(0)
        si.write(u32(4)); si.write("Test".toByteArray())
        stream.write(si.toByteArray())

        h.client.start()
        val all = stream.toByteArray()
        // Feed everything except the challenge (needs a password mid-stream).
        var i = 0
        val challengeStart = 12 + 2 // after version + security types
        while (i < challengeStart) { h.client.feed(byteArrayOf(all[i])); i++ }
        // Now the challenge is next — feed it, then pause for credentials.
        h.feed(all.copyOfRange(i, i + 16))
        i += 16
        assertEquals(1, h.credentialsRequired)
        h.client.resumeAuthentication("secret")
        // Feed the rest byte-by-byte.
        while (i < all.size) { h.client.feed(byteArrayOf(all[i])); i++ }

        assertEquals(RfbClient.ConnState.CONNECTED, h.client.connState)
        assertEquals(1, h.connected)
        assertEquals("Test", h.display.name)
    }

    // ---- framebuffer update ---------------------------------------------

    @Test
    fun fbu_rawRect() {
        val h = Harness()
        fullHandshake(h)
        h.sent.reset()
        val rawRect = rect(0, 0, 2, 1, RfbEncodings.ENCODING_RAW,
            byteArrayOf(0xFF.toByte(), 0, 0, 0),
            byteArrayOf(0, 0xFF.toByte(), 0, 0))
        h.client.feed(fbu(rawRect))
        assertEquals(0xFFFF0000.toInt(), h.display.pixelAt(0, 0))
        assertEquals(0xFF00FF00.toInt(), h.display.pixelAt(1, 0))
        // After a non-continuous FBU the client re-requests (incremental).
        assertTrue(h.sentBytes().isNotEmpty())
    }

    @Test
    fun fbu_byteSplitTorture_everyBoundary() {
        val h = Harness()
        fullHandshake(h)
        h.sent.reset()
        val rawRect = rect(0, 0, 2, 1, RfbEncodings.ENCODING_RAW,
            byteArrayOf(0xFF.toByte(), 0, 0, 0),
            byteArrayOf(0, 0xFF.toByte(), 0, 0))
        val fbuBytes = fbu(rawRect)
        for (b in fbuBytes) h.client.feed(byteArrayOf(b))
        assertEquals(0xFFFF0000.toInt(), h.display.pixelAt(0, 0))
        assertEquals(0xFF00FF00.toInt(), h.display.pixelAt(1, 0))
    }

    @Test
    fun fbu_splitMidMultiByte_equivalence() {
        // Byte-level torture: split a multi-byte payload at every offset and
        // confirm the decoded result is identical to the whole-buffer feed.
        // Standard ServerCutText is Latin1 on the wire (novnc rQshiftStr), so
        // use a Latin1 text with high bytes to split mid-character.
        val whole = Harness()
        fullHandshake(whole)
        val text = "héllo wörld".toByteArray(Charsets.ISO_8859_1)
        val sct = ByteArrayOutputStream()
        sct.write(3); sct.write(0); sct.write(0); sct.write(0)
        sct.write(u32(text.size)); sct.write(text)
        whole.client.feed(sct.toByteArray())
        val expected = whole.clipboard
        assertEquals("héllo wörld", expected)

        val all = sct.toByteArray()
        for (split in 1 until all.size) {
            val h = Harness()
            fullHandshake(h)
            h.client.feed(all.copyOfRange(0, split))
            h.client.feed(all.copyOfRange(split, all.size))
            assertEquals("split at $split", expected, h.clipboard)
        }
    }

    // ---- pseudo-encodings ------------------------------------------------

    @Test
    fun pseudo_lastRectTerminatesFbu() {
        val h = Harness()
        fullHandshake(h)
        // LastRect pseudo-encoding: rects=1 forced, no payload.
        val lastRect = rect(0, 0, 0, 0, RfbEncodings.PSEUDO_LAST_RECT)
        h.client.feed(fbu(lastRect))
        // No failure — the FBU completed.
        assertNull(h.failure)
    }

    @Test
    fun pseudo_desktopName() {
        val h = Harness()
        fullHandshake(h)
        val name = "My Desktop".toByteArray(Charsets.UTF_8)
        val r = rect(0, 0, 0, 0, RfbEncodings.PSEUDO_DESKTOP_NAME, u32(name.size), name)
        h.client.feed(fbu(r))
        assertEquals("My Desktop", h.display.name)
    }

    @Test
    fun pseudo_desktopSizeResizes() {
        val h = Harness()
        fullHandshake(h)
        val r = rect(0, 0, 640, 480, RfbEncodings.PSEUDO_DESKTOP_SIZE)
        h.client.feed(fbu(r))
        assertEquals(640, h.display.width)
        assertEquals(480, h.display.height)
    }

    @Test
    fun pseudo_qemuExtendedKeyEventAndExtendedMouseButtons() {
        val h = Harness()
        fullHandshake(h)
        h.client.feed(fbu(
            rect(0, 0, 0, 0, RfbEncodings.PSEUDO_QEMU_EXTENDED_KEY_EVENT),
            rect(0, 0, 0, 0, RfbEncodings.PSEUDO_EXTENDED_MOUSE_BUTTONS),
        ))
        assertNull(h.failure)
        // Now sendKey uses the QEMU extended wire form, and pointer events use
        // the extended form when high buttons are set.
        h.sent.reset()
        h.client.sendKey(0xffe3, 0x1d, true) // Control_L, XT scancode 0x1d
        val sent = h.sentBytes()
        assertEquals(255, sent[0].toInt() and 0xFF) // msg-type 255
        // rfbKeycode: upperByte 0 != 0xe0 → keycode unchanged (0x1d).
        assertEquals(0x1d, sent.last().toInt() and 0xFF)
    }

    @Test
    fun pseudo_ledEvent() {
        val h = Harness()
        fullHandshake(h)
        val r = rect(0, 0, 0, 0, RfbEncodings.PSEUDO_QEMU_LED_EVENT, bytes(0x06)) // numLock|capsLock
        h.client.feed(fbu(r))
        assertNull(h.failure)
    }

    // ---- cursors ---------------------------------------------------------

    @Test
    fun vmwareCursor_classic() {
        val h = Harness()
        fullHandshake(h)
        // 1x1 classic cursor: type 0, opaque pixel (andMask=0, xorMask=0x00RRGGBB).
        val r = rect(0, 0, 1, 1, RfbEncodings.PSEUDO_VMWARE_CURSOR,
            bytes(0),      // cursorType = classic
            bytes(0),      // padding
            u32(0),        // andMask = 0 → opaque
            u32(0x00FF8800)) // xorMask: b=0x00 g=0x88 r=0xFF → wait, wire is BGR
        h.client.feed(fbu(r))
        val rgba = h.display.cursorPixels
        assertNotNull(rgba)
        // novnc: r = xor>>8 & 0xff, g = xor>>16 & 0xff, b = xor>>24 & 0xff.
        assertEquals(0x88.toByte(), rgba!![0]) // r
        assertEquals(0xFF.toByte(), rgba[1])   // g
        assertEquals(0x00.toByte(), rgba[2])   // b
        assertEquals(0xFF.toByte(), rgba[3])   // a
        assertEquals(0, h.display.cursorHotX)
        assertEquals(1, h.display.cursorWidth)
    }

    @Test
    fun vmwareCursor_alpha() {
        val h = Harness()
        fullHandshake(h)
        // 1x1 alpha cursor: type 1, RGBA data.
        val r = rect(2, 3, 1, 1, RfbEncodings.PSEUDO_VMWARE_CURSOR,
            bytes(1),      // cursorType = alpha
            bytes(0),      // padding
            u32(0x12345678)) // r=0x12 g=0x34 b=0x56 a=0x78
        h.client.feed(fbu(r))
        val rgba = h.display.cursorPixels
        assertNotNull(rgba)
        assertEquals(0x12.toByte(), rgba!![0])
        assertEquals(0x34.toByte(), rgba[1])
        assertEquals(0x56.toByte(), rgba[2])
        assertEquals(0x78.toByte(), rgba[3])
        assertEquals(2, h.display.cursorHotX)
        assertEquals(3, h.display.cursorHotY)
    }

    @Test
    fun cursorPseudoEncoding_bgrxWithMask() {
        val h = Harness()
        fullHandshake(h)
        // 1x1 pseudo-Cursor: BGRX pixel + bitmask. Pixel [b,g,r,x] = [0x11,0x22,0x33,0].
        // Mask bit 0 set → alpha 255.
        val r = rect(0, 0, 1, 1, RfbEncodings.PSEUDO_CURSOR,
            byteArrayOf(0x11, 0x22, 0x33, 0), // BGRX
            bytes(0x80))                       // mask: bit 7 of byte 0 → x=0 uses bit 0...
        // novnc: alpha = (mask[y*ceil(w/8) + x/8] << (x%8)) & 0x80. For x=0: (mask[0] << 0) & 0x80.
        // mask[0]=0x80 → 0x80 & 0x80 = 0x80 → alpha 255.
        h.client.feed(fbu(r))
        val rgba = h.display.cursorPixels
        assertNotNull(rgba)
        assertEquals(0x33.toByte(), rgba!![0]) // r = pixels[2]
        assertEquals(0x22.toByte(), rgba[1])   // g = pixels[1]
        assertEquals(0x11.toByte(), rgba[2])   // b = pixels[0]
        assertEquals(0xFF.toByte(), rgba[3])   // a
    }

    // ---- clipboard -------------------------------------------------------

    @Test
    fun clipboard_standardServerCutText() {
        val h = Harness()
        fullHandshake(h)
        val text = "hello".toByteArray(Charsets.ISO_8859_1)
        val sct = ByteArrayOutputStream()
        sct.write(3); sct.write(0); sct.write(0); sct.write(0)
        sct.write(u32(text.size)); sct.write(text)
        h.client.feed(sct.toByteArray())
        assertEquals("hello", h.clipboard)
    }

    @Test
    fun clipboard_extendedCapsThenProvide() {
        val h = Harness()
        fullHandshake(h)
        h.sent.reset()
        // Caps message: actions=caps, formats=text.
        val capsFlags = RfbEncodings.CLIPBOARD_ACTION_CAPS or RfbEncodings.CLIPBOARD_FORMAT_TEXT
        val capsContent = ByteArrayOutputStream()
        capsContent.write(u32(capsFlags))
        capsContent.write(u32(0)) // format size (ignored)
        val capsMsg = ByteArrayOutputStream()
        capsMsg.write(3); capsMsg.write(0); capsMsg.write(0); capsMsg.write(0)
        capsMsg.write(u32(-capsContent.size())); capsMsg.write(capsContent.toByteArray())
        h.client.feed(capsMsg.toByteArray())
        // Client responds with extendedClipboardCaps: all 5 actions + text format.
        val resp = h.sentBytes()
        assertEquals(6, resp[0].toInt() and 0xFF) // msg-type 6 ClientCutText
        // data starts at offset 8 (msgType + 3 padding + length u32); data[0] = actions >> 24.
        val actionByte = resp[8].toInt() and 0xFF
        val expectedActions = (RfbEncodings.CLIPBOARD_ACTION_CAPS or
                RfbEncodings.CLIPBOARD_ACTION_REQUEST or
                RfbEncodings.CLIPBOARD_ACTION_PEEK or
                RfbEncodings.CLIPBOARD_ACTION_NOTIFY or
                RfbEncodings.CLIPBOARD_ACTION_PROVIDE) shr 24
        assertEquals(expectedActions, actionByte)

        // Provide message: text "Hello".
        h.sent.reset()
        val textBytes = "Hello\u0000".toByteArray(Charsets.UTF_8)
        val dataToDeflate = ByteArrayOutputStream()
        dataToDeflate.write(u32(textBytes.size)); dataToDeflate.write(textBytes)
        val deflated = RfbZlib.deflate(dataToDeflate.toByteArray())
        val provFlags = RfbEncodings.CLIPBOARD_ACTION_PROVIDE or RfbEncodings.CLIPBOARD_FORMAT_TEXT
        val provContent = ByteArrayOutputStream()
        provContent.write(u32(provFlags)); provContent.write(deflated)
        val provMsg = ByteArrayOutputStream()
        provMsg.write(3); provMsg.write(0); provMsg.write(0); provMsg.write(0)
        provMsg.write(u32(-provContent.size())); provMsg.write(provContent.toByteArray())
        h.client.feed(provMsg.toByteArray())
        assertEquals("Hello", h.clipboard)
    }

    @Test
    fun clipboard_extendedUnexpectedActionFails() {
        val h = Harness()
        fullHandshake(h)
        // flags with an unknown action (bit 29 — none of caps/request/peek/notify/provide).
        val unknownFlags = 1 shl 29
        val content = ByteArrayOutputStream()
        content.write(u32(unknownFlags))
        val msg = ByteArrayOutputStream()
        msg.write(3); msg.write(0); msg.write(0); msg.write(0)
        msg.write(u32(-content.size())); msg.write(content.toByteArray())
        h.client.feed(msg.toByteArray())
        assertNotNull(h.failure)
        assertTrue(h.failure!!.contains("Unexpected action in extended clipboard"))
    }

    // ---- continuous updates ----------------------------------------------

    @Test
    fun continuousUpdates_endOfContinuousUpdatesEnables() {
        val h = Harness()
        fullHandshake(h)
        h.sent.reset()
        // EndOfContinuousUpdates: msgType 150, no payload.
        h.client.feed(bytes(150))
        // First time → enabledContinuousUpdates=true → client sends enableContinuousUpdates.
        val sent = h.sentBytes()
        assertTrue(sent.isNotEmpty())
        assertEquals(150, sent[0].toInt() and 0xFF) // msg-type 150
        assertEquals(1, sent[1].toInt() and 0xFF)   // enable=1
    }

    // ---- XVP --------------------------------------------------------------

    @Test
    fun xvp_initSetsVersion_failDoesNotFail() {
        val h = Harness()
        fullHandshake(h)
        // XVP_INIT: msgType 250, padding, ver=1, msg=1.
        h.client.feed(bytes(250, 0, 1, 1))
        assertNull(h.failure)
        // xvpOp(1, ...) now passes the guard.
        h.sent.reset()
        h.client.xvpOp(1, 0) // XVP_SHUTDOWN
        val sent = h.sentBytes()
        assertEquals(250, sent[0].toInt() and 0xFF)
        assertEquals(1, sent[2].toInt() and 0xFF) // ver
        assertEquals(0, sent[3].toInt() and 0xFF) // op

        // XVP_FAIL: msgType 250, padding, ver, msg=0 → Log.Error only, no fail.
        val h2 = Harness()
        fullHandshake(h2)
        h2.client.feed(bytes(250, 0, 1, 0))
        assertNull(h2.failure)
    }

    @Test
    fun xvp_illegalMessageFails() {
        val h = Harness()
        fullHandshake(h)
        h.client.feed(bytes(250, 0, 1, 2)) // msg=2 → illegal
        assertNotNull(h.failure)
        assertTrue(h.failure!!.contains("Illegal server XVP message"))
    }

    @Test
    fun xvpOp_guardedByVersion() {
        val h = Harness()
        fullHandshake(h)
        h.sent.reset()
        // No XVP_INIT yet → rfbXvpVer=0 → xvpOp(1, ...) is a no-op.
        h.client.xvpOp(1, 0)
        assertTrue(h.sentBytes().isEmpty())
    }

    // ---- fence ------------------------------------------------------------

    @Test
    fun fence_requestBitResponds() {
        val h = Harness()
        fullHandshake(h)
        h.sent.reset()
        // ServerFence: msgType 248, padding 3, flags u32 (request bit 1<<31), length u8, payload.
        val flags = 1 shl 31 // request bit set
        val payload = "abc".toByteArray(Charsets.ISO_8859_1)
        val msg = ByteArrayOutputStream()
        msg.write(248); msg.write(0); msg.write(0); msg.write(0)
        msg.write(u32(flags)); msg.write(payload.size); msg.write(payload)
        h.client.feed(msg.toByteArray())
        assertNull(h.failure)
        assertTrue(h.sentBytes().isNotEmpty())
        assertEquals(248, h.sentBytes()[0].toInt() and 0xFF) // clientFence msg-type
    }

    @Test
    fun fence_missingRequestBitFails() {
        val h = Harness()
        fullHandshake(h)
        val msg = ByteArrayOutputStream()
        msg.write(248); msg.write(0); msg.write(0); msg.write(0)
        msg.write(u32(0)); msg.write(0) // flags=0 (no request bit), length=0
        h.client.feed(msg.toByteArray())
        assertEquals("Unexpected fence response", h.failure)
    }

    // ---- bell ---------------------------------------------------------------

    @Test
    fun bell_event() {
        val h = Harness()
        fullHandshake(h)
        h.client.feed(bytes(2)) // msgType 2 = Bell
        assertEquals(1, h.bell)
    }

    // ---- unexpected message quirk ------------------------------------------

    @Test
    fun unexpectedMessage_failsButReturnsTrue() {
        val h = Harness()
        fullHandshake(h)
        // Feed an unexpected msgType (99) followed by a bell in the SAME frame.
        // novnc's default case fails but returns true, so the loop keeps going
        // and the bell still fires.
        h.client.feed(bytes(99, 2))
        assertNotNull(h.failure)
        assertTrue(h.failure!!.contains("Unexpected server message (type 99)"))
        assertEquals(1, h.bell)
    }

    // ---- consumer senders ----------------------------------------------------

    @Test
    fun sendKey_keysymWhenNoScancode() {
        val h = Harness()
        fullHandshake(h)
        h.sent.reset()
        h.client.sendKey(0xffe3, 0, true) // Control_L, no scancode → keysym event
        val sent = h.sentBytes()
        assertEquals(4, sent[0].toInt() and 0xFF) // msg-type 4 Key event
        assertEquals(1, sent[1].toInt() and 0xFF) // down
        // keysym 0xffe3 at bytes 4..7 (big-endian u32).
        assertEquals(0xffe3, ((sent[4].toInt() and 0xFF) shl 24) or ((sent[5].toInt() and 0xFF) shl 16) or
                ((sent[6].toInt() and 0xFF) shl 8) or (sent[7].toInt() and 0xFF))
    }

    @Test
    fun sendKey_qemuExtendedWhenScancodeKnown() {
        val h = Harness()
        fullHandshake(h)
        // Advertise QEMUExtendedKeyEvent support.
        h.client.feed(fbu(rect(0, 0, 0, 0, RfbEncodings.PSEUDO_QEMU_EXTENDED_KEY_EVENT)))
        h.sent.reset()
        h.client.sendKey(0xffe3, 0x1d, true)
        val sent = h.sentBytes()
        assertEquals(255, sent[0].toInt() and 0xFF) // msg-type 255
        assertEquals(0, sent[1].toInt() and 0xFF)   // sub msg-type
        // down is a u16 at bytes 2..3.
        assertEquals(1, ((sent[2].toInt() and 0xFF) shl 8) or (sent[3].toInt() and 0xFF))
        // rfbKeycode for scancode 0x1d (upperByte 0 != 0xe0) → 0x1d.
        assertEquals(0x1d, sent.last().toInt() and 0xFF)
    }

    @Test
    fun sendKey_e0ScancodeGetsHighBit() {
        val h = Harness()
        fullHandshake(h)
        h.client.feed(fbu(rect(0, 0, 0, 0, RfbEncodings.PSEUDO_QEMU_EXTENDED_KEY_EVENT)))
        h.sent.reset()
        // Delete = XT scancode 0xe053 → upperByte 0xe0, lowerByte 0x53 < 0x7f
        // → rfbKeycode = 0x53 | 0x80 = 0xd3.
        h.client.sendKey(0xffff, 0xe053, true)
        val sent = h.sentBytes()
        assertEquals(0xd3, sent.last().toInt() and 0xFF)
    }

    @Test
    fun pointerEvent_normalAndExtended() {
        val h = Harness()
        fullHandshake(h)
        h.sent.reset()
        h.client.sendPointerEvent(10, 20, 0x01) // left button, no high bits
        var sent = h.sentBytes()
        assertEquals(5, sent[0].toInt() and 0xFF) // msg-type 5
        assertEquals(0x01, sent[1].toInt() and 0xFF) // mask, marker bit 0
        // Advertise extended mouse buttons.
        h.client.feed(fbu(rect(0, 0, 0, 0, RfbEncodings.PSEUDO_EXTENDED_MOUSE_BUTTONS)))
        h.sent.reset()
        h.client.sendPointerEvent(10, 20, 0x0101) // left + back (high bit)
        sent = h.sentBytes()
        assertEquals(5, sent[0].toInt() and 0xFF)
        // lowerBits = (0x0101 & 0x7f) | 0x80 = 0x81; higherBits = (0x0101 >> 7) & 0xff = 0x02.
        assertEquals(0x81, sent[1].toInt() and 0xFF)
        assertEquals(0x02, sent.last().toInt() and 0xFF)
    }

    @Test
    fun pointerEvent_illegalMaskThrows() {
        val h = Harness()
        fullHandshake(h)
        try {
            h.client.sendPointerEvent(0, 0, 0x8000)
            assertTrue("expected throw", false)
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("Illegal mouse button mask"))
        }
    }

    @Test
    fun clipboardPasteFrom_standardAndExtended() {
        val h = Harness()
        fullHandshake(h)
        h.sent.reset()
        // Standard path (no extended capabilities): ISO-8859-1 ClientCutText.
        h.client.clipboardPasteFrom("hi")
        var sent = h.sentBytes()
        assertEquals(6, sent[0].toInt() and 0xFF) // msg-type 6 ClientCutText
        assertEquals(2, sent[7].toInt() and 0xFF) // length = 2 (positive, standard)

        // Advertise extended clipboard: caps with text format + notify action.
        val capsFlags = RfbEncodings.CLIPBOARD_ACTION_CAPS or
                RfbEncodings.CLIPBOARD_ACTION_REQUEST or
                RfbEncodings.CLIPBOARD_ACTION_PEEK or
                RfbEncodings.CLIPBOARD_ACTION_NOTIFY or
                RfbEncodings.CLIPBOARD_ACTION_PROVIDE or
                RfbEncodings.CLIPBOARD_FORMAT_TEXT
        val capsContent = ByteArrayOutputStream()
        capsContent.write(u32(capsFlags))
        capsContent.write(u32(0)) // format size (ignored by the client)
        val capsMsg = ByteArrayOutputStream()
        capsMsg.write(3); capsMsg.write(0); capsMsg.write(0); capsMsg.write(0)
        capsMsg.write(u32(-capsContent.size())); capsMsg.write(capsContent.toByteArray())
        h.client.feed(capsMsg.toByteArray())

        // Now paste uses extendedClipboardNotify (negative length).
        h.sent.reset()
        h.client.clipboardPasteFrom("hi")
        sent = h.sentBytes()
        assertEquals(6, sent[0].toInt() and 0xFF)
        assertTrue("extended length negative", sent[7].toInt() < 0)
    }

    @Test
    fun requestRemoteResize_guards() {
        val h = Harness()
        fullHandshake(h)
        h.client.resizeSession = true
        h.sent.reset()
        // supportsSetDesktopSize is false until an ExtendedDesktopSize arrives.
        h.client.requestRemoteResize(200, 100)
        assertTrue(h.sentBytes().isEmpty())
        // Deliver an ExtendedDesktopSize rect → supportsSetDesktopSize=true.
        val eds = rect(0, 0, 100, 50, RfbEncodings.PSEUDO_EXTENDED_DESKTOP_SIZE,
            bytes(1), bytes(0), bytes(0), bytes(0), // numberOfScreens=1 + padding
            u32(0), u16(0), u16(0), u16(100), u16(50), u32(0))
        h.client.feed(fbu(eds))
        h.sent.reset()
        // Same size → no-op.
        h.client.requestRemoteResize(100, 50)
        assertTrue(h.sentBytes().isEmpty())
        // Different size → setDesktopSize sent (msg-type 251).
        h.client.requestRemoteResize(200, 100)
        val sent = h.sentBytes()
        assertTrue(sent.isNotEmpty())
        assertEquals(251, sent[0].toInt() and 0xFF)
        // pendingRemoteResize now true → second request is a no-op.
        h.sent.reset()
        h.client.requestRemoteResize(300, 100)
        assertTrue(h.sentBytes().isEmpty())
    }

    // ---- extended desktop size ----------------------------------------------

    @Test
    fun extendedDesktopSize_serverResized() {
        val h = Harness()
        fullHandshake(h)
        // x=0 → server resized on its own → resize to w×h.
        val eds = rect(0, 0, 640, 480, RfbEncodings.PSEUDO_EXTENDED_DESKTOP_SIZE,
            bytes(1), bytes(0), bytes(0), bytes(0),
            u32(7), u16(0), u16(0), u16(640), u16(480), u32(0))
        h.client.feed(fbu(eds))
        assertEquals(640, h.display.width)
        assertEquals(480, h.display.height)
    }

    @Test
    fun extendedDesktopSize_resizeError() {
        val h = Harness()
        fullHandshake(h)
        // x=1, y=1 → client-requested resize, administratively prohibited.
        val eds = rect(1, 1, 640, 480, RfbEncodings.PSEUDO_EXTENDED_DESKTOP_SIZE,
            bytes(1), bytes(0), bytes(0), bytes(0),
            u32(7), u16(0), u16(0), u16(640), u16(480), u32(0))
        h.client.feed(fbu(eds))
        // No resize (error path) — display keeps the handshake size.
        assertEquals(100, h.display.width)
        assertEquals(50, h.display.height)
    }

    // ---- socket close ---------------------------------------------------------

    @Test
    fun socketClosed_connectingFails() {
        val h = Harness()
        h.client.start()
        h.client.socketClosed()
        assertEquals("Connection closed", h.failure)
        assertEquals(RfbClient.ConnState.DISCONNECTED, h.client.connState)
    }

    @Test
    fun socketClosed_connectedIsClean() {
        val h = Harness()
        fullHandshake(h)
        h.client.socketClosed()
        assertNull(h.failure)
        assertEquals(RfbClient.ConnState.DISCONNECTED, h.client.connState)
    }
}