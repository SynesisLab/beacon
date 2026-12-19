package dev.beacon.core.rfb

/**
 * B17 VNC display sink — the Kotlin counterpart of noVNC's display surface
 * (display.js: fillRect/blitImage/copyImage/imageRect/resize + rfb.js
 * _resize/_updateCursor/_setDesktopName).
 *
 * COLOR CONVENTION (verified against the pixel format Beacon requests in
 * RfbClient: little-endian, red-shift 0, green-shift 8, blue-shift 16, so
 * wire pixels are [r,g,b,x]):
 *  - [fillRect] color is 0xAARRGGBB; callers pass OPAQUE colors (novnc's
 *    fillRect/_setFillColor use only the RGB bytes — display.js:474-480 —
 *    the wire's 4th byte is padding, so use RfbColors.opaque4/argb3).
 *  - [blitImage] rgba is [r,g,b,a] per pixel, matching novnc's RawDecoder
 *    which blits wire bytes straight into an ImageData (raw.js:53); alpha
 *    is forced 255 except for cursor images carrying real alpha.
 *  - [copyImage] copies from the SAME buffer (novnc drawImage backbuffer,
 *    display.js:357) — destination overlaps are legal.
 *  - [imageRect] carries a whole JPEG/PNG file for Tight/JPEG/ZRLE-free
 *    encodings (novnc display.js:364 — mime + base64 payload).
 *  - [updateCursor] rgba is [r,g,b,a]; hotX/hotY are the hotspot.
 *
 * The Android implementation posts to a Surface/Canvas in feature/terminal;
 * [Framebuffer] below is the pure in-memory implementation used by tests.
 */
interface RfbDisplay {
    fun resize(width: Int, height: Int)
    fun fillRect(x: Int, y: Int, width: Int, height: Int, color: Int)
    fun blitImage(x: Int, y: Int, width: Int, height: Int, rgba: ByteArray, offset: Int = 0)
    fun copyImage(deltaX: Int, deltaY: Int, x: Int, y: Int, width: Int, height: Int)
    fun imageRect(x: Int, y: Int, width: Int, height: Int, mime: String, data: ByteArray)
    fun desktopName(name: String)
    fun updateCursor(rgba: ByteArray, hotX: Int, hotY: Int, width: Int, height: Int)
}

/** Converts wire color bytes to ARGB. */
internal object RfbColors {
    /** 4-byte wire color [r,g,b,x] -> 0xAARRGGBB (novnc fillRect color[0..2]). */
    fun argb4(bytes: ByteArray, offset: Int = 0): Int {
        val r = bytes[offset].toInt() and 0xFF
        val g = bytes[offset + 1].toInt() and 0xFF
        val b = bytes[offset + 2].toInt() and 0xFF
        val a = bytes[offset + 3].toInt() and 0xFF
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    /**
     * 4-byte wire color [r,g,b,x] -> OPAQUE 0xFFRRGGBB. novnc's fillRect /
     * _setFillColor use only color[0..2] (display.js:474-480) — the 4th wire
     * byte is padding and must not make fills transparent.
     */
    fun opaque4(bytes: ByteArray, offset: Int = 0): Int {
        val r = bytes[offset].toInt() and 0xFF
        val g = bytes[offset + 1].toInt() and 0xFF
        val b = bytes[offset + 2].toInt() and 0xFF
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    /** 3-byte wire color [r,g,b] -> opaque 0xFFRRGGBB (Tight fill). */
    fun argb3(bytes: ByteArray, offset: Int = 0): Int {
        val r = bytes[offset].toInt() and 0xFF
        val g = bytes[offset + 1].toInt() and 0xFF
        val b = bytes[offset + 2].toInt() and 0xFF
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
}

/**
 * In-memory framebuffer — the test double for [RfbDisplay]. Keeps an ARGB
 * pixel buffer so decoders can be asserted pixel-exact; records the last
 * imageRect/desktopName/cursor for protocol assertions.
 */
class Framebuffer : RfbDisplay {
    var width: Int = 0
        private set
    var height: Int = 0
        private set

    private var pixels = IntArray(0)

    var lastImageMime: String? = null
        private set
    var lastImageData: ByteArray? = null
        private set
    var lastImageX = 0
    var lastImageY = 0
    var lastImageWidth = 0
    var lastImageHeight = 0

    var name: String? = null
        private set
    var cursorPixels: ByteArray? = null
        private set
    var cursorHotX = 0
    var cursorHotY = 0
    var cursorWidth = 0
    var cursorHeight = 0

    override fun resize(width: Int, height: Int) {
        this.width = width
        this.height = height
        pixels = IntArray(width * height)
    }

    override fun fillRect(x: Int, y: Int, width: Int, height: Int, color: Int) {
        repeat(height) { row ->
            val ty = y + row
            if (ty !in 0 until this.height) return@repeat
            repeat(width) { col ->
                val tx = x + col
                if (tx !in 0 until this.width) return@repeat
                pixels[ty * this.width + tx] = color
            }
        }
    }

    override fun blitImage(x: Int, y: Int, width: Int, height: Int, rgba: ByteArray, offset: Int) {
        repeat(height) { row ->
            val ty = y + row
            if (ty !in 0 until this.height) return@repeat
            repeat(width) { col ->
                val tx = x + col
                if (tx !in 0 until this.width) return@repeat
                val p = offset + (row * width + col) * 4
                val r = rgba[p].toInt() and 0xFF
                val g = rgba[p + 1].toInt() and 0xFF
                val b = rgba[p + 2].toInt() and 0xFF
                val a = rgba[p + 3].toInt() and 0xFF
                pixels[ty * this.width + tx] = (a shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
    }

    override fun copyImage(deltaX: Int, deltaY: Int, x: Int, y: Int, width: Int, height: Int) {
        val snapshot = pixels.copyOf()
        repeat(height) { row ->
            repeat(width) { col ->
                val sx = x + col + deltaX
                val sy = y + row + deltaY
                val dx = x + col
                val dy = y + row
                if (sx in 0 until this.width && sy in 0 until this.height &&
                    dx in 0 until this.width && dy in 0 until this.height
                ) {
                    pixels[dy * this.width + dx] = snapshot[sy * this.width + sx]
                }
            }
        }
    }

    override fun imageRect(x: Int, y: Int, width: Int, height: Int, mime: String, data: ByteArray) {
        lastImageMime = mime
        lastImageData = data
        lastImageX = x
        lastImageY = y
        lastImageWidth = width
        lastImageHeight = height
    }

    override fun desktopName(name: String) {
        this.name = name
    }

    override fun updateCursor(rgba: ByteArray, hotX: Int, hotY: Int, width: Int, height: Int) {
        cursorPixels = rgba
        cursorHotX = hotX
        cursorHotY = hotY
        cursorWidth = width
        cursorHeight = height
    }

    fun pixelAt(x: Int, y: Int): Int = pixels[y * width + x]
}