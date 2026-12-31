package dev.beacon.feature.terminal

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction

/**
 * Incremental, bounded text rendering for shell output.
 *
 * Socket chunks are not required to end on a UTF-8 boundary. Incomplete trailing
 * bytes are retained until the next chunk. ANSI CSI/OSC/string escapes are
 * removed (including escapes split across chunks), while printable text, tabs,
 * newlines, and backspaces remain usable in a Compose Text view. This is a
 * text renderer, not a full xterm screen emulator: cursor-addressed redraws are
 * intentionally not emulated.
 */
class TerminalOutputBuffer(private val maxChars: Int = 100_000) {
    init { require(maxChars > 0) }

    private enum class EscapeMode { Ground, Escape, Csi, Osc, OscEscape, String, StringEscape }

    private val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var pendingBytes = ByteArray(0)
    private val visible = StringBuilder()
    private var escapeMode = EscapeMode.Ground
    private var skipLineFeed = false

    /** Append bytes and return the current bounded rendering. */
    @Synchronized
    fun append(bytes: ByteArray): String {
        if (bytes.isEmpty()) return visible.toString()
        val combined = pendingBytes + bytes
        val input = ByteBuffer.wrap(combined)
        val output = CharBuffer.allocate((combined.size * 2).coerceAtLeast(16))
        val decoded = StringBuilder()
        while (true) {
            val result = decoder.decode(input, output, false)
            if (result.isError) {
                // REPLACE should make this unreachable; fail closed rather than
                // retaining a decoder which can never make progress.
                decoder.reset()
                pendingBytes = ByteArray(0)
                appendDecoded("�")
                return visible.toString()
            }
            if (output.position() == output.capacity()) {
                output.flip()
                decoded.append(output)
                output.clear()
                continue
            }
            break
        }
        output.flip()
        decoded.append(output)
        pendingBytes = ByteArray(input.remaining())
        input.get(pendingBytes)
        appendDecoded(decoded.toString())
        return visible.toString()
    }

    /** Append an already decoded text frame, flushing any partial UTF-8 first. */
    @Synchronized
    fun appendText(text: String): String {
        if (pendingBytes.isNotEmpty()) {
            val partial = pendingBytes
            pendingBytes = ByteArray(0)
            decoder.reset()
            appendDecoded(String(partial, Charsets.UTF_8))
        }
        appendDecoded(text)
        return visible.toString()
    }

    fun snapshot(): String = synchronized(this) { visible.toString() }

    @Synchronized
    fun clear() {
        decoder.reset()
        pendingBytes = ByteArray(0)
        visible.clear()
        escapeMode = EscapeMode.Ground
        skipLineFeed = false
    }

    private fun appendDecoded(decoded: String) {
        val filtered = filterEscapes(decoded)
        for (char in filtered) {
            when {
                char == '\r' -> {
                    visible.append('\n')
                    skipLineFeed = true
                }
                char == '\n' -> {
                    if (skipLineFeed) skipLineFeed = false else visible.append('\n')
                }
                char == '\b' || char == '\u007f' -> {
                    skipLineFeed = false
                    if (visible.isNotEmpty() && visible.last() != '\n') {
                        visible.deleteCharAt(visible.lastIndex)
                    }
                }
                char == '\t' -> {
                    skipLineFeed = false
                    visible.append('\t')
                }
                char.code < 32 || char.code == 127 -> {
                    // Other C0 controls are not useful in a plain Text view.
                    skipLineFeed = false
                }
                else -> {
                    skipLineFeed = false
                    visible.append(char)
                }
            }
        }
        val excess = visible.length - maxChars
        if (excess > 0) visible.delete(0, excess)
    }

    /** Remove ANSI escape families without assuming they arrive in one chunk. */
    private fun filterEscapes(input: String): String {
        val out = StringBuilder(input.length)
        for (char in input) {
            when (escapeMode) {
                EscapeMode.Ground -> {
                    if (char == '\u001b') escapeMode = EscapeMode.Escape else out.append(char)
                }
                EscapeMode.Escape -> when (char) {
                    '\u001b' -> escapeMode = EscapeMode.Escape
                    '[' -> escapeMode = EscapeMode.Csi
                    ']' -> escapeMode = EscapeMode.Osc
                    'P', 'X', '^', '_' -> escapeMode = EscapeMode.String
                    else -> escapeMode = EscapeMode.Ground
                }
                EscapeMode.Csi -> if (char in '@'..'~') escapeMode = EscapeMode.Ground
                EscapeMode.Osc -> when (char) {
                    '\u0007' -> escapeMode = EscapeMode.Ground
                    '\u001b' -> escapeMode = EscapeMode.OscEscape
                }
                EscapeMode.OscEscape ->
                    escapeMode = if (char == '\\') EscapeMode.Ground else EscapeMode.Osc
                EscapeMode.String -> if (char == '\u001b') escapeMode = EscapeMode.StringEscape
                EscapeMode.StringEscape ->
                    escapeMode = if (char == '\\') EscapeMode.Ground else EscapeMode.String
            }
        }
        return out.toString()
    }
}
