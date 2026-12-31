package dev.beacon.feature.terminal

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * B17 · the Android-keycode → desktop key mapping (DesktopKeys). Table-driven
 * over every branch of [DesktopKeys.map] plus the soft-keyboard [domCodeForChar]
 * fallback. Keysym values verified against novnc master core/input/keysym.js;
 * DOM codes against the W3C UI Events key values native.py's KEYS map reads.
 */
class DesktopKeysTest {

    // ── Letters / digits (keysym 0 — the call site uses unicodeChar) ──────
    @Test
    fun `letters map to Key codes with keysym 0`() {
        assertEquals(DesktopKey("KeyA", 0), DesktopKeys.map(KeyEvent.KEYCODE_A))
        assertEquals(DesktopKey("KeyZ", 0), DesktopKeys.map(KeyEvent.KEYCODE_Z))
    }

    @Test
    fun `digits map to Digit codes with keysym 0`() {
        assertEquals(DesktopKey("Digit0", 0), DesktopKeys.map(KeyEvent.KEYCODE_0))
        assertEquals(DesktopKey("Digit9", 0), DesktopKeys.map(KeyEvent.KEYCODE_9))
    }

    // ── Whitespace / editing (keysym from novnc keysym.js) ────────────────
    @Test
    fun `editing keys carry their keysym`() {
        assertEquals(DesktopKey("Enter", 0xff0d), DesktopKeys.map(KeyEvent.KEYCODE_ENTER))
        assertEquals(DesktopKey("Enter", 0xff0d), DesktopKeys.map(KeyEvent.KEYCODE_NUMPAD_ENTER))
        assertEquals(DesktopKey("Escape", 0xff1b), DesktopKeys.map(KeyEvent.KEYCODE_ESCAPE))
        assertEquals(DesktopKey("Backspace", 0xff08), DesktopKeys.map(KeyEvent.KEYCODE_BACK))
        assertEquals(DesktopKey("Backspace", 0xff08), DesktopKeys.map(KeyEvent.KEYCODE_DEL))
        assertEquals(DesktopKey("Tab", 0xff09), DesktopKeys.map(KeyEvent.KEYCODE_TAB))
        assertEquals(DesktopKey("Space", 0x20), DesktopKeys.map(KeyEvent.KEYCODE_SPACE))
        assertEquals(DesktopKey("Delete", 0xffff), DesktopKeys.map(KeyEvent.KEYCODE_FORWARD_DEL))
    }

    // ── Arrows ────────────────────────────────────────────────────────────
    @Test
    fun `arrows map to Arrow codes`() {
        assertEquals(DesktopKey("ArrowLeft", 0xff51), DesktopKeys.map(KeyEvent.KEYCODE_DPAD_LEFT))
        assertEquals(DesktopKey("ArrowUp", 0xff52), DesktopKeys.map(KeyEvent.KEYCODE_DPAD_UP))
        assertEquals(DesktopKey("ArrowRight", 0xff53), DesktopKeys.map(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(DesktopKey("ArrowDown", 0xff54), DesktopKeys.map(KeyEvent.KEYCODE_DPAD_DOWN))
    }

    // ── Modifiers ─────────────────────────────────────────────────────────
    @Test
    fun `modifiers map to their left and right codes`() {
        assertEquals(DesktopKey("ShiftLeft", 0xffe1), DesktopKeys.map(KeyEvent.KEYCODE_SHIFT_LEFT))
        assertEquals(DesktopKey("ShiftRight", 0xffe2), DesktopKeys.map(KeyEvent.KEYCODE_SHIFT_RIGHT))
        assertEquals(DesktopKey("ControlLeft", 0xffe3), DesktopKeys.map(KeyEvent.KEYCODE_CTRL_LEFT))
        assertEquals(DesktopKey("AltLeft", 0xffe9), DesktopKeys.map(KeyEvent.KEYCODE_ALT_LEFT))
        assertEquals(DesktopKey("MetaLeft", 0xffeb), DesktopKeys.map(KeyEvent.KEYCODE_META_LEFT))
        assertEquals(DesktopKey("CapsLock", 0xffe5), DesktopKeys.map(KeyEvent.KEYCODE_CAPS_LOCK))
    }

    // ── Function keys ─────────────────────────────────────────────────────
    @Test
    fun `function keys map to F codes and keysyms`() {
        assertEquals(DesktopKey("F1", 0xffbe), DesktopKeys.map(KeyEvent.KEYCODE_F1))
        // XK_F12 = 0xffbe + 11 (novnc keysym.js: XK_F1..XK_F24 = 0xffbe..0xffd5).
        assertEquals(DesktopKey("F12", 0xffc9), DesktopKeys.map(KeyEvent.KEYCODE_F12))
    }

    // ── Unmapped ──────────────────────────────────────────────────────────
    @Test
    fun `unmapped keys return null`() {
        assertNull(DesktopKeys.map(KeyEvent.KEYCODE_VOLUME_UP))
        assertNull(DesktopKeys.map(KeyEvent.KEYCODE_MENU))
    }

    // ── Soft-keyboard fallback ────────────────────────────────────────────
    @Test
    fun `domCodeForChar derives codes from characters`() {
        assertEquals("KeyA", DesktopKeys.domCodeForChar('a'))
        assertEquals("KeyA", DesktopKeys.domCodeForChar('A'))
        assertEquals("Digit1", DesktopKeys.domCodeForChar('1'))
        assertEquals("Space", DesktopKeys.domCodeForChar(' '))
        assertEquals("Enter", DesktopKeys.domCodeForChar('\n'))
        assertEquals("Minus", DesktopKeys.domCodeForChar('-'))
        assertEquals("Slash", DesktopKeys.domCodeForChar('/'))
    }

    @Test
    fun `domCodeForChar returns null for unknown characters`() {
        assertNull(DesktopKeys.domCodeForChar('€'))
        assertNull(DesktopKeys.domCodeForChar('中'))
    }
}