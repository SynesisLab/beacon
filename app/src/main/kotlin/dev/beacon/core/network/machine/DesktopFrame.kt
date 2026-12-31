package dev.beacon.core.network.machine

/**
 * B17 · frames-transport packet parser (pure JVM, no Android deps).
 *
 * The machine server (open-terminal, external to the WebUI clone — the web
 * client is the definitive spec) sends binary screen updates over the
 * `/desktop/stream` socket:
 *
 * - **JPEG rect** — `struct.pack("!6H", width, height, left, top, w, h) +
 *   JPEG` (open-terminal frames.py `packet()`/`encode()`; `!` = network
 *   byte order = BIG-endian, matching the web reader's `DataView.getUint16`
 *   default). A JPEG "full picture" is a full-size rect (`0,0,width,height`,
 *   frames.py `encode()` with `original`).
 * - **H.264 full frame** — `struct.pack("!7H", width, height, 0, 0, 0, 0,
 *   len(config)) + config + frame` (open-terminal video.py `encode()`): a
 *   zero-sized region marks video; a decoder config (AVCDecoderConfiguration
 *   Record) marks a key frame.
 *
 * The web reader (FrameCanvas.svelte:63-95) is the definitive parser:
 * `<13` bytes → "Invalid screen update"; 6×u16 BE header;
 * `!width || !height || width > 8192 || height > 8192 || x+w > width ||
 * y+h > height` → "Invalid screen dimensions"; `w==0 && h==0` → H.264
 * (configLength u16@12, config@14, data@14+configLength); else JPEG@12.
 *
 * BEACON DEVIATION: no WebCodecs/H.264 decoder — the consumer always acks
 * `frameAck {h264:false}` (Desktop.svelte:97 sends `native.supportsH264()`,
 * false without WebCodecs), and the server starts `h264 = False` (native.py
 * `stream()`), so it sends JPEG only. [H264Full] is parsed for completeness;
 * the consumer skips it exactly like FrameCanvas's `if (!h264) return`.
 */
sealed interface DesktopFrame {

    /** JPEG rect — draw [jpeg] at ([x], [y]) with size ([w], [h]) on a
     *  [width]×[height] canvas (FrameCanvas.svelte:87-94). */
    data class JpegRect(
        val width: Int,
        val height: Int,
        val x: Int,
        val y: Int,
        val w: Int,
        val h: Int,
        val jpeg: ByteArray,
    ) : DesktopFrame {
        override fun equals(other: Any?): Boolean = other is JpegRect &&
            width == other.width && height == other.height && x == other.x &&
            y == other.y && w == other.w && h == other.h && jpeg.contentEquals(other.jpeg)

        override fun hashCode(): Int =
            listOf(width, height, x, y, w, h).hashCode() * 31 + jpeg.contentHashCode()
    }

    /** H.264 full frame — [config] is the AVCDecoderConfigurationRecord
     *  (WebCodecs `description`), [data] the encoded chunk (FrameCanvas.svelte:
     *  26-49). Beacon never decodes these (acks h264:false); parsed anyway. */
    data class H264Full(
        val width: Int,
        val height: Int,
        val config: ByteArray,
        val data: ByteArray,
    ) : DesktopFrame {
        override fun equals(other: Any?): Boolean = other is H264Full &&
            width == other.width && height == other.height &&
            config.contentEquals(other.config) && data.contentEquals(other.data)

        override fun hashCode(): Int =
            listOf(width, height).hashCode() * 31 + config.contentHashCode() * 31 + data.contentHashCode()
    }

    /** Malformed packet — the web reader throws and Desktop.svelte shows the
     *  message as an error overlay (Desktop.svelte:100-103). */
    data class Invalid(val reason: String) : DesktopFrame
}

/** Parses one frames-transport packet. Mirrors FrameCanvas.svelte `draw()`. */
object DesktopFrames {

    /** Max canvas dimension the web reader accepts (FrameCanvas.svelte:69). */
    const val MAX_DIMENSION = 8192

    fun parse(packet: ByteArray): DesktopFrame {
        // FrameCanvas.svelte:64 — `packet.byteLength < 13` throws.
        if (packet.size < 13) return DesktopFrame.Invalid("Invalid screen update")
        val width = u16(packet, 0)
        val height = u16(packet, 2)
        val x = u16(packet, 4)
        val y = u16(packet, 6)
        val w = u16(packet, 8)
        val h = u16(packet, 10)
        // FrameCanvas.svelte:69-70 — dimension sanity.
        if (width == 0 || height == 0 || width > MAX_DIMENSION || height > MAX_DIMENSION ||
            x + w > width || y + h > height
        ) {
            return DesktopFrame.Invalid("Invalid screen dimensions")
        }
        if (w == 0 && h == 0) {
            // H.264 full frame (video.py `!7H`): configLength u16@12, config@14.
            // A 13-byte packet would make the web reader's getUint16(12) throw
            // RangeError → caught → h264=false; mirror as Invalid.
            if (packet.size < 14) return DesktopFrame.Invalid("Invalid screen update")
            val configLength = u16(packet, 12)
            val configEnd = 14 + configLength
            if (configEnd > packet.size) return DesktopFrame.Invalid("Invalid screen update")
            val config = packet.copyOfRange(14, configEnd)
            val data = packet.copyOfRange(configEnd, packet.size)
            return DesktopFrame.H264Full(width, height, config, data)
        }
        // JPEG rect — payload at offset 12 (FrameCanvas.svelte:87-89).
        return DesktopFrame.JpegRect(width, height, x, y, w, h, packet.copyOfRange(12, packet.size))
    }

    /** Big-endian u16 at [offset] (the server packs `!6H`/`!7H` — network
     *  byte order; the web reader's `DataView.getUint16` defaults to BE). */
    private fun u16(p: ByteArray, offset: Int): Int =
        ((p[offset].toInt() and 0xFF) shl 8) or (p[offset + 1].toInt() and 0xFF)
}