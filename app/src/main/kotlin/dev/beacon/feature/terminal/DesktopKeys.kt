package dev.beacon.feature.terminal

import android.view.KeyEvent

/**
 * B17 · Android-keycode → desktop key mapping.
 *
 * The two desktop transports want different key encodings:
 *
 * - **frames** (native.py `Input`/`KEYS`): a DOM `code` string ("KeyA",
 *   "Enter", "ArrowLeft", …) mapped server-side to pyautogui key names. The
 *   server tracks modifier state from the ShiftLeft/ControlLeft/… key events,
 *   so uppercase letters work by sending the modifier keys around the letter.
 * - **VNC** (novnc rfb.js `sendKey`): an X11 keysym (novnc keysym.js) plus an
 *   XT scancode (xtscancodes.js). Beacon sends scancode 0 → a keysym event
 *   (msg-type 4), which every VNC server handles — a deliberate first-cut
 *   simplification (novnc also sends scancodes for layout-sensitive servers).
 *
 * PRINTABLE characters (letters/digits/punctuation) carry keysym 0 here: the
 * call site uses [KeyEvent.getUnicodeChar] (shift-aware) as the VNC keysym
 * instead, mirroring novnc reading `event.key`. The [domCode] is still needed
 * for the frames transport.
 *
 * Keysym values verified against novnc master core/input/keysym.js; DOM codes
 * against the W3C UI Events key values native.py's KEYS map understands.
 */
data class DesktopKey(val domCode: String?, val keysym: Int)

object DesktopKeys {

    /** Maps an Android [KeyEvent.getKeyCode] to its desktop encoding, or null
     *  when the key has no desktop equivalent (Back, Home, volume, …). */
    fun map(androidKeyCode: Int): DesktopKey? = when (androidKeyCode) {
        // ── Letters (keysym from unicodeChar at the call site) ──
        in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z ->
            DesktopKey("Key" + ('A' + (androidKeyCode - KeyEvent.KEYCODE_A)), 0)

        // ── Digits (keysym from unicodeChar) ──
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ->
            DesktopKey("Digit" + ('0' + (androidKeyCode - KeyEvent.KEYCODE_0)), 0)

        // ── Whitespace / editing ──
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> DesktopKey("Enter", 0xff0d) // XK_Return
        KeyEvent.KEYCODE_ESCAPE -> DesktopKey("Escape", 0xff1b) // XK_Escape
        KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_BACK -> DesktopKey("Backspace", 0xff08) // XK_BackSpace
        KeyEvent.KEYCODE_FORWARD_DEL -> DesktopKey("Delete", 0xffff) // XK_Delete
        KeyEvent.KEYCODE_TAB -> DesktopKey("Tab", 0xff09) // XK_Tab
        KeyEvent.KEYCODE_SPACE -> DesktopKey("Space", 0x20) // XK_space

        // ── Arrows ──
        KeyEvent.KEYCODE_DPAD_LEFT -> DesktopKey("ArrowLeft", 0xff51) // XK_Left
        KeyEvent.KEYCODE_DPAD_UP -> DesktopKey("ArrowUp", 0xff52) // XK_Up
        KeyEvent.KEYCODE_DPAD_RIGHT -> DesktopKey("ArrowRight", 0xff53) // XK_Right
        KeyEvent.KEYCODE_DPAD_DOWN -> DesktopKey("ArrowDown", 0xff54) // XK_Down

        // ── Modifiers ──
        KeyEvent.KEYCODE_SHIFT_LEFT -> DesktopKey("ShiftLeft", 0xffe1) // XK_Shift_L
        KeyEvent.KEYCODE_SHIFT_RIGHT -> DesktopKey("ShiftRight", 0xffe2) // XK_Shift_R
        KeyEvent.KEYCODE_CTRL_LEFT -> DesktopKey("ControlLeft", 0xffe3) // XK_Control_L
        KeyEvent.KEYCODE_CTRL_RIGHT -> DesktopKey("ControlRight", 0xffe4) // XK_Control_R
        KeyEvent.KEYCODE_ALT_LEFT -> DesktopKey("AltLeft", 0xffe9) // XK_Alt_L
        KeyEvent.KEYCODE_ALT_RIGHT -> DesktopKey("AltRight", 0xffea) // XK_Alt_R
        KeyEvent.KEYCODE_META_LEFT -> DesktopKey("MetaLeft", 0xffeb) // XK_Super_L
        KeyEvent.KEYCODE_META_RIGHT -> DesktopKey("MetaRight", 0xffec) // XK_Super_R
        KeyEvent.KEYCODE_CAPS_LOCK -> DesktopKey("CapsLock", 0xffe5) // XK_Caps_Lock
        KeyEvent.KEYCODE_NUM_LOCK -> DesktopKey("NumLock", 0xff7f) // XK_Num_Lock
        KeyEvent.KEYCODE_SCROLL_LOCK -> DesktopKey("ScrollLock", 0xff14) // XK_Scroll_Lock

        // ── Navigation ──
        KeyEvent.KEYCODE_MOVE_HOME -> DesktopKey("Home", 0xff50) // XK_Home
        KeyEvent.KEYCODE_MOVE_END -> DesktopKey("End", 0xff57) // XK_End
        KeyEvent.KEYCODE_PAGE_UP -> DesktopKey("PageUp", 0xff55) // XK_Prior
        KeyEvent.KEYCODE_PAGE_DOWN -> DesktopKey("PageDown", 0xff56) // XK_Next
        KeyEvent.KEYCODE_INSERT -> DesktopKey("Insert", 0xff63) // XK_Insert

        // ── Punctuation (keysym from unicodeChar) ──
        KeyEvent.KEYCODE_GRAVE -> DesktopKey("Backquote", 0)
        KeyEvent.KEYCODE_MINUS -> DesktopKey("Minus", 0)
        KeyEvent.KEYCODE_EQUALS -> DesktopKey("Equal", 0)
        KeyEvent.KEYCODE_LEFT_BRACKET -> DesktopKey("BracketLeft", 0)
        KeyEvent.KEYCODE_RIGHT_BRACKET -> DesktopKey("BracketRight", 0)
        KeyEvent.KEYCODE_BACKSLASH -> DesktopKey("Backslash", 0)
        KeyEvent.KEYCODE_SEMICOLON -> DesktopKey("Semicolon", 0)
        KeyEvent.KEYCODE_APOSTROPHE -> DesktopKey("Quote", 0)
        KeyEvent.KEYCODE_COMMA -> DesktopKey("Comma", 0)
        KeyEvent.KEYCODE_PERIOD -> DesktopKey("Period", 0)
        KeyEvent.KEYCODE_SLASH -> DesktopKey("Slash", 0)

        // ── Function keys ──
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 -> {
            val n = androidKeyCode - KeyEvent.KEYCODE_F1
            DesktopKey("F${n + 1}", 0xffbe + n) // XK_F1..XK_F12
        }

        else -> null
    }

    /**
     * Soft-keyboard fallback: derive a DOM `code` from a typed character when
     * the IME delivers [KeyEvent.getUnicodeChar] without a mappable keyCode.
     * Letters/digits/punctuation only; null for anything else (the VNC path
     * still works off the keysym). Mirrors the W3C code names native.py's KEYS
     * map understands.
     */
    fun domCodeForChar(c: Char): String? = when {
        c in 'a'..'z' -> "Key${c.uppercaseChar()}"
        c in 'A'..'Z' -> "Key$c"
        c in '0'..'9' -> "Digit$c"
        c == ' ' -> "Space"
        c == '\n' || c == '\r' -> "Enter"
        c == '\t' -> "Tab"
        c == '-' -> "Minus"
        c == '=' -> "Equal"
        c == '[' -> "BracketLeft"
        c == ']' -> "BracketRight"
        c == '\\' -> "Backslash"
        c == ';' -> "Semicolon"
        c == '\'' -> "Quote"
        c == ',' -> "Comma"
        c == '.' -> "Period"
        c == '/' -> "Slash"
        c == '`' -> "Backquote"
        else -> null
    }
}