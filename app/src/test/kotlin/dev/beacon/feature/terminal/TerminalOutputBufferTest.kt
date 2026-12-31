package dev.beacon.feature.terminal

import org.junit.Assert.assertEquals
import org.junit.Test

class TerminalOutputBufferTest {
    @Test
    fun `utf8 characters split across chunks are retained`() {
        val buffer = TerminalOutputBuffer()
        assertEquals("", buffer.append(byteArrayOf(0xE2.toByte())))
        assertEquals("", buffer.append(byteArrayOf(0x82.toByte())))
        assertEquals("€", buffer.append(byteArrayOf(0xAC.toByte())))
        assertEquals("€", buffer.snapshot())
    }

    @Test
    fun `ansi escapes are removed even when split across chunks`() {
        val buffer = TerminalOutputBuffer()
        buffer.append("\u001b".toByteArray())
        buffer.append("[31mred".toByteArray())
        assertEquals("red", buffer.snapshot())
        buffer.append("\u001b".toByteArray())
        buffer.append("[0m\n".toByteArray())
        assertEquals("red\n", buffer.snapshot())

        val osc = TerminalOutputBuffer()
        osc.append("\u001b]0;title\u0007visible".toByteArray())
        assertEquals("visible", osc.snapshot())
    }

    @Test
    fun `line endings backspace and bounds are deterministic`() {
        val buffer = TerminalOutputBuffer(maxChars = 12)
        buffer.append("a\r\nb\bc".toByteArray())
        assertEquals("a\nc", buffer.snapshot())
        buffer.append("123456789012345".toByteArray())
        assertEquals(12, buffer.snapshot().length)
        buffer.clear()
        assertEquals("", buffer.snapshot())
    }

    @Test
    fun `crlf split across chunks produces one newline`() {
        val buffer = TerminalOutputBuffer()
        buffer.append("a\r".toByteArray())
        assertEquals("a\n", buffer.snapshot())
        buffer.append("\nb".toByteArray())
        assertEquals("a\nb", buffer.snapshot())
    }

    @Test
    fun `text frames flush an incomplete binary sequence`() {
        val buffer = TerminalOutputBuffer()
        buffer.append(byteArrayOf(0xE2.toByte()))
        assertEquals("�ok", buffer.appendText("ok"))
    }
}
