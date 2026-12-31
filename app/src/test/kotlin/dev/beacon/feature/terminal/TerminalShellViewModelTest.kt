package dev.beacon.feature.terminal

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.beacon.core.api.MachinesApi
import dev.beacon.core.api.TerminalSession
import dev.beacon.core.network.machine.TerminalShellClient
import dev.beacon.core.network.machine.TerminalShellOutput
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class TerminalShellViewModelTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `session listener drives output input and close deletes once`() = runTest {
        val machines = mockk<MachinesApi>()
        val shell = mockk<TerminalShellClient>()
        var listener: TerminalShellClient.Listener? = null
        coEvery { machines.createTerminalSession("m-1") } returns TerminalSession("s-1")
        coEvery { machines.deleteTerminalSession(any(), any()) } returns true
        justRun { shell.close() }
        justRun { shell.resize(any(), any()) }
        justRun { shell.input(any<String>()) }
        justRun { shell.input(any<ByteArray>()) }
        coEvery {
            shell.connect(any(), any(), any(), any(), any(), any())
        } coAnswers {
            listener = arg(5)
            Unit
        }

        val vm = TerminalShellViewModel(machines, shell)
        vm.bind("m-1")
        assertEquals(TerminalShellViewModel.Phase.Connecting, vm.ui.value.phase)
        val current = listener ?: error("shell listener was not installed")
        current.onConnected()
        current.onOutput(TerminalShellOutput("héllo".toByteArray()))
        assertEquals(TerminalShellViewModel.Phase.Live, vm.ui.value.phase)
        assertEquals("héllo", vm.ui.value.output)

        vm.sendText("c")
        verify { shell.input("c") }
        vm.toggleCtrl()
        vm.sendText("c")
        verify { shell.input("\u0003") }

        vm.close()
        vm.close()
        coVerify(exactly = 1, timeout = 1_000) {
            machines.deleteTerminalSession("m-1", "s-1")
        }
        current.onConnected()
        assertEquals(TerminalShellViewModel.Phase.Closed, vm.ui.value.phase)
    }

    @Test
    fun `session creation failure is surfaced without opening a socket`() = runTest {
        val machines = mockk<MachinesApi>()
        val shell = mockk<TerminalShellClient>()
        coEvery { machines.createTerminalSession("m-1") } returns null
        justRun { shell.close() }
        justRun { shell.resize(any(), any()) }

        val vm = TerminalShellViewModel(machines, shell)
        vm.bind("m-1")

        assertEquals(TerminalShellViewModel.Phase.Error, vm.ui.value.phase)
        assertEquals("Could not create a terminal session.", vm.ui.value.error)
        coVerify(exactly = 0) { shell.connect(any(), any(), any(), any(), any(), any()) }
    }
}
