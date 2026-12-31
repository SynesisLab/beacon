package dev.beacon.feature.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pointer state and transport-mask regression tests for both canvases. */
class TerminalPointerTest {

    private fun sample(
        x: Int,
        y: Int,
        pressed: Boolean,
        buttons: Int,
        touch: Boolean = false,
    ) = PointerSample(x, y, pressed, buttons, touch)

    private fun event(
        name: String,
        x: Int,
        y: Int,
        buttons: Int,
        button: String,
    ) = PointerEventData(name, x, y, buttons, button)

    @Test
    fun `dom mask preserves right middle back and forward bits`() {
        assertEquals(1, domButtonMask(true, false, false, pressed = true, touch = false))
        assertEquals(2, domButtonMask(false, true, false, pressed = true, touch = false))
        assertEquals(4, domButtonMask(false, false, true, pressed = true, touch = false))
        assertEquals(8, domButtonMask(false, false, false, back = true, pressed = true, touch = false))
        assertEquals(16, domButtonMask(false, false, false, forward = true, pressed = true, touch = false))
        assertEquals(1, domButtonMask(false, false, false, pressed = true, touch = true))
        assertEquals(0, domButtonMask(false, false, false, pressed = false, touch = true))
        assertEquals(1, domButtonMask(false, false, false, pressed = true, touch = false))
    }

    @Test
    fun `rfb mask conversion follows novnc button order`() {
        assertEquals(0, domButtonsToRfb(0))
        assertEquals(1, domButtonsToRfb(1)) // left
        assertEquals(4, domButtonsToRfb(2)) // right
        assertEquals(2, domButtonsToRfb(4)) // middle
        assertEquals(128, domButtonsToRfb(8)) // back
        assertEquals(256, domButtonsToRfb(16)) // forward
        assertEquals(7, domButtonsToRfb(7)) // left + right + middle
    }

    @Test
    fun `browser down move up keeps held button and releases to zero`() {
        val tracker = PointerTracker()
        assertEquals(
            listOf(event("mousePressed", 10, 20, 1, "left")),
            tracker.accept(sample(10, 20, true, 1)),
        )
        assertEquals(
            listOf(event("mouseMoved", 12, 24, 1, "none")),
            tracker.accept(sample(12, 24, true, 1)),
        )
        assertEquals(
            listOf(event("mouseReleased", 14, 28, 0, "left")),
            tracker.accept(sample(14, 28, false, 0)),
        )
    }

    @Test
    fun `right and middle drags retain their DOM masks`() {
        listOf(
            Triple(2, "right", 4),
            Triple(4, "middle", 2),
        ).forEach { (domMask, name, rfbMask) ->
            val tracker = PointerTracker()
            assertEquals(
                listOf(event("mousePressed", 1, 1, domMask, name)),
                tracker.accept(sample(1, 1, true, domMask)),
            )
            assertEquals(
                listOf(event("mouseMoved", 2, 2, domMask, "none")),
                tracker.accept(sample(2, 2, true, domMask)),
            )
            assertEquals(
                listOf(event("mouseReleased", 3, 3, 0, name)),
                tracker.accept(sample(3, 3, false, 0)),
            )
            assertEquals(rfbMask, domButtonsToRfb(domMask))
        }
    }

    @Test
    fun `hover movement is emitted without a press`() {
        val tracker = PointerTracker()
        assertTrue(tracker.accept(sample(1, 1, false, 0)).isEmpty())
        assertEquals(
            listOf(event("mouseMoved", 2, 3, 0, "none")),
            tracker.accept(sample(2, 3, false, 0)),
        )
    }

    @Test
    fun `touch fallback still produces left press move and release`() {
        val tracker = PointerTracker()
        assertEquals(
            listOf(event("mousePressed", 4, 5, 1, "left")),
            tracker.accept(sample(4, 5, true, 0, touch = true)),
        )
        assertEquals(
            listOf(event("mouseMoved", 5, 6, 1, "none")),
            tracker.accept(sample(5, 6, true, 0, touch = true)),
        )
        assertEquals(
            listOf(event("mouseReleased", 5, 6, 0, "left")),
            tracker.accept(sample(5, 6, false, 0, touch = true)),
        )
    }
}
