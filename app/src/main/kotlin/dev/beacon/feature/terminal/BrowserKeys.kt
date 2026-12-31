package dev.beacon.feature.terminal

import android.view.KeyEvent

/**
 * The Chrome transport's keyboard projection. Android key codes are not
 * Windows virtual-key codes, and the DOM `key`/`text` values are not the DOM
 * `code`: keep all three mappings explicit instead of forwarding
 * [KeyEvent.getKeyCode] to the server.
 *
 * Proof: open-webui ChromeBrowser.svelte:156-191 sends `key`, `code`,
 * `windowsVirtualKeyCode`, `modifiers`, optional editing `commands`, and a
 * one-character `text` only for an unmodified keyDown (Enter becomes `\r`).
 */
data class BrowserKey(
    val key: String,
    val code: String?,
    val windowsVK: Int,
    val text: String? = null,
    val commands: List<String> = emptyList(),
    /** Ctrl/Meta+V is handled by the remote browser, not forwarded as a key. */
    val suppress: Boolean = false,
)

object BrowserKeys {
    private const val CTRL_OR_META = 2 or 4

    fun fromAndroid(
        androidKeyCode: Int,
        unicodeChar: Int,
        modifiers: Int,
        down: Boolean,
    ): BrowserKey? {
        val base = DesktopKeys.map(androidKeyCode)
        val code = base?.domCode
            ?: DesktopKeys.domCodeForChar(unicodeChar.toChar()).takeIf { unicodeChar != 0 }
        val key = domKey(androidKeyCode, unicodeChar, modifiers, base?.domCode)
            ?: return null

        // ChromeBrowser.svelte:169 leaves paste to the remote editing surface.
        if (key.equals("v", ignoreCase = true) && modifiers and CTRL_OR_META != 0) {
            return BrowserKey(key = key, code = code, windowsVK = windowsVK(androidKeyCode, unicodeChar), suppress = true)
        }

        val text = if (down && modifiers and CTRL_OR_META == 0) {
            when (key) {
                "Enter" -> "\r"
                else -> key.takeIf { it.length == 1 }
            }
        } else {
            null
        }
        return BrowserKey(
            key = key,
            code = code,
            windowsVK = windowsVK(androidKeyCode, unicodeChar),
            text = text,
            commands = editingCommands(key, modifiers),
        )
    }

    private fun editingCommands(key: String, modifiers: Int): List<String> {
        if (modifiers and CTRL_OR_META == 0) return emptyList()
        return when (key.lowercase()) {
            "a" -> listOf("selectAll")
            "c" -> listOf("copy")
            "x" -> listOf("cut")
            "z" -> listOf(if (modifiers and 8 != 0) "redo" else "undo")
            else -> emptyList()
        }
    }

    private fun domKey(
        androidKeyCode: Int,
        unicodeChar: Int,
        modifiers: Int,
        code: String?,
    ): String? {
        if (unicodeChar != 0) {
            val c = unicodeChar.toChar()
            return when (c) {
                '\n', '\r' -> "Enter"
                '\t' -> "Tab"
                else -> c.toString()
            }
        }
        return when (androidKeyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> "Enter"
            KeyEvent.KEYCODE_SPACE -> " "
            KeyEvent.KEYCODE_ESCAPE -> "Escape"
            KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_BACK -> "Backspace"
            KeyEvent.KEYCODE_FORWARD_DEL -> "Delete"
            KeyEvent.KEYCODE_TAB -> "Tab"
            KeyEvent.KEYCODE_DPAD_LEFT -> "ArrowLeft"
            KeyEvent.KEYCODE_DPAD_UP -> "ArrowUp"
            KeyEvent.KEYCODE_DPAD_RIGHT -> "ArrowRight"
            KeyEvent.KEYCODE_DPAD_DOWN -> "ArrowDown"
            KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> "Shift"
            KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> "Control"
            KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> "Alt"
            KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT -> "Meta"
            in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> {
                val c = 'A' + (androidKeyCode - KeyEvent.KEYCODE_A)
                if (modifiers and 8 != 0) c.toString() else c.lowercaseChar().toString()
            }
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ->
                ('0' + (androidKeyCode - KeyEvent.KEYCODE_0)).toString()
            in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 ->
                "F${androidKeyCode - KeyEvent.KEYCODE_F1 + 1}"
            else -> when (code) {
                "CapsLock" -> "CapsLock"
                "NumLock" -> "NumLock"
                "ScrollLock" -> "ScrollLock"
                "Home" -> "Home"
                "End" -> "End"
                "PageUp" -> "PageUp"
                "PageDown" -> "PageDown"
                "Insert" -> "Insert"
                "Backquote" -> "`"
                "Minus" -> "-"
                "Equal" -> "="
                "BracketLeft" -> "["
                "BracketRight" -> "]"
                "Backslash" -> "\\"
                "Semicolon" -> ";"
                "Quote" -> "'"
                "Comma" -> ","
                "Period" -> "."
                "Slash" -> "/"
                else -> null
            }
        }
    }

    /** Windows virtual-key codes used by ChromeBrowser.svelte's `keyCode`. */
    private fun windowsVK(androidKeyCode: Int, unicodeChar: Int): Int = when (androidKeyCode) {
        in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z -> 0x41 + androidKeyCode - KeyEvent.KEYCODE_A
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> 0x30 + androidKeyCode - KeyEvent.KEYCODE_0
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> 0x0D
        KeyEvent.KEYCODE_ESCAPE -> 0x1B
        KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_BACK -> 0x08
        KeyEvent.KEYCODE_FORWARD_DEL -> 0x2E
        KeyEvent.KEYCODE_TAB -> 0x09
        KeyEvent.KEYCODE_SPACE -> 0x20
        KeyEvent.KEYCODE_DPAD_LEFT -> 0x25
        KeyEvent.KEYCODE_DPAD_UP -> 0x26
        KeyEvent.KEYCODE_DPAD_RIGHT -> 0x27
        KeyEvent.KEYCODE_DPAD_DOWN -> 0x28
        KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> 0x10
        KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> 0x11
        KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> 0x12
        KeyEvent.KEYCODE_META_LEFT -> 0x5B
        KeyEvent.KEYCODE_META_RIGHT -> 0x5C
        KeyEvent.KEYCODE_CAPS_LOCK -> 0x14
        KeyEvent.KEYCODE_NUM_LOCK -> 0x90
        KeyEvent.KEYCODE_SCROLL_LOCK -> 0x91
        KeyEvent.KEYCODE_MOVE_HOME -> 0x24
        KeyEvent.KEYCODE_MOVE_END -> 0x23
        KeyEvent.KEYCODE_PAGE_UP -> 0x21
        KeyEvent.KEYCODE_PAGE_DOWN -> 0x22
        KeyEvent.KEYCODE_INSERT -> 0x2D
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> 0x70 + androidKeyCode - KeyEvent.KEYCODE_F1
        KeyEvent.KEYCODE_GRAVE -> 0xC0
        KeyEvent.KEYCODE_MINUS -> 0xBD
        KeyEvent.KEYCODE_EQUALS -> 0xBB
        KeyEvent.KEYCODE_LEFT_BRACKET -> 0xDB
        KeyEvent.KEYCODE_RIGHT_BRACKET -> 0xDD
        KeyEvent.KEYCODE_BACKSLASH -> 0xDC
        KeyEvent.KEYCODE_SEMICOLON -> 0xBA
        KeyEvent.KEYCODE_APOSTROPHE -> 0xDE
        KeyEvent.KEYCODE_COMMA -> 0xBC
        KeyEvent.KEYCODE_PERIOD -> 0xBE
        KeyEvent.KEYCODE_SLASH -> 0xBF
        else -> when (unicodeChar.toChar().uppercaseChar()) {
            in 'A'..'Z' -> 0x41 + (unicodeChar.toChar().uppercaseChar().code - 'A'.code)
            in '0'..'9' -> 0x30 + (unicodeChar.toChar().code - '0'.code)
            else -> 0
        }
    }
}
