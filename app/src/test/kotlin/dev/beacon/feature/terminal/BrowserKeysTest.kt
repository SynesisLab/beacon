package dev.beacon.feature.terminal

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ChromeBrowser.svelte keyboard projection regressions (DOM key/code + Windows VK). */
class BrowserKeysTest {
    @Test
    fun `enter and space use DOM keys and one character text`() {
        val enter = BrowserKeys.fromAndroid(KeyEvent.KEYCODE_ENTER, '\r'.code, 0, down = true)!!
        assertEquals("Enter", enter.key)
        assertEquals("Enter", enter.code)
        assertEquals(0x0D, enter.windowsVK)
        assertEquals("\r", enter.text)

        val space = BrowserKeys.fromAndroid(KeyEvent.KEYCODE_SPACE, ' '.code, 0, down = true)!!
        assertEquals(" ", space.key)
        assertEquals("Space", space.code)
        assertEquals(0x20, space.windowsVK)
        assertEquals(" ", space.text)

        val release = BrowserKeys.fromAndroid(KeyEvent.KEYCODE_ENTER, '\r'.code, 0, down = false)!!
        assertNull(release.text)
    }

    @Test
    fun `printable keys use shift aware key and windows vk`() {
        val lower = BrowserKeys.fromAndroid(KeyEvent.KEYCODE_A, 'a'.code, 0, down = true)!!
        assertEquals("a", lower.key)
        assertEquals("KeyA", lower.code)
        assertEquals(0x41, lower.windowsVK)
        assertEquals("a", lower.text)

        val upper = BrowserKeys.fromAndroid(KeyEvent.KEYCODE_A, 'A'.code, 8, down = true)!!
        assertEquals("A", upper.key)
        assertEquals("A", upper.text)
        assertEquals(0x41, upper.windowsVK)
    }

    @Test
    fun `special keys do not invent android keycodes as windows vk`() {
        val left = BrowserKeys.fromAndroid(KeyEvent.KEYCODE_DPAD_LEFT, 0, 0, down = true)!!
        assertEquals("ArrowLeft", left.key)
        assertEquals("ArrowLeft", left.code)
        assertEquals(0x25, left.windowsVK)
        assertNull(left.text)

        val delete = BrowserKeys.fromAndroid(KeyEvent.KEYCODE_FORWARD_DEL, 0, 0, down = true)!!
        assertEquals("Delete", delete.key)
        assertEquals(0x2E, delete.windowsVK)
    }

    @Test
    fun `ctrl and meta suppress text and emit editing commands`() {
        val copy = BrowserKeys.fromAndroid(KeyEvent.KEYCODE_C, 'c'.code, 2, down = true)!!
        assertEquals("c", copy.key)
        assertNull(copy.text)
        assertEquals(listOf("copy"), copy.commands)

        val redo = BrowserKeys.fromAndroid(KeyEvent.KEYCODE_Z, 'Z'.code, 2 or 8, down = true)!!
        assertEquals(listOf("redo"), redo.commands)
        assertNull(redo.text)

        val paste = BrowserKeys.fromAndroid(KeyEvent.KEYCODE_V, 'v'.code, 2, down = true)!!
        assertTrue(paste.suppress)
    }

    @Test
    fun `soft keyboard fallback derives code and vk`() {
        val key = BrowserKeys.fromAndroid(KeyEvent.KEYCODE_UNKNOWN, '7'.code, 0, down = true)!!
        assertEquals("7", key.key)
        assertEquals("Digit7", key.code)
        assertEquals(0x37, key.windowsVK)
        assertEquals("7", key.text)
    }
}
