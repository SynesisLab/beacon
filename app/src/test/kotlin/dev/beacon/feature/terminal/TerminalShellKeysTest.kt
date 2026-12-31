package dev.beacon.feature.terminal

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TerminalShellKeysTest {
    @Test
    fun `android special keys use terminal byte sequences`() {
        val cases = listOf(
            KeyEvent.KEYCODE_ENTER to TerminalShellKey.ENTER,
            KeyEvent.KEYCODE_ESCAPE to TerminalShellKey.ESCAPE,
            KeyEvent.KEYCODE_DEL to TerminalShellKey.BACKSPACE,
            KeyEvent.KEYCODE_FORWARD_DEL to TerminalShellKey.DELETE,
            KeyEvent.KEYCODE_TAB to TerminalShellKey.TAB,
            KeyEvent.KEYCODE_DPAD_UP to TerminalShellKey.ARROW_UP,
            KeyEvent.KEYCODE_DPAD_DOWN to TerminalShellKey.ARROW_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT to TerminalShellKey.ARROW_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT to TerminalShellKey.ARROW_RIGHT,
            KeyEvent.KEYCODE_F5 to TerminalShellKey.F5,
        )
        for ((androidKey, terminalKey) in cases) {
            assertEquals(terminalKey, TerminalShellKeys.fromAndroidKeyCode(androidKey))
        }
        assertEquals("\r", TerminalShellKeys.sequence(TerminalShellKey.ENTER))
        assertEquals("\u001b[A", TerminalShellKeys.sequence(TerminalShellKey.ARROW_UP))
        assertEquals("\u001b[1;5A", TerminalShellKeys.sequence(TerminalShellKey.ARROW_UP, ctrl = true))
        assertNull(TerminalShellKeys.fromAndroidKeyCode(KeyEvent.KEYCODE_BACK))
    }

    @Test
    fun `ctrl characters match xterm withCtrl`() {
        assertEquals("\u0003", TerminalShellKeys.withCtrl('c'))
        assertEquals("\u0003", TerminalShellKeys.withCtrl('C'))
        assertEquals("\u0000", TerminalShellKeys.withCtrl(' '))
        assertEquals("\u001b", TerminalShellKeys.withCtrl('['))
        assertEquals("é", TerminalShellKeys.withCtrl('é'))
        assertEquals("\u0000", TerminalShellKeys.sequence(TerminalShellKey.SPACE, ctrl = true))
    }

    @Test
    fun `direct keys keep the next IME diff synchronized`() {
        val input = TerminalShellDraftController()
        assertEquals(TerminalShellEdit(0, "abc"), input.ime("abc"))
        input.directKey(TerminalShellKey.BACKSPACE)
        assertEquals("ab", input.value)
        assertEquals(TerminalShellEdit(0, "cd"), input.ime("abcd"))

        input.reset()
        input.ime("abc")
        input.directKey(TerminalShellKey.ENTER)
        assertEquals("", input.value)
        assertEquals(TerminalShellEdit(0, "x"), input.ime("x"))

        input.reset()
        input.ime("a😀")
        input.directBackspace()
        assertEquals("a", input.value)
        input.directText("!")
        assertEquals("a!", input.value)
    }

    @Test
    fun `IME diff covers append backspace replacement and unicode`() {
        val cases = listOf(
            Triple("", "ls", TerminalShellEdit(0, "ls")),
            Triple("ls", "l", TerminalShellEdit(1, "")),
            Triple("abc", "axc", TerminalShellEdit(1, "x")),
            Triple("a😀", "a", TerminalShellEdit(1, "")),
            Triple("same", "same", TerminalShellEdit(0, "")),
        )
        for ((old, new, expected) in cases) {
            assertEquals(expected, terminalShellEdit(old, new))
        }
        assertEquals("\u007f\u007f", TerminalShellKeys.backspace(2))
        assertEquals("", TerminalShellKeys.backspace(0))
    }
}
