package dev.beacon.core.network.machine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure fixtures for the XTerminal text/control protocol (no Android or socket). */
class TerminalShellProtocolTest {

    @Test
    fun `plain malformed and unknown JSON frames remain terminal output`() {
        val inputs = listOf(
            "prompt$ ",
            "{not json",
            "[1,2,3]",
            """{"type":"future_control","value":1}""",
            """{"value":1}""",
        )
        for (input in inputs) {
            val frame = TerminalShellProtocol.parseText(input)
            assertTrue(frame is TerminalShellFrame.Text)
            assertEquals(input, (frame as TerminalShellFrame.Text).text)
        }
    }

    @Test
    fun `process control requires a string name`() {
        assertEquals(
            TerminalShellFrame.Process("bash"),
            TerminalShellProtocol.parseText("""{"type":"process","name":"bash"}"""),
        )
        assertNull(TerminalShellProtocol.parseText("""{"type":"process"}"""))
        assertNull(TerminalShellProtocol.parseText("""{"type":"process","name":4}"""))
    }

    @Test
    fun `flow control and output metadata are recognized`() {
        assertEquals(
            TerminalShellFrame.FlowControl,
            TerminalShellProtocol.parseText("""{"type":"flow_control"}"""),
        )
        assertEquals(
            TerminalShellFrame.Output(end = 42, truncated = true),
            TerminalShellProtocol.parseText("""{"type":"output","end":42,"truncated":true}"""),
        )
        assertEquals(
            TerminalShellFrame.Output(end = null, truncated = false),
            TerminalShellProtocol.parseText("""{"type":"output"}"""),
        )
        assertEquals(
            TerminalShellFrame.Output(end = null, truncated = false),
            TerminalShellProtocol.parseText("""{"type":"output","end":"42","truncated":"true"}"""),
        )
    }

    @Test
    fun `chat confirmation and error are decoded without becoming output`() {
        assertEquals(
            TerminalShellFrame.Chat(chatId = "chat-9", error = null),
            TerminalShellProtocol.parseText("""{"type":"chat","chat_id":"chat-9"}"""),
        )
        assertEquals(
            TerminalShellFrame.Chat(chatId = null, error = "denied"),
            TerminalShellProtocol.parseText("""{"type":"chat","error":"denied"}"""),
        )
    }

    @Test
    fun `outbound control JSON uses the web field names`() {
        assertEquals("""{"type":"resize","cols":80,"rows":24}""", TerminalShellProtocol.resize(80, 24))
        assertEquals("""{"type":"ack","cursor":42}""", TerminalShellProtocol.ack(42))
        assertEquals("""{"type":"ping"}""", TerminalShellProtocol.ping())
        assertEquals("""{"type":"chat","chat_id":"chat-9"}""", TerminalShellProtocol.chat("chat-9"))
    }

    @Test
    fun `text and binary output helpers preserve bytes`() {
        val text = TerminalShellProtocol.textOutput("héllo")
        assertEquals("héllo", text.bytes.toString(Charsets.UTF_8))
        assertNull(text.end)
        assertEquals(
            TerminalShellProtocol.TRUNCATION_NOTICE,
            TerminalShellProtocol.truncationNotice().bytes.toString(Charsets.UTF_8),
        )
        val input = TerminalShellProtocol.inputBytes("a\u0000é")
        assertEquals("a\u0000é", input.toString(Charsets.UTF_8))
    }

    @Test
    fun `close policy matches XTerminal terminal and retry cases`() {
        val terminal = listOf(1000, 4001, 4003, 4004)
        val retry = listOf(null, 1011, 4002, 4005, 1013)
        for (code in terminal) assertFalse(TerminalShellProtocol.shouldReconnect(code))
        for (code in retry) assertTrue(TerminalShellProtocol.shouldReconnect(code))
    }

    @Test
    fun `reconnect delay doubles and caps at ten seconds`() {
        assertEquals(2_000L, TerminalShellProtocol.nextReconnectDelay(1_000L))
        assertEquals(4_000L, TerminalShellProtocol.nextReconnectDelay(2_000L))
        assertEquals(8_000L, TerminalShellProtocol.nextReconnectDelay(4_000L))
        assertEquals(10_000L, TerminalShellProtocol.nextReconnectDelay(8_000L))
        assertEquals(10_000L, TerminalShellProtocol.nextReconnectDelay(10_000L))
    }
}
