package dev.beacon.feature.terminal

import android.view.KeyEvent

/** The small set of terminal keys which an Android keyboard cannot type directly. */
enum class TerminalShellKey(
    val sequence: String,
    val ctrlSequence: String? = null,
) {
    ENTER("\r"),
    ESCAPE("\u001b"),
    BACKSPACE("\u007f"),
    TAB("\t"),
    SPACE(" ", "\u0000"),
    ARROW_UP("\u001b[A", "\u001b[1;5A"),
    ARROW_DOWN("\u001b[B", "\u001b[1;5B"),
    ARROW_LEFT("\u001b[D", "\u001b[1;5D"),
    ARROW_RIGHT("\u001b[C", "\u001b[1;5C"),
    DELETE("\u001b[3~"),
    HOME("\u001b[H"),
    END("\u001b[F"),
    PAGE_UP("\u001b[5~"),
    PAGE_DOWN("\u001b[6~"),
    INSERT("\u001b[2~"),
    F1("\u001bOP"),
    F2("\u001bOQ"),
    F3("\u001bOR"),
    F4("\u001bOS"),
    F5("\u001b[15~"),
    F6("\u001b[17~"),
    F7("\u001b[18~"),
    F8("\u001b[19~"),
    F9("\u001b[20~"),
    F10("\u001b[21~"),
    F11("\u001b[23~"),
    F12("\u001b[24~"),
}

/** Pure Android-keycode and soft-keyboard input helpers. */
object TerminalShellKeys {
    fun fromAndroidKeyCode(keyCode: Int): TerminalShellKey? = when (keyCode) {
        KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> TerminalShellKey.ENTER
        KeyEvent.KEYCODE_ESCAPE -> TerminalShellKey.ESCAPE
        KeyEvent.KEYCODE_DEL -> TerminalShellKey.BACKSPACE
        KeyEvent.KEYCODE_FORWARD_DEL -> TerminalShellKey.DELETE
        KeyEvent.KEYCODE_TAB -> TerminalShellKey.TAB
        KeyEvent.KEYCODE_SPACE -> TerminalShellKey.SPACE
        KeyEvent.KEYCODE_DPAD_UP -> TerminalShellKey.ARROW_UP
        KeyEvent.KEYCODE_DPAD_DOWN -> TerminalShellKey.ARROW_DOWN
        KeyEvent.KEYCODE_DPAD_LEFT -> TerminalShellKey.ARROW_LEFT
        KeyEvent.KEYCODE_DPAD_RIGHT -> TerminalShellKey.ARROW_RIGHT
        KeyEvent.KEYCODE_MOVE_HOME -> TerminalShellKey.HOME
        KeyEvent.KEYCODE_MOVE_END -> TerminalShellKey.END
        KeyEvent.KEYCODE_PAGE_UP -> TerminalShellKey.PAGE_UP
        KeyEvent.KEYCODE_PAGE_DOWN -> TerminalShellKey.PAGE_DOWN
        KeyEvent.KEYCODE_INSERT -> TerminalShellKey.INSERT
        in KeyEvent.KEYCODE_F1..KeyEvent.KEYCODE_F12 ->
            TerminalShellKey.valueOf("F${keyCode - KeyEvent.KEYCODE_F1 + 1}")
        else -> null
    }

    fun sequence(key: TerminalShellKey, ctrl: Boolean = false): String =
        if (ctrl) key.ctrlSequence ?: key.sequence else key.sequence

    /** XTerminal's withCtrl: Ctrl+Space is NUL and Ctrl+letter is 1..26. */
    fun withCtrl(char: Char): String {
        if (char == ' ') return "\u0000"
        val code = char.uppercaseChar().code
        return if (code in 64..95) (code - 64).toChar().toString() else char.toString()
    }

    fun backspace(count: Int = 1): String = "\u007f".repeat(count.coerceAtLeast(0))
}

/** One IME edit, expressed as code-point deletions followed by inserted text. */
data class TerminalShellEdit(val deletedCodePoints: Int, val inserted: String) {
    val isEmpty: Boolean get() = deletedCodePoints == 0 && inserted.isEmpty()
}

/** Diff an IME draft without assuming append-only input (backspace/replacement included). */
fun terminalShellEdit(old: String, new: String): TerminalShellEdit {
    if (old == new) return TerminalShellEdit(0, "")
    var prefix = 0
    while (prefix < old.length && prefix < new.length && old[prefix] == new[prefix]) prefix++
    var suffix = 0
    while (
        suffix < old.length - prefix && suffix < new.length - prefix &&
        old[old.length - 1 - suffix] == new[new.length - 1 - suffix]
    ) suffix++
    val removed = old.substring(prefix, old.length - suffix)
    val inserted = new.substring(prefix, new.length - suffix)
    return TerminalShellEdit(removed.codePointCount(0, removed.length), inserted)
}

/**
 * One draft shared by IME and direct shell input. Direct keys change the
 * draft just as the shell changes its input line; otherwise the next IME
 * diff would be calculated against stale text and delete the wrong suffix.
 */
class TerminalShellDraftController {
    var value: String = ""
        private set

    fun ime(next: String): TerminalShellEdit {
        val edit = terminalShellEdit(value, next)
        // Keep the transparent field bounded without feeding a truncated
        // value into the next diff.
        value = if (next.length > 512) "" else next
        return edit
    }

    fun directBackspace(count: Int = 1): Int {
        val requested = count.coerceAtLeast(0)
        val codePoints = value.codePointCount(0, value.length)
        val keep = (codePoints - requested).coerceAtLeast(0)
        value = value.substring(0, value.offsetByCodePoints(0, keep))
        return (codePoints - keep).coerceAtLeast(0)
    }

    fun directText(text: String) {
        if (text.isEmpty()) return
        value = (value + text).let { if (it.length > 512) "" else it }
    }

    fun directKey(key: TerminalShellKey) {
        when (key) {
            TerminalShellKey.BACKSPACE -> directBackspace()
            TerminalShellKey.SPACE -> directText(" ")
            // Enter, navigation, completion, and delete do not have a
            // reliable append-only representation in the IME field.
            else -> value = ""
        }
    }

    fun reset() {
        value = ""
    }
}
