package dev.beacon.feature.surfaces

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.beacon.core.data.SessionStore
import dev.beacon.core.data.sameOrigin
import dev.beacon.core.encryption.E2eeCrypto
import dev.beacon.core.network.socket.OwuiSocket
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import javax.inject.Inject

/**
 * B13 encrypted channels (gap-analysis): the E2EE channel view on
 * /api/v1/channels/{id}/encrypted. Gated by features.enable_encrypted_channels
 * (main.py:2533; channels.encryption.enable). Wire proofs:
 * docs/protocol-notes.md §Encrypted channels.
 *
 * The relay (socket/encryption.py) forwards encrypted packets between members;
 * the CLIENT does the crypto (the web runs a vendored WASM Session,
 * src/lib/encryption/vendor/). Beacon ports the symmetric core
 * ([E2eeCrypto]): a per-member 32-byte AES-256 key bound via `encryption:bind`
 * (the relay requires exactly 32 bytes, :305-307), AES-GCM message packets.
 * Messages are NOT saved server-side — they ride the socket only.
 */
data class E2eeUi(
    val status: String = "idle", // idle | connecting | joined | ended | error
    val participants: List<E2eeParticipant> = emptyList(),
    val messages: List<E2eeMessage> = emptyList(),
    val error: String? = null,
)

data class E2eeParticipant(val participation: String, val name: String)

data class E2eeMessage(val id: String, val sender: String, val text: String)

@HiltViewModel
class EncryptedChannelViewModel @Inject constructor(
    private val session: SessionStore,
    private val socket: OwuiSocket,
) : ViewModel() {
    private val _ui = MutableStateFlow(E2eeUi())
    val ui: StateFlow<E2eeUi> = _ui

    private var channelId: String? = null
    private var myKey: String? = null
    private var myParticipation: String? = null
    private var isHost = false
    private var collectJob: Job? = null
    private var messageSeq = 0

    /** participation → 32-byte key. Seeded from the view bindings; grown by
     *  candidate (joiner key, host-side) and welcome (host key, joiner-side)
     *  events. The relay forwards packets to ADMITTED members only, and the
     *  host admits a joiner after its candidate bind (socket/encryption.py:
     *  :310-317, :322-338). */
    private val keys = mutableMapOf<String, String>()

    /** Connects + joins the relay conversation. The relay's `status` action
     *  decides start-vs-join (socket/encryption.py:361-366): a live session
     *  with a host key → join with its session id; otherwise start fresh. */
    fun start(channel: String) {
        channelId = channel
        myKey = E2eeCrypto.generateKeyBase64()
        _ui.update { it.copy(status = "connecting", error = null) }
        viewModelScope.launch {
            val url = session.instanceUrlSnapshot()
            val token = url?.let { tokenFor(it) }
            if (url == null || token == null || !socket.ensureConnected(url, token)) {
                _ui.update { it.copy(status = "error", error = "Could not reach the instance.") }
                return@launch
            }
            // Collect relay events for the whole session.
            collectJob?.cancel()
            collectJob = viewModelScope.launch {
                socket.encryptionEvents.collect { onEvent(it) }
            }
            socket.emitEncryption("status", mapOf("channel" to channel)) { ack ->
                val available = ack?.get("available")?.boolOrNull() == true
                val session = (ack?.get("session") as? JsonPrimitive)?.content
                if (available && session != null) {
                    reserve("join", mapOf("channel" to channel, "session" to session))
                } else {
                    reserve("start", mapOf("channel" to channel))
                }
            }
        }
    }

    /** start/join ack → {ok, participation, ...view}; then bind our key. */
    private fun reserve(action: String, data: Map<String, Any?>) {
        val channel = channelId ?: return
        val key = myKey ?: return
        socket.emitEncryption(action, data) { ack ->
            if (ack?.get("ok")?.boolOrNull() != true) {
                _ui.update {
                    it.copy(
                        status = "error",
                        error = (ack?.get("error") as? JsonPrimitive)?.content
                            ?: "Private chat is unavailable.",
                    )
                }
                return@emitEncryption
            }
            val pid = (ack?.get("participation") as? JsonPrimitive)?.content
            if (pid == null) {
                _ui.update { it.copy(status = "error", error = "Relay ack missing participation.") }
                return@emitEncryption
            }
            myParticipation = pid
            isHost = action == "start"
            keys[pid] = key
            foldView(ack)
            // bind: the relay requires exactly 32 bytes (socket/encryption.py:
            // :305-307). A joiner ALSO sends its key as `packet` — the host
            // receives it as a `candidate` event and admits us (:310-317).
            val bindData = buildMap<String, Any?> {
                put("channel", channel)
                put("participation", pid)
                put("key", key)
                if (!isHost) put("packet", key)
            }
            socket.emitEncryption("bind", bindData) { bindAck ->
                if (bindAck?.get("ok")?.boolOrNull() == true) {
                    foldView(bindAck)
                    _ui.update { it.copy(status = "joined") }
                } else {
                    _ui.update {
                        it.copy(
                            status = "error",
                            error = (bindAck?.get("error") as? JsonPrimitive)?.content
                                ?: "Private chat ended.",
                        )
                    }
                }
            }
        }
    }

    /** Encrypts + sends a message packet (kind 'mls', socket/encryption.py:
     *  :334-338 — forwarded to admitted members except the sender). */
    fun send(text: String) {
        val channel = channelId ?: return
        val key = myKey ?: return
        val pid = myParticipation ?: return
        if (text.isBlank()) return
        socket.emitEncryption("packet", buildMap {
            put("channel", channel)
            put("participation", pid)
            put("kind", "mls")
            put("packet", E2eeCrypto.encrypt(key, text))
        })
        messageSeq += 1
        _ui.update {
            it.copy(messages = it.messages + E2eeMessage("me-$messageSeq", "me", text))
        }
    }

    /** Leaves the conversation (the relay drops the participation). */
    fun stop() {
        val channel = channelId ?: return
        val pid = myParticipation
        collectJob?.cancel()
        collectJob = null
        if (pid != null) {
            socket.emitEncryption("leave", buildMap {
                put("channel", channel)
                put("participation", pid)
            })
        }
        _ui.update { it.copy(status = "ended") }
    }

    private fun tokenFor(url: String): String? {
        val settings = session.settingsSnapshot()
        if (settings.serverUrl.isNotBlank() && !sameOrigin(settings.serverUrl, url)) return null
        return session.credentialFor(url)
    }

    /** Folds one relay event. Kinds (socket/encryption.py: :310-317 candidate,
     *  :326-331 welcome/mls, :395-401 ended):
     *  - candidate: a joiner bound its key → the HOST stores it and admits the
     *    joiner (welcome = the host's key).
     *  - welcome: the joiner receives the host's key.
     *  - mls: a message packet — decrypt with the sender's key.
     *  - ended: the relay closed the session (fail_local). */
    private fun onEvent(event: JsonObject) {
        val kind = (event["kind"] as? JsonPrimitive)?.content
        val sender = (event["sender"] as? JsonPrimitive)?.content
        val packet = (event["packet"] as? JsonPrimitive)?.content
        when (kind) {
            "candidate" -> if (sender != null && packet != null && isHost) {
                keys[sender] = packet
                val channel = channelId ?: return
                val pid = myParticipation ?: return
                val welcome = myKey ?: return
                socket.emitEncryption("packet", buildMap {
                    put("channel", channel)
                    put("participation", pid)
                    put("kind", "admit")
                    put("target", sender)
                    put("welcome", welcome)
                })
            }
            "welcome" -> if (sender != null && packet != null) keys[sender] = packet
            "mls" -> if (sender != null && packet != null) {
                val key = keys[sender]
                val text = key?.let { E2eeCrypto.decrypt(it, packet) }
                if (text != null) {
                    messageSeq += 1
                    _ui.update {
                        it.copy(messages = it.messages + E2eeMessage("m-$messageSeq", senderName(sender), text))
                    }
                }
            }
            "ended" -> _ui.update { it.copy(status = "ended") }
        }
        foldView(event)
    }

    /** Folds the view (participants + bindings) carried by acks/events. */
    private fun foldView(ack: JsonObject?) {
        if (ack == null) return
        val participants = (ack["participants"] as? kotlinx.serialization.json.JsonArray)
            ?.mapNotNull { el ->
                val obj = el as? JsonObject ?: return@mapNotNull null
                val pid = (obj["participation"] as? JsonPrimitive)?.content ?: return@mapNotNull null
                val name = (obj["name"] as? JsonPrimitive)?.content ?: pid
                E2eeParticipant(pid, name)
            }
        if (participants != null) _ui.update { it.copy(participants = participants) }
        val bindings = ack["bindings"] as? kotlinx.serialization.json.JsonArray ?: return
        for (el in bindings) {
            val obj = el as? JsonObject ?: continue
            val identity = obj["identity"] as? JsonObject ?: continue
            val pid = (identity["participation"] as? JsonPrimitive)?.content ?: continue
            val key = (obj["key"] as? JsonPrimitive)?.content ?: continue
            keys.putIfAbsent(pid, key)
        }
    }

    private fun senderName(participation: String): String {
        val p = _ui.value.participants.firstOrNull { it.participation == participation }
        return p?.name ?: "Member"
    }
}

// ── Screen ──────────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EncryptedChannelScreen(
    ui: E2eeUi,
    onBack: () -> Unit,
    onSend: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier.semantics { testTag = "encrypted_channel_screen" },
        topBar = {
            TopAppBar(
                title = { Text("Encrypted", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            // The web's notice (EncryptedChannel.svelte:176): the messages are
            // end-to-end encrypted and are NOT saved server-side.
            Text(
                "Messages are end-to-end encrypted and aren't saved.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
            if (ui.participants.isNotEmpty()) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                ) {
                    ui.participants.forEach { p ->
                        Text(
                            p.name,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(end = 10.dp),
                        )
                    }
                }
                HorizontalDivider()
            }
            if (ui.status == "connecting" && ui.messages.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                items(ui.messages, key = { it.id }) { message ->
                    E2eeMessageView(message)
                    HorizontalDivider()
                }
            }
            SendBox(onSend = onSend)
        }
    }
}

@Composable
private fun E2eeMessageView(message: E2eeMessage) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .semantics { testTag = "e2ee_message_" + message.id },
    ) {
        Text(
            message.sender,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(message.text, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun SendBox(onSend: (String) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        var draft by remember { mutableStateOf("") }
        OutlinedTextField(
            value = draft,
            onValueChange = { draft = it },
            modifier = Modifier.weight(1f),
            placeholder = { Text("Encrypted message…") },
            singleLine = true,
        )
        IconButton(onClick = { onSend(draft); draft = "" }) {
            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send")
        }
    }
}

/** The relay's boolean ack fields arrive as JSON booleans; their content is
 *  "true"/"false" (the same shape OwuiStreamParser's private helper pins). */
private fun JsonElement?.boolOrNull(): Boolean? = when ((this as? JsonPrimitive)?.content) {
    "true" -> true
    "false" -> false
    else -> null
}