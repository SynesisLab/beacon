package dev.beacon.core.network.machine

import dev.beacon.core.api.MachinesApi
import io.mockk.coEvery
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Stateful client fixtures; the wire codec itself is covered separately. */
@OptIn(ExperimentalCoroutinesApi::class)
class TerminalShellClientTest {

    private class Fixture {
        val machines = mockk<MachinesApi>()
        val socket = mockk<MachineSocket>()
        val events = MutableSharedFlow<MachineSocketEvent>(replay = 16, extraBufferCapacity = 16)
        val authFrames = mutableListOf<MachineAuth.FirstMessage>()
        val outputs = mutableListOf<TerminalShellOutput>()
        val client: TerminalShellClient

        init {
            coEvery { machines.terminalSessionExists(any(), any()) } returns true
            coEvery { machines.terminalSocketUrl(any(), any()) } returns "ws://host/socket"
            everySocket()
            client = TerminalShellClient(machines, socket)
        }

        private fun everySocket() {
            io.mockk.every { socket.events } returns events
            io.mockk.every { socket.connect(any(), any()) } answers {
                authFrames += secondArg<MachineAuth.FirstMessage>()
                true
            }
            justRun { socket.send(any()) }
            justRun { socket.sendBytes(any()) }
            justRun { socket.disconnect() }
        }

        val listener = object : TerminalShellClient.Listener {
            override suspend fun onOutput(output: TerminalShellOutput) {
                outputs += output
            }
        }
    }

    @Test
    fun `binary output advances cursor and sends flow control ack`() = runTest {
        val fixture = Fixture()
        val connection = launch {
            fixture.client.connect("m-1", "session-1", listener = fixture.listener)
        }
        runCurrent()
        fixture.events.emit(MachineSocketEvent.Opened)
        fixture.events.emit(MachineSocketEvent.Text("""{"type":"flow_control"}"""))
        fixture.events.emit(MachineSocketEvent.Text("""{"type":"output","end":42}"""))
        fixture.events.emit(MachineSocketEvent.Binary(byteArrayOf(1, 2, 3)))
        runCurrent()

        assertEquals(42, fixture.client.cursor)
        assertTrue(fixture.client.flowControlled)
        assertEquals(1, fixture.outputs.size)
        assertTrue(fixture.outputs.single().bytes.contentEquals(byteArrayOf(1, 2, 3)))
        assertEquals(42, fixture.outputs.single().end)
        verify { fixture.socket.send("""{"type":"ack","cursor":42}""") }
        assertEquals(0, fixture.authFrames.single().resume?.cursor)
        assertTrue(fixture.authFrames.single().resume?.flowControl == true)
        assertTrue(fixture.authFrames.single().resume?.processInfo == true)

        fixture.client.close()
        connection.join()
    }

    @Test
    fun `chat confirmation completes binding and updates chat identity`() = runTest {
        val fixture = Fixture()
        val connection = launch {
            fixture.client.connect("m-1", "session-1", listener = fixture.listener)
        }
        runCurrent()
        fixture.events.emit(MachineSocketEvent.Opened)
        runCurrent()
        val binding = launch { fixture.client.bindChat("chat-9") }
        runCurrent()
        verify { fixture.socket.send("""{"type":"chat","chat_id":"chat-9"}""") }
        fixture.events.emit(
            MachineSocketEvent.Text("""{"type":"chat","chat_id":"chat-9"}"""),
        )
        binding.join()
        assertEquals("chat-9", fixture.client.chatId)

        fixture.client.close()
        connection.join()
    }
}
