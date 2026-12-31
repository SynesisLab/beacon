package dev.beacon.core.network.machine

import dev.beacon.core.api.MachinesApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.IOException
import javax.inject.Inject

/**
 * Core Open Terminal shell connection. It owns one [MachineSocket], but does
 * not own a UI or a ViewModel scope: call [connect] from the desired scope and
 * call [close] when that scope goes away.
 *
 * The wire behavior mirrors XTerminal.svelte: revalidate the session before
 * each connection, resume from the last binary output cursor, acknowledge
 * flow-controlled output, and reconnect with 1 s doubling delays capped at
 * 10 s. Normal close, access denied, and missing-session closes are terminal.
 */
class TerminalShellClient @Inject constructor(
    private val machines: MachinesApi,
    private val socket: MachineSocket,
) {
    interface Listener {
        fun onConnected() {}
        fun onProcess(name: String) {}
        fun onFlowControl() {}
        suspend fun onOutput(output: TerminalShellOutput) {}
        fun onReconnecting(delayMs: Long) {}
        fun onDisconnected(code: Int?, reason: String?) {}
        fun onUnavailable(message: String, status: Int?) {}
    }

    private data class ChatBinding(
        val chatId: String,
        val result: CompletableDeferred<Unit> = CompletableDeferred(),
    )

    private data class ChatBindingRequest(
        val binding: ChatBinding,
        val send: Boolean,
    )

    private data class TerminalClose(
        val code: Int?,
        val reason: String?,
    )

    private val lock = Any()

    private var connectJob: Job? = null
    private var generation = 0
    private var active = false
    private var connected = false
    private var cursorValue = 0
    private var outputEnd: Int? = null
    private var flowControlledValue = false
    private var reconnectDelayMs = TerminalShellProtocol.INITIAL_RECONNECT_DELAY_MS
    private var dimensions: Pair<Int, Int>? = null
    private var chatBinding: ChatBinding? = null

    @Volatile
    private var pingJob: Job? = null

    @Volatile
    private var chatIdValue: String = ""

    val cursor: Int get() = synchronized(lock) { cursorValue }
    val flowControlled: Boolean get() = synchronized(lock) { flowControlledValue }
    val isConnected: Boolean get() = synchronized(lock) { connected }
    val chatId: String get() = chatIdValue

    /**
     * Run a shell connection until [close], cancellation, or a terminal close.
     * The caller normally launches this in a ViewModel/lifecycle scope.
     */
    suspend fun connect(
        machineId: String,
        sessionId: String,
        chatId: String = "",
        instanceUserId: String? = null,
        modelId: String? = null,
        listener: Listener,
    ) = coroutineScope {
        // A previous connect may have been cancelled by close() but its
        // single-consumer socket collector can still be unwinding. Join it
        // before opening the replacement socket; otherwise two collectors can
        // overlap on MachineSocket's channel.
        val previous = synchronized(lock) { connectJob }
        val current = currentCoroutineContext()[Job]
        if (previous != null && previous !== current) previous.cancelAndJoin()
        close()
        val myJob = currentCoroutineContext()[Job]
        val myGeneration = synchronized(lock) {
            active = true
            connected = false
            cursorValue = 0
            outputEnd = null
            flowControlledValue = false
            reconnectDelayMs = TerminalShellProtocol.INITIAL_RECONNECT_DELAY_MS
            chatIdValue = chatId
            generation += 1
            connectJob = myJob
            generation
        }

        try {
            while (isActive(myGeneration)) {
                // XTerminal performs this GET before every socket attempt. A
                // failed revalidation is unavailable, not a reconnect loop.
                if (!machines.terminalSessionExists(machineId, sessionId)) {
                    listener.onUnavailable("Terminal session is not available", null)
                    return@coroutineScope
                }
                val url = machines.terminalSocketUrl(machineId, sessionId)
                val opened = socket.connect(
                    url,
                    MachineAuth.FirstMessage(
                        token = "", // resolved from the current credential at connect time
                        chatId = chatIdValue,
                        instanceUserId = instanceUserId,
                        modelId = modelId,
                        resume = MachineAuth.Resume(
                            cursor = cursor,
                            flowControl = true,
                            processInfo = true,
                        ),
                    ),
                )
                if (!opened) {
                    listener.onUnavailable("No terminal credentials", null)
                    return@coroutineScope
                }
                synchronized(lock) {
                    if (!active || generation != myGeneration) return@coroutineScope
                    connected = false
                    outputEnd = null
                    flowControlledValue = false
                }

                var closeEvent: TerminalClose? = null
                socket.events.takeWhile { event ->
                    when (event) {
                        is MachineSocketEvent.Closed -> {
                            closeEvent = TerminalClose(event.code, event.reason)
                            false
                        }
                        is MachineSocketEvent.TransportFailure -> {
                            closeEvent = TerminalClose(null, event.message)
                            false
                        }
                        else -> true
                    }
                }.collect { event ->
                    if (isActive(myGeneration)) {
                        handleEvent(event, myGeneration, listener, this)
                    }
                }

                if (!isActive(myGeneration)) break
                val closed = closeEvent ?: TerminalClose(null, "Socket event stream ended")
                synchronized(lock) {
                    connected = false
                    outputEnd = null
                    flowControlledValue = false
                }
                pingJob?.cancel()
                pingJob = null
                failChatBinding(IOException("Terminal disconnected before joining the chat"))
                listener.onDisconnected(closed.code, closed.reason)

                if (!TerminalShellProtocol.shouldReconnect(closed.code)) {
                    val (message, status) = when (closed.code) {
                        4001, 4003 -> "Terminal access denied" to 403
                        else -> "Session no longer available" to 404
                    }
                    listener.onUnavailable(message, status)
                    return@coroutineScope
                }

                val delayMs = synchronized(lock) { reconnectDelayMs }
                listener.onReconnecting(delayMs)
                delay(delayMs)
                synchronized(lock) {
                    reconnectDelayMs = TerminalShellProtocol.nextReconnectDelay(delayMs)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isActive(myGeneration)) {
                listener.onUnavailable(e.message ?: "Terminal connection failed", null)
            }
        } finally {
            pingJob?.cancel()
            pingJob = null
            val ownsSocket = synchronized(lock) { generation == myGeneration }
            if (ownsSocket) socket.disconnect()
            failChatBinding(IOException("Terminal disconnected before joining the chat"))
            synchronized(lock) {
                // close() deliberately retains the job reference so a
                // replacement connect can join the old single-consumer
                // collector. Clear only our own job; a newer connect may
                // already have installed its replacement.
                if (connectJob === myJob) {
                    active = false
                    connected = false
                    connectJob = null
                }
            }
        }
    }

    /** Stop reconnecting and close the socket. Safe to call more than once. */
    fun close() {
        val job: Job?
        synchronized(lock) {
            active = false
            connected = false
            generation += 1
            job = connectJob
            // Keep connectJob until the cancelled coroutine finishes. The
            // next connect() joins it before replacing MachineSocket's
            // single-consumer event collector; the finally block clears it
            // by identity without touching a newer connection.
        }
        pingJob?.cancel()
        pingJob = null
        failChatBinding(IOException("Terminal closed"))
        job?.cancel()
        socket.disconnect()
    }

    /** Send terminal text as UTF-8 bytes, as xterm's TextEncoder does. */
    fun input(text: String) {
        input(TerminalShellProtocol.inputBytes(text))
    }

    /** Send raw terminal input bytes (including xterm binary/key input). */
    fun input(bytes: ByteArray) {
        if (isConnected) socket.sendBytes(bytes)
    }

    /** Remember and, when open, send a resize. The size is replayed on reconnect. */
    fun resize(cols: Int, rows: Int) {
        synchronized(lock) { dimensions = cols to rows }
        if (isConnected) sendText(TerminalShellProtocol.resize(cols, rows))
    }

    fun ack(cursor: Int) {
        if (isConnected) sendText(TerminalShellProtocol.ack(cursor))
    }

    fun ping() {
        if (isConnected) sendText(TerminalShellProtocol.ping())
    }

    /**
     * Bind this shell to a chat and wait for the server's chat confirmation.
     * The confirmed id is used by subsequent reconnect auth frames.
     */
    suspend fun bindChat(chatId: String) {
        val request = synchronized(lock) {
            if (!active || !connected) throw IllegalStateException("Terminal is not connected")
            val existing = chatBinding
            if (existing != null) {
                if (existing.chatId != chatId) {
                    throw IllegalStateException("Terminal is already binding another chat")
                }
                ChatBindingRequest(existing, send = false)
            } else {
                val created = ChatBinding(chatId)
                chatBinding = created
                ChatBindingRequest(created, send = true)
            }
        }
        if (request.send) {
            try {
                socket.send(TerminalShellProtocol.chat(chatId))
            } catch (e: Exception) {
                clearChatBinding(request.binding)
                throw e
            }
        }
        try {
            withTimeout(TerminalShellProtocol.CHAT_ACK_TIMEOUT_MS) {
                request.binding.result.await()
            }
        } catch (e: TimeoutCancellationException) {
            val message = "Terminal did not confirm the chat update"
            clearChatBinding(request.binding)
            request.binding.result.completeExceptionally(IOException(message))
            throw IOException(message, e)
        } catch (e: CancellationException) {
            clearChatBinding(request.binding)
            request.binding.result.completeExceptionally(IOException("Terminal chat binding cancelled"))
            throw e
        }
    }

    private suspend fun handleEvent(
        event: MachineSocketEvent,
        myGeneration: Int,
        listener: Listener,
        scope: CoroutineScope,
    ) {
        when (event) {
            is MachineSocketEvent.Opened -> {
                if (!isActive(myGeneration)) return
                synchronized(lock) { connected = true }
                listener.onConnected()
                val size = synchronized(lock) { dimensions }
                if (size != null && isActive(myGeneration)) {
                    sendText(TerminalShellProtocol.resize(size.first, size.second), myGeneration)
                }
                startPing(myGeneration, scope)
            }

            is MachineSocketEvent.Text -> {
                when (val frame = TerminalShellProtocol.parseText(event.text)) {
                    is TerminalShellFrame.Process -> listener.onProcess(frame.name)
                    is TerminalShellFrame.FlowControl -> {
                        synchronized(lock) { flowControlledValue = true }
                        listener.onFlowControl()
                    }
                    is TerminalShellFrame.Output -> {
                        synchronized(lock) { outputEnd = frame.end }
                        if (frame.truncated) listener.onOutput(TerminalShellProtocol.truncationNotice())
                    }
                    is TerminalShellFrame.Chat -> handleChat(frame)
                    is TerminalShellFrame.Text -> listener.onOutput(TerminalShellProtocol.textOutput(frame.text))
                    null -> Unit
                }
            }

            is MachineSocketEvent.Binary -> {
                val end = synchronized(lock) {
                    val advertised = outputEnd
                    outputEnd = null
                    advertised
                }
                listener.onOutput(TerminalShellOutput(event.bytes, end))
                if (end != null) {
                    synchronized(lock) {
                        cursorValue = end
                        reconnectDelayMs = TerminalShellProtocol.INITIAL_RECONNECT_DELAY_MS
                    }
                    if (flowControlled && isActive(myGeneration)) {
                        sendText(TerminalShellProtocol.ack(end), myGeneration)
                    }
                } else {
                    synchronized(lock) {
                        reconnectDelayMs = TerminalShellProtocol.INITIAL_RECONNECT_DELAY_MS
                    }
                }
            }

            is MachineSocketEvent.Closed, is MachineSocketEvent.TransportFailure -> Unit
        }
    }

    private fun startPing(myGeneration: Int, scope: CoroutineScope) {
        pingJob?.cancel()
        pingJob = scope.launch {
            while (isActive(myGeneration)) {
                delay(TerminalShellProtocol.PING_INTERVAL_MS)
                if (!isActive(myGeneration) || !isConnected) break
                sendText(TerminalShellProtocol.ping(), myGeneration)
            }
        }
    }

    private fun handleChat(frame: TerminalShellFrame.Chat) {
        val binding = synchronized(lock) { chatBinding } ?: return
        if (!frame.error.isNullOrEmpty()) {
            clearChatBinding(binding)
            binding.result.completeExceptionally(IOException(frame.error))
        } else if (frame.chatId == binding.chatId) {
            synchronized(lock) {
                if (chatBinding === binding) {
                    chatBinding = null
                    chatIdValue = binding.chatId
                }
            }
            binding.result.complete(Unit)
        }
    }

    private fun clearChatBinding(binding: ChatBinding) {
        synchronized(lock) {
            if (chatBinding === binding) chatBinding = null
        }
    }

    private fun failChatBinding(error: IOException) {
        val binding = synchronized(lock) {
            val current = chatBinding
            chatBinding = null
            current
        }
        binding?.result?.completeExceptionally(error)
    }

    private fun sendText(text: String, expectedGeneration: Int? = null) {
        if (expectedGeneration != null && !isActive(expectedGeneration)) return
        if (!isConnected) return
        socket.send(text)
    }

    private fun isActive(expectedGeneration: Int): Boolean = synchronized(lock) {
        active && generation == expectedGeneration
    }
}
