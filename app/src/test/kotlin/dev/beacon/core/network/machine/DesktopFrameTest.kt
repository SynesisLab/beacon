package dev.beacon.core.network.machine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B17 · frames-transport packet parser tests. The wire shapes come from the
 * machine server (open-terminal frames.py `packet()`/`encode()`, video.py
 * `encode()` — `struct.pack("!6H"/"!7H", …)` BIG-endian) and the web reader
 * (FrameCanvas.svelte:63-95).
 */
class DesktopFrameTest {

    /** `!6H` header + payload, exactly like frames.py packet(). */
    private fun rect(width: Int, height: Int, x: Int, y: Int, w: Int, h: Int, payload: ByteArray): ByteArray =
        be6(width, height, x, y, w, h) + payload

    private fun be6(vararg v: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        v.forEach { n ->
            out.write((n shr 8) and 0xFF)
            out.write(n and 0xFF)
        }
        return out.toByteArray()
    }

    @Test
    fun jpegRect_parsesHeaderAndPayload() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xC0.toByte())
        val packet = rect(1024, 768, 64, 32, 200, 100, jpeg)
        val frame = DesktopFrames.parse(packet)
        assertTrue(frame is DesktopFrame.JpegRect)
        with(frame as DesktopFrame.JpegRect) {
            assertEquals(1024, width)
            assertEquals(768, height)
            assertEquals(64, x)
            assertEquals(32, y)
            assertEquals(200, w)
            assertEquals(100, h)
            assertArrayEquals(jpeg, frame.jpeg)
        }
    }

    @Test
    fun jpegRect_fullPictureIsFullSizeRect() {
        // frames.py encode() with `original`: a JPEG full picture is a
        // full-size rect (0,0,width,height), NOT a zero-sized rect.
        val jpeg = byteArrayOf(1, 2, 3)
        val packet = rect(800, 600, 0, 0, 800, 600, jpeg)
        val frame = DesktopFrames.parse(packet) as DesktopFrame.JpegRect
        assertEquals(0, frame.x)
        assertEquals(0, frame.y)
        assertEquals(800, frame.w)
        assertEquals(600, frame.h)
        assertArrayEquals(jpeg, frame.jpeg)
    }

    @Test
    fun h264FullFrame_parsesConfigAndData() {
        // video.py encode(): `!7H` width,height,0,0,0,0,len(config) + config + frame.
        val config = byteArrayOf(0x01, 0x64, 0x00, 0x1F.toByte()) // AVCDecoderConfigurationRecord-ish
        val data = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65.toByte())
        val packet = be6(640, 480, 0, 0, 0, 0) +
            byteArrayOf(((config.size shr 8) and 0xFF).toByte(), (config.size and 0xFF).toByte()) +
            config + data
        val frame = DesktopFrames.parse(packet)
        assertTrue(frame is DesktopFrame.H264Full)
        with(frame as DesktopFrame.H264Full) {
            assertEquals(640, width)
            assertEquals(480, height)
            assertArrayEquals(config, frame.config)
            assertArrayEquals(data, frame.data)
        }
    }

    @Test
    fun h264FullFrame_keyFrameHasConfig_deltaFrameHasEmptyConfig() {
        // video.py: config = b"" until the sequence header arrives; a delta
        // frame carries an empty config (FrameCanvas.svelte:45 `type:
        // configLength ? 'key' : 'delta'`).
        val data = byteArrayOf(9, 9, 9)
        val packet = be6(320, 240, 0, 0, 0, 0) + byteArrayOf(0, 0) + data
        val frame = DesktopFrames.parse(packet) as DesktopFrame.H264Full
        assertEquals(0, frame.config.size)
        assertArrayEquals(data, frame.data)
    }

    @Test
    fun tooShort_invalidScreenUpdate() {
        // FrameCanvas.svelte:64 — byteLength < 13 throws 'Invalid screen update'.
        val frame = DesktopFrames.parse(byteArrayOf(1, 2, 3))
        assertEquals(DesktopFrame.Invalid("Invalid screen update"), frame)
    }

    @Test
    fun zeroWidthOrHeight_invalidScreenDimensions() {
        // FrameCanvas.svelte:69 — `!width || !height` throws.
        assertEquals(
            DesktopFrame.Invalid("Invalid screen dimensions"),
            DesktopFrames.parse(rect(0, 768, 0, 0, 10, 10, byteArrayOf(1))),
        )
        assertEquals(
            DesktopFrame.Invalid("Invalid screen dimensions"),
            DesktopFrames.parse(rect(1024, 0, 0, 0, 10, 10, byteArrayOf(1))),
        )
    }

    @Test
    fun oversized_invalidScreenDimensions() {
        // FrameCanvas.svelte:69 — width/height > 8192 throws.
        assertEquals(
            DesktopFrame.Invalid("Invalid screen dimensions"),
            DesktopFrames.parse(rect(8193, 100, 0, 0, 10, 10, byteArrayOf(1))),
        )
        assertEquals(
            DesktopFrame.Invalid("Invalid screen dimensions"),
            DesktopFrames.parse(rect(100, 8193, 0, 0, 10, 10, byteArrayOf(1))),
        )
        // Exactly 8192 is fine.
        assertTrue(DesktopFrames.parse(rect(8192, 100, 0, 0, 10, 10, byteArrayOf(1))) is DesktopFrame.JpegRect)
    }

    @Test
    fun rectOutsideCanvas_invalidScreenDimensions() {
        // FrameCanvas.svelte:69 — x+w > width || y+h > height throws.
        assertEquals(
            DesktopFrame.Invalid("Invalid screen dimensions"),
            DesktopFrames.parse(rect(100, 100, 50, 0, 60, 10, byteArrayOf(1))),
        )
        assertEquals(
            DesktopFrame.Invalid("Invalid screen dimensions"),
            DesktopFrames.parse(rect(100, 100, 0, 95, 10, 10, byteArrayOf(1))),
        )
        // Exactly flush is fine.
        assertTrue(DesktopFrames.parse(rect(100, 100, 90, 90, 10, 10, byteArrayOf(1))) is DesktopFrame.JpegRect)
    }

    @Test
    fun h264FullFrame_shortPacket_invalidScreenUpdate() {
        // w==0&&h==0 with only 13 bytes: the web reader's getUint16(12) would
        // throw RangeError → caught → h264=false. Mirror as Invalid.
        val packet = be6(100, 100, 0, 0, 0, 0) + byteArrayOf(0) // 13 bytes
        assertEquals(DesktopFrame.Invalid("Invalid screen update"), DesktopFrames.parse(packet))
    }

    @Test
    fun h264FullFrame_configLengthBeyondPacket_invalidScreenUpdate() {
        // A declared config that extends past the packet must not reach
        // copyOfRange and throw. The packet has only two bytes after the
        // configLength field, but declares six bytes of config.
        val packet = be6(100, 100, 0, 0, 0, 0) +
            byteArrayOf(0, 6, 1, 2)
        assertEquals(DesktopFrame.Invalid("Invalid screen update"), DesktopFrames.parse(packet))
    }

    @Test
    fun h264FullFrame_configLengthExactlyToPacketEnd_isValid() {
        val packet = be6(100, 100, 0, 0, 0, 0) +
            byteArrayOf(0, 2, 1, 2)
        val frame = DesktopFrames.parse(packet) as DesktopFrame.H264Full
        assertArrayEquals(byteArrayOf(1, 2), frame.config)
        assertEquals(0, frame.data.size)
    }

    @Test
    fun bigEndianHeader_notLittleEndian() {
        // 1024 = 0x0400 → BE bytes 0x04 0x00. A LE reader would see 0x0004.
        val packet = rect(1024, 768, 0, 0, 1, 1, byteArrayOf(0xFF.toByte()))
        val frame = DesktopFrames.parse(packet) as DesktopFrame.JpegRect
        assertEquals(1024, frame.width)
        assertEquals(768, frame.height)
    }

    @Test
    fun jpegPayload_isEverythingAfterOffset12() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + ByteArray(50) { (it % 251).toByte() }
        val packet = rect(10, 10, 0, 0, 5, 5, jpeg)
        val frame = DesktopFrames.parse(packet) as DesktopFrame.JpegRect
        assertArrayEquals(jpeg, frame.jpeg)
    }

    @Test
    fun equalsAndHashCode_contentBased() {
        val a = DesktopFrame.JpegRect(10, 10, 0, 0, 5, 5, byteArrayOf(1, 2, 3))
        val b = DesktopFrame.JpegRect(10, 10, 0, 0, 5, 5, byteArrayOf(1, 2, 3))
        val c = DesktopFrame.JpegRect(10, 10, 0, 0, 5, 5, byteArrayOf(1, 2, 4))
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertTrue(a != c)
    }
}