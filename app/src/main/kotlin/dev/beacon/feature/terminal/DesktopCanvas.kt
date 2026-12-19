package dev.beacon.feature.terminal

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import dev.beacon.core.rfb.RfbDisplay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * B17 · the desktop drawing surface — the Android counterpart of novnc's
 * display (display.js) AND the frames-transport canvas (FrameCanvas.svelte).
 *
 * BOTH desktop transports write here:
 *  - **VNC**: [RfbClient] decodes rects into this [RfbDisplay] (fillRect /
 *    blitImage / copyImage / imageRect / updateCursor / desktopName).
 *  - **frames**: [drawJpeg] paints a JPEG rect (FrameCanvas.svelte:87-94).
 *
 * The screen collects [version] and redraws [bitmap]. Writes happen on the
 * collector thread (viewModelScope = Main) and the screen draws on Main too,
 * so there is no cross-thread race; JPEG decode runs inline (first cut — a
 * Dispatchers.Default hop is a later optimisation).
 *
 * CURSOR: [updateCursor] stores the cursor image but the first cut does NOT
 * draw it (novnc draws it on a separate overlay canvas; the frames transport
 * bakes the cursor into the picture when the host has XFixes — native.py
 * `draws_cursor`). Deferred.
 */
class DesktopCanvas : RfbDisplay {

    private var bitmap: Bitmap? = null
    private val canvas: Canvas? get() = bitmap?.let { Canvas(it) }
    private val paint = Paint()
    private val srcRect = Rect()
    private val dstRect = RectF()

    /** Bumped after every write batch so the screen redraws. */
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version.asStateFlow()

    private val _name = MutableStateFlow<String?>(null)
    val name: StateFlow<String?> = _name.asStateFlow()

    /** The current picture, or null before the first resize. */
    val currentBitmap: Bitmap? get() = bitmap

    val width: Int get() = bitmap?.width ?: 0
    val height: Int get() = bitmap?.height ?: 0

    // ── RfbDisplay (VNC transport) ────────────────────────────────────────

    override fun resize(width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val b = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        b.eraseColor(BLACK)
        bitmap = b
        bump()
    }

    override fun fillRect(x: Int, y: Int, width: Int, height: Int, color: Int) {
        val c = canvas ?: return
        paint.color = color
        c.drawRect(x.toFloat(), y.toFloat(), (x + width).toFloat(), (y + height).toFloat(), paint)
        bump()
    }

    override fun blitImage(x: Int, y: Int, width: Int, height: Int, rgba: ByteArray, offset: Int) {
        val b = bitmap ?: return
        val pixels = IntArray(width * height)
        for (p in pixels.indices) {
            val o = offset + p * 4
            val r = rgba[o].toInt() and 0xFF
            val g = rgba[o + 1].toInt() and 0xFF
            val bl = rgba[o + 2].toInt() and 0xFF
            val a = rgba[o + 3].toInt() and 0xFF
            pixels[p] = (a shl 24) or (r shl 16) or (g shl 8) or bl
        }
        b.setPixels(pixels, 0, width, x, y, width, height)
        bump()
    }

    override fun copyImage(deltaX: Int, deltaY: Int, x: Int, y: Int, width: Int, height: Int) {
        val b = bitmap ?: return
        val c = Canvas(b)
        srcRect.set(x, y, x + width, y + height)
        dstRect.set((x + deltaX).toFloat(), (y + deltaY).toFloat(),
            (x + deltaX + width).toFloat(), (y + deltaY + height).toFloat())
        c.drawBitmap(b, srcRect, dstRect, null)
        bump()
    }

    override fun imageRect(x: Int, y: Int, width: Int, height: Int, mime: String, data: ByteArray) {
        // Tight/JPEG encodings carry a whole JPEG/PNG file (novnc display.js:364).
        val decoded = decodeImage(data, mime) ?: return
        drawDecoded(decoded, x, y)
    }

    override fun desktopName(name: String) {
        _name.value = name
    }

    override fun updateCursor(rgba: ByteArray, hotX: Int, hotY: Int, width: Int, height: Int) {
        // Stored but not drawn in the first cut (see class KDoc).
        cursorPixels = rgba
        cursorHotX = hotX
        cursorHotY = hotY
        cursorWidth = width
        cursorHeight = height
    }

    var cursorPixels: ByteArray? = null
        private set
    var cursorHotX = 0
        private set
    var cursorHotY = 0
        private set
    var cursorWidth = 0
        private set
    var cursorHeight = 0
        private set

    // ── frames transport ──────────────────────────────────────────────────

    /** Paint a JPEG rect at ([x], [y]) — FrameCanvas.svelte:87-94. The first
     *  frame is a full-size rect (0,0,width,height) that initialises the
     *  canvas; later frames are change regions. */
    fun drawJpeg(x: Int, y: Int, w: Int, h: Int, jpeg: ByteArray) {
        val decoded = decodeImage(jpeg, "image/jpeg") ?: return
        drawDecoded(decoded, x, y)
    }

    private fun drawDecoded(decoded: Bitmap, x: Int, y: Int) {
        val b = bitmap
        if (b == null) {
            // No canvas yet (frames transport before the first full frame):
            // adopt the decoded bitmap as the canvas.
            bitmap = decoded
            bump()
            return
        }
        Canvas(b).drawBitmap(decoded, x.toFloat(), y.toFloat(), null)
        bump()
    }

    private fun decodeImage(data: ByteArray, mime: String): Bitmap? = runCatching {
        val opts = android.graphics.BitmapFactory.Options().apply { inMutable = false }
        android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, opts)
    }.getOrNull()

    private fun bump() {
        _version.value = _version.value + 1
    }

    private companion object {
        val BLACK = 0xFF000000.toInt()
    }
}