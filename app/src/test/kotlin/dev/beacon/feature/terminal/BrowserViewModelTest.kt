package dev.beacon.feature.terminal

import androidx.lifecycle.viewModelScope
import dev.beacon.core.api.BrowserSession
import dev.beacon.core.api.MachinesApi
import dev.beacon.core.network.machine.MachineAuth
import dev.beacon.core.network.machine.MachineSocket
import dev.beacon.core.network.machine.MachineSocketEvent
import dev.beacon.core.network.machine.MachineSocketState
import io.mockk.coEvery
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import javax.inject.Provider

/** Browser connection lifecycle regressions: failed attempts and timeouts. */
@OptIn(ExperimentalCoroutinesApi::class)
class BrowserViewModelTest {

    private val session = BrowserSession(
        id = "browser-1",
        token = "token-1",
        url = "https://example.com",
        mode = "chrome",
        chrome_available = true,
    )

    private fun harness(connectResult: Boolean): Triple<BrowserViewModel, MachineSocket, MutableSharedFlow<MachineSocketEvent>> {
        val machines = mockk<MachinesApi>()
        val socket = mockk<MachineSocket>()
        val events = MutableSharedFlow<MachineSocketEvent>(extraBufferCapacity = 16)
        coEvery { machines.createBrowserSession("machine-1") } returns session
        coEvery { machines.browserViewUrl("machine-1", session) } returns "https://host/view"
        every { socket.connect(any(), any()) } returns connectResult
        every { socket.events } returns events
        every { socket.state } returns MutableStateFlow(MachineSocketState.Idle)
        justRun { socket.disconnect() }
        val vm = BrowserViewModel(
            machines,
            Json { ignoreUnknownKeys = true },
            Provider { socket },
        )
        return Triple(vm, socket, events)
    }

    @Test
    fun `failed connect attempts count toward the three attempt cap`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val (vm, socket, _) = harness(connectResult = false)
        try {
            vm.bind("machine-1")
            runCurrent()
            verify(exactly = 1) { socket.connect(any(), any()) }
            assertEquals(BrowserViewModel.Phase.Connecting, vm.ui.value.phase)

            advanceTimeBy(1_000)
            runCurrent()
            verify(exactly = 2) { socket.connect(any(), any()) }

            advanceTimeBy(2_000)
            runCurrent()
            verify(exactly = 3) { socket.connect(any(), any()) }
            assertEquals(BrowserViewModel.Phase.Error, vm.ui.value.phase)
            assertEquals("Chrome connection failed.", vm.ui.value.error)

            advanceTimeBy(10_000)
            runCurrent()
            verify(exactly = 3) { socket.connect(any(), any()) }
        } finally {
            vm.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `reconnect gets a fresh timeout after a previously connected attempt`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val (vm, socket, events) = harness(connectResult = true)
        try {
            vm.bind("machine-1")
            runCurrent()
            verify(exactly = 1) { socket.connect(any(), any()) }

            // A state message marks the first attempt live and cancels its
            // timeout. Closing it starts the reconnect sequence.
            events.emit(
                MachineSocketEvent.Text(
                    """{"type":"state","url":"https://example.com","transport":"frames"}""",
                ),
            )
            runCurrent()
            assertEquals(BrowserViewModel.Phase.Live, vm.ui.value.phase)
            events.emit(MachineSocketEvent.Closed(1006, "dropped"))
            runCurrent()

            advanceTimeBy(1_000)
            runCurrent()
            verify(exactly = 2) { socket.connect(any(), any()) }

            // The second attempt must get its own 15 s window even though the
            // first attempt previously reached Live.
            advanceTimeBy(14_999)
            runCurrent()
            verify(exactly = 2) { socket.connect(any(), any()) }
            advanceTimeBy(1)
            runCurrent()
            verify(exactly = 2) { socket.connect(any(), any()) }

            // The second timeout is a failed attempt too: back off for 2 s,
            // then make the third and final attempt.
            advanceTimeBy(2_000)
            runCurrent()
            verify(exactly = 3) { socket.connect(any(), any()) }
            advanceTimeBy(15_000)
            runCurrent()
            assertEquals(BrowserViewModel.Phase.Error, vm.ui.value.phase)
            verify(exactly = 3) { socket.connect(any(), any()) }
        } finally {
            vm.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `chrome key payload carries DOM values text and editing commands`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val (vm, socket, _) = harness(connectResult = true)
        val sent = mutableListOf<String>()
        every { socket.send(any()) } answers { sent += firstArg<String>() }
        try {
            vm.sendKey(
                BrowserViewModel.KeyInput(
                    domCode = "KeyC",
                    keysym = 0,
                    unicodeChar = 'c'.code,
                    windowsVK = 0x43,
                    modifiers = 2,
                    down = true,
                    key = "c",
                    commands = listOf("copy"),
                ),
            )
            vm.sendKey(
                BrowserViewModel.KeyInput(
                    domCode = "Enter",
                    keysym = 0xff0d,
                    unicodeChar = '\r'.code,
                    windowsVK = 0x0D,
                    modifiers = 0,
                    down = true,
                    key = "Enter",
                    text = "\r",
                ),
            )

            val copy = Json.parseToJsonElement(sent[0]) as kotlinx.serialization.json.JsonObject
            assertEquals("c", (copy["key"] as kotlinx.serialization.json.JsonPrimitive).content)
            assertEquals("KeyC", (copy["code"] as kotlinx.serialization.json.JsonPrimitive).content)
            assertEquals(0x43, (copy["windowsVirtualKeyCode"] as kotlinx.serialization.json.JsonPrimitive).content.toInt())
            assertEquals("copy", ((copy["commands"] as kotlinx.serialization.json.JsonArray)[0] as kotlinx.serialization.json.JsonPrimitive).content)
            assertFalse(copy.containsKey("text"))

            val enter = Json.parseToJsonElement(sent[1]) as kotlinx.serialization.json.JsonObject
            assertEquals("\r", (enter["text"] as kotlinx.serialization.json.JsonPrimitive).content)
            assertEquals(0x0D, (enter["windowsVirtualKeyCode"] as kotlinx.serialization.json.JsonPrimitive).content.toInt())
        } finally {
            vm.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun `retry delays double and stay capped`() {
        assertEquals(1_000, BrowserViewModel.retryDelayMs(1))
        assertEquals(2_000, BrowserViewModel.retryDelayMs(2))
        assertEquals(4_000, BrowserViewModel.retryDelayMs(3))
        assertEquals(10_000, BrowserViewModel.retryDelayMs(20))
    }
}
