package dev.beacon.feature.terminal

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.beacon.core.api.MachinesApi
import dev.beacon.core.network.machine.TerminalShellClient
import dev.beacon.core.network.machine.TerminalShellOutput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/** UI/lifecycle owner for one Open Terminal shell session. */
@HiltViewModel
class TerminalShellViewModel @Inject constructor(
    private val machines: MachinesApi,
    private val shell: TerminalShellClient,
) : ViewModel() {
    enum class Phase { Loading, Connecting, Live, Reconnecting, Error, Closed }

    data class TerminalShellUi(
        val phase: Phase = Phase.Loading,
        val sessionId: String? = null,
        val processName: String = "Shell",
        val output: String = "",
        val status: String? = null,
        val error: String? = null,
        val ctrlHeld: Boolean = false,
    )

    private val _ui = MutableStateFlow(TerminalShellUi())
    val ui: StateFlow<TerminalShellUi> = _ui.asStateFlow()

    private val outputBuffer = TerminalOutputBuffer()
    private var machineId: String? = null
    private var sessionId: String? = null
    private var generation = 0
    private var connectionJob: Job? = null
    private var closed = false

    /** Called by the screen with the route's machine id. */
    fun bind(machineId: String) {
        if (this.machineId == machineId && !closed) return
        if (this.machineId != null) close()
        this.machineId = machineId
        closed = false
        sessionId = null
        outputBuffer.clear()
        val myGeneration = ++generation
        _ui.value = TerminalShellUi(phase = Phase.Loading)
        start(machineId, myGeneration)
    }

    private fun start(id: String, myGeneration: Int) {
        connectionJob?.cancel()
        connectionJob = null
        shell.close()
        // The screen sends its measured size as soon as it is laid out. This
        // default is replayed by TerminalShellClient if open happens first.
        shell.resize(80, 24)
        connectionJob = viewModelScope.launch {
            val created = try {
                machines.createTerminalSession(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isCurrent(id, myGeneration)) {
                    _ui.value = _ui.value.copy(
                        phase = Phase.Error,
                        error = e.message ?: "Could not create a terminal session.",
                        status = null,
                    )
                }
                return@launch
            }
            if (!isCurrent(id, myGeneration)) return@launch
            if (created == null) {
                _ui.value = _ui.value.copy(
                    phase = Phase.Error,
                    error = "Could not create a terminal session.",
                    status = null,
                )
                return@launch
            }
            sessionId = created.id
            _ui.value = _ui.value.copy(
                phase = Phase.Connecting,
                sessionId = created.id,
                status = "Connecting…",
                error = null,
            )
            try {
                shell.connect(
                    machineId = id,
                    sessionId = created.id,
                    chatId = "",
                    instanceUserId = null,
                    modelId = null,
                    listener = ShellListener(id, myGeneration),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isCurrent(id, myGeneration)) {
                    _ui.value = _ui.value.copy(
                        phase = Phase.Error,
                        error = e.message ?: "Terminal connection failed.",
                        status = null,
                    )
                }
            }
        }
    }

    private inner class ShellListener(
        private val id: String,
        private val myGeneration: Int,
    ) : TerminalShellClient.Listener {
        override fun onConnected() {
            if (!isCurrent(id, myGeneration)) return
            _ui.value = _ui.value.copy(
                phase = Phase.Live,
                status = null,
                error = null,
            )
        }

        override fun onProcess(name: String) {
            if (!isCurrent(id, myGeneration)) return
            _ui.value = _ui.value.copy(processName = name.ifBlank { "Shell" })
        }

        override suspend fun onOutput(output: TerminalShellOutput) {
            if (!isCurrent(id, myGeneration)) return
            val rendered = outputBuffer.append(output.bytes)
            _ui.value = _ui.value.copy(output = rendered)
        }

        override fun onReconnecting(delayMs: Long) {
            if (!isCurrent(id, myGeneration)) return
            _ui.value = _ui.value.copy(
                phase = Phase.Reconnecting,
                status = "Connection interrupted. Reconnecting in ${delayMs / 1000}s…",
                error = null,
            )
        }

        override fun onDisconnected(code: Int?, reason: String?) {
            if (!isCurrent(id, myGeneration)) return
            _ui.value = _ui.value.copy(
                phase = Phase.Reconnecting,
                status = "Connection interrupted. Reconnecting…",
                error = null,
            )
        }

        override fun onUnavailable(message: String, status: Int?) {
            if (!isCurrent(id, myGeneration)) return
            _ui.value = _ui.value.copy(
                phase = Phase.Error,
                status = null,
                error = message,
                ctrlHeld = false,
            )
        }
    }

    private fun isCurrent(id: String, myGeneration: Int): Boolean =
        !closed && generation == myGeneration && machineId == id

    /** Send UTF-8 text; an active touch Ctrl modifier applies to one character. */
    fun sendText(text: String, ctrl: Boolean = false) {
        if (text.isEmpty() || _ui.value.phase != Phase.Live) return
        val useCtrl = ctrl || _ui.value.ctrlHeld
        val payload = if (useCtrl && text.length == 1) {
            TerminalShellKeys.withCtrl(text[0])
        } else {
            text
        }
        if (useCtrl) _ui.value = _ui.value.copy(ctrlHeld = false)
        shell.input(payload)
    }

    fun sendKey(key: TerminalShellKey, ctrl: Boolean = false) {
        if (_ui.value.phase != Phase.Live) return
        val useCtrl = ctrl || _ui.value.ctrlHeld
        if (useCtrl) _ui.value = _ui.value.copy(ctrlHeld = false)
        shell.input(TerminalShellKeys.sequence(key, useCtrl))
    }

    fun backspace(count: Int = 1) {
        if (_ui.value.phase != Phase.Live || count <= 0) return
        shell.input(TerminalShellKeys.backspace(count))
    }

    fun toggleCtrl() {
        if (_ui.value.phase != Phase.Live) return
        _ui.value = _ui.value.copy(ctrlHeld = !_ui.value.ctrlHeld)
    }

    fun resize(cols: Int, rows: Int) {
        if (cols <= 0 || rows <= 0) return
        shell.resize(cols, rows)
    }

    /** A retry starts a fresh session; transient drops use the client's resume loop. */
    fun retry() {
        val id = machineId ?: return
        close()
        this.machineId = null
        bind(id)
    }

    /** Stop reconnecting and delete the server-side session, idempotently. */
    fun close() {
        val id = machineId
        val oldSession = sessionId
        closed = true
        generation++
        connectionJob?.cancel()
        connectionJob = null
        shell.close()
        sessionId = null
        _ui.value = _ui.value.copy(
            phase = Phase.Closed,
            sessionId = null,
            status = null,
            error = null,
            ctrlHeld = false,
        )
        if (id != null && oldSession != null) deleteSession(id, oldSession)
    }

    private fun deleteSession(id: String, oldSession: String) {
        // viewModelScope may already be cancelled from onCleared. The web tab
        // close path is fire-and-forget too; use a short-lived IO scope here.
        CoroutineScope(Dispatchers.IO).launch {
            runCatching { machines.deleteTerminalSession(id, oldSession) }
        }
    }

    override fun onCleared() {
        close()
        super.onCleared()
    }
}
