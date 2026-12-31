package dev.beacon.feature.terminal

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DesktopCanvasTest {

    @Test
    fun partialFirstRectangleUsesProtocolCanvasAndNonzeroOrigin() {
        val canvas = DesktopCanvas()

        // The decoded image is 2×2, but the protocol rectangle is 4×2 at a
        // nonzero origin. The first frame must not become just that rectangle.
        canvas.drawJpeg(20, 10, 3, 2, 4, 2, jpeg(2, 2, RED))

        val bitmap = canvas.currentBitmap!!
        assertEquals(20, bitmap.width)
        assertEquals(10, bitmap.height)
        assertTrue(bitmap.isMutable)
        assertColorNear(RED, bitmap.getPixel(3, 2))
        assertColorNear(RED, bitmap.getPixel(6, 3))
        assertEquals(BLACK, bitmap.getPixel(0, 0))
        assertEquals(BLACK, bitmap.getPixel(7, 4))
    }

    @Test
    fun decodedImageIsScaledToDestinationRectangle() {
        val canvas = DesktopCanvas()

        canvas.drawJpeg(12, 12, 2, 3, 6, 4, png(2, 2, GREEN))

        val bitmap = canvas.currentBitmap!!
        assertColorNear(GREEN, bitmap.getPixel(2, 3))
        assertColorNear(GREEN, bitmap.getPixel(7, 6))
        assertEquals(BLACK, bitmap.getPixel(1, 3))
        assertEquals(BLACK, bitmap.getPixel(8, 6))
    }

    @Test
    fun subsequentFramesDrawIntoTheSameMutableBitmap() {
        val canvas = DesktopCanvas()
        canvas.drawJpeg(8, 8, 0, 0, 8, 8, jpeg(4, 4, RED))
        val first = canvas.currentBitmap!!

        canvas.drawJpeg(8, 8, 2, 2, 2, 2, jpeg(1, 1, BLUE))

        assertSame(first, canvas.currentBitmap)
        assertTrue(first.isMutable)
        assertColorNear(BLUE, first.getPixel(2, 2))
        assertColorNear(RED, first.getPixel(0, 0))
    }

    @Test
    fun imageRectUsesItsDestinationGeometry() {
        val canvas = DesktopCanvas()
        canvas.resize(16, 12)
        val original = canvas.currentBitmap

        canvas.imageRect(3, 2, 5, 4, "image/png", png(2, 2, GREEN))

        val bitmap = canvas.currentBitmap!!
        assertSame(original, bitmap)
        assertColorNear(GREEN, bitmap.getPixel(3, 2))
        assertColorNear(GREEN, bitmap.getPixel(7, 5))
        assertEquals(BLACK, bitmap.getPixel(2, 2))
        assertEquals(BLACK, bitmap.getPixel(8, 5))
    }

    private fun jpeg(width: Int, height: Int, color: Int): ByteArray =
        encodedImage(width, height, color, Bitmap.CompressFormat.JPEG)

    private fun png(width: Int, height: Int, color: Int): ByteArray =
        encodedImage(width, height, color, Bitmap.CompressFormat.PNG)

    private fun encodedImage(width: Int, height: Int, color: Int, format: Bitmap.CompressFormat): ByteArray {
        val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        image.eraseColor(color)
        val output = ByteArrayOutputStream()
        assertTrue(image.compress(format, 100, output))
        image.recycle()
        return output.toByteArray()
    }

    private fun assertColorNear(expected: Int, actual: Int) {
        val expectedChannels = intArrayOf(
            (expected ushr 24) and 0xFF,
            (expected ushr 16) and 0xFF,
            (expected ushr 8) and 0xFF,
            expected and 0xFF,
        )
        val actualChannels = intArrayOf(
            (actual ushr 24) and 0xFF,
            (actual ushr 16) and 0xFF,
            (actual ushr 8) and 0xFF,
            actual and 0xFF,
        )
        expectedChannels.indices.forEach { index ->
            assertTrue(
                "channel $index: expected ${expectedChannels[index]}, got ${actualChannels[index]}",
                abs(expectedChannels[index] - actualChannels[index]) <= 45,
            )
        }
    }

    private companion object {
        val BLACK = 0xFF000000.toInt()
        val RED = 0xFFFF0000.toInt()
        val GREEN = 0xFF00FF00.toInt()
        val BLUE = 0xFF0000FF.toInt()
    }
}
