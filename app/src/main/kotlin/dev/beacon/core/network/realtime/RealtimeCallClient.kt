package dev.beacon.core.network.realtime

import dev.beacon.core.data.SessionStore
import dev.beacon.core.data.sameOrigin
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import timber.log.Timber
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton

/** The lifecycle of a realtime voice call. */
sealed interface CallPhase {
    /** No call — the chip is idle. */
    data object Idle : CallPhase

    /** The socket is opening / the auth handshake is in flight. */
    data object Connecting : CallPhase

    /** `bridge.ready` arrived — the audio loop is live. */
    data class Ready(val model: String?, val voice: String?) : CallPhase

    /** A fatal error (auth rejected, provider failure, pong timeout). */
    data class Failed(val message: String) : CallPhase
}

/** The live audio state of a call (what the overlay renders). */
data class CallAudioState(
    val muted: Boolean = false,
    /** Server VAD says the user is speaking (barge-in: pause playback). */
    val userSpeaking: Boolean = false,
    /** The assistant is speaking (output audio deltas are flowing). */
    val assistantSpeaking: Boolean = false,
)

/** The live transcripts of a call (user STT + assistant TTS text). */
data class CallTranscripts(val user: String = "", val assistant: String = "")

/**
 * C1 · voice call mode (gap-analysis): the hands-free realtime audio loop over
 * `WS /api/v1/audio/realtime` (routers/audio/realtime.py:361). Gated by
 * `audio.realtime.enabled` (main.py:2599-2603) — the call chip hides when off.
 *
 * The protocol is TURN-BASED, not a continuous bidirectional stream:
 * 1. Client opens the socket and sends `{type:'auth', token}` (realtime.py:369-
 *    375); the server validates it and pins the provider session (model/voice/
 *    transcription, realtime.py:480-509), then replies `bridge.ready`
 *    {model, voice, sample_rate:24000} (realtime.py:510).
 * 2. The client streams mic PCM (24 kHz 16-bit mono, base64) as
 *    `input_audio_buffer.append` (realtime.py:134-137, ≤48000 bytes/event).
 * 3. Server VAD fires `input_audio_buffer.speech_started` (barge-in: the client
 *    pauses playback) / `speech_stopped`, then
 *    `conversation.item.input_audio_transcription.completed` {item_id,
 *    transcript}. The client adds the user message and sends `bridge.respond`
 *    {item_id} to trigger the assistant reply (realtime.ts:409-414).
 * 4. The assistant's audio rides `response.output_audio.delta` {delta: base64
 *    PCM} (realtime.ts:431-454); its text rides
 *    `response.output_audio_transcript.delta`.
 *
 * Wire proofs: docs/protocol-notes.md §Voice call.
 */
@Singleton
class RealtimeCallClient @Inject constructor(
    private val client: OkHttpClient,
    private val session: SessionStore,
    private val json: Json,
) {
    private val _phase = MutableStateFlow<CallPhase>(CallPhase.Idle)
    val phase: StateFlow<CallPhase> = _phase

    private val _audio = MutableStateFlow(CallAudioState())
    val audio: StateFlow<CallAudioState> = _audio

    private val _transcripts = MutableStateFlow(CallTranscripts())
    val transcripts: StateFlow<CallTranscripts> = _transcripts

    /** Decoded PCM chunks for playback — the ViewModel collects → AudioTrack.
     *  A SharedFlow (not StateFlow) because every delta is a distinct chunk. */
    private val _audioOut = MutableSharedFlow<ByteArray>(extraBufferCapacity = 128)
    val audioOut: SharedFlow<ByteArray> = _audioOut.asSharedFlow()

    private var webSocket: WebSocket? = null

    /** Bumped on every start/end so callbacks from a replaced/closed socket are
     *  ignored (OkHttp serializes per socket, not across — same as tether). */
    private var generation = 0

    private var activeResponseId: String? = null
    private var lastPongMs = 0L

    /** Opens the call. Returns false when no session credential exists yet
     *  (nothing opened — the caller can retry). Idempotent: a second start
     *  replaces the first. */
    fun start(): Boolean {
        val myGeneration = ++generation
        webSocket?.close(1000, null)
        webSocket = null
        _phase.value = CallPhase.Connecting
        _audio.value = CallAudioState()
        _transcripts.value = CallTranscripts()
        activeResponseId = null
        val url = session.instanceUrlSnapshot() ?: return fail("No server configured.")
        val token = tokenFor(url) ?: return fail("Not signed in.")
        val auth = buildJsonObject {
            put("type", "auth")
            put("token", token)
        }
        val request = Request.Builder().url(url.replaceFirst("http", "ws") + "/api/v1/audio/realtime").build()
        val ws = client.newWebSocket(request, object : WebSocketListener() {
            // OkHttp 5: onOpen carries the handshake Response (not just the socket).
            override fun onOpen(socket: WebSocket, response: Response) {
                if (myGeneration != generation) return
                socket.send(auth.toString())
            }

            override fun onMessage(socket: WebSocket, text: String) {
                if (myGeneration != generation) return
                handleText(text)
            }

            override fun onFailure(socket: WebSocket, t: Throwable, response: Response?) {
                if (myGeneration != generation) return
                Timber.d("realtime: failure %s", t.message)
                _phase.update { if (it is CallPhase.Failed) it else CallPhase.Failed(t.message ?: "Call failed.") }
            }

            override fun onClosing(socket: WebSocket, code: Int, reason: String) {
                if (myGeneration != generation) return
                socket.close(1000, null)
            }

            override fun onClosed(socket: WebSocket, code: Int, reason: String) {
                if (myGeneration != generation) return
                // A server-side close ends the call unless the client ended it.
                _phase.update { if (it is CallPhase.Failed) it else CallPhase.Idle }
            }
        })
        webSocket = ws
        return true
    }

    /** Ends the call (manual — the overlay's end button). */
    fun end() {
        ++generation
        webSocket?.close(1000, null)
        webSocket = null
        _phase.value = CallPhase.Idle
        _audio.value = CallAudioState()
        _transcripts.value = CallTranscripts()
        activeResponseId = null
    }

    /** Mute toggle — the capture thread keeps reading but [feedMic] drops the
     *  chunk while muted (web parity: realtime.ts:365 `capture: !muted`). */
    fun setMuted(muted: Boolean) {
        _audio.update { it.copy(muted = muted) }
    }

    /** Feeds one mic chunk (24 kHz 16-bit mono PCM) from the capture thread.
     *  Base64 → `input_audio_buffer.append` (realtime.py:134-137). Dropped
     *  while muted or before ready. */
    fun feedMic(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        if (_audio.value.muted) return
        if (_phase.value !is CallPhase.Ready) return
        val event = buildJsonObject {
            put("type", "input_audio_buffer.append")
            put("audio", Base64.getEncoder().encodeToString(pcm))
        }
        webSocket?.send(event.toString())
    }

    /** Triggers the assistant reply for a transcribed user turn
     *  (`bridge.respond`, realtime.ts:413). */
    fun respond(itemId: String) {
        val event = buildJsonObject {
            put("type", "bridge.respond")
            put("item_id", itemId)
        }
        webSocket?.send(event.toString())
    }

    /** Cancels the in-flight assistant response (barge-in hard stop). */
    fun cancelResponse() {
        val id = activeResponseId ?: return
        val event = buildJsonObject {
            put("type", "response.cancel")
            put("response_id", id)
        }
        webSocket?.send(event.toString())
    }

    /** Keepalive ping (realtime.py:518-519 → `bridge.pong`). */
    fun ping() {
        webSocket?.send("""{"type":"bridge.ping"}""")
    }

    private fun fail(message: String): Boolean {
        _phase.value = CallPhase.Failed(message)
        return false
    }

    // ---- event handling -----------------------------------------------------

    private fun handleText(text: String) {
        val element = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return
        val event = parseEvent(element) ?: return
        dispatch(event)
    }

    /** Pure event decode (table-driven tested). Null on an unknown/`type`-less
     *  frame — the server only forwards the event families we care about
     *  (realtime.py:554 `response.` / `conversation.item.` /
     *  `input_audio_buffer.` + the bridge.* control frames). */
    internal fun parseEvent(obj: JsonObject): RealtimeEvent? {
        val type = (obj["type"] as? JsonPrimitive)?.content ?: return null
        return when (type) {
            "bridge.ready" -> RealtimeEvent.Ready(
                model = (obj["model"] as? JsonPrimitive)?.content,
                voice = (obj["voice"] as? JsonPrimitive)?.content,
                sampleRate = (obj["sample_rate"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0,
            )
            "bridge.error" -> RealtimeEvent.Error(
                message = (obj["message"] as? JsonPrimitive)?.content.orEmpty(),
                fatal = (obj["fatal"] as? JsonPrimitive)?.content != "false",
            )
            "bridge.pong" -> RealtimeEvent.Pong
            "input_audio_buffer.speech_started" ->
                RealtimeEvent.SpeechStarted((obj["item_id"] as? JsonPrimitive)?.content.orEmpty())
            "input_audio_buffer.speech_stopped" ->
                RealtimeEvent.SpeechStopped((obj["item_id"] as? JsonPrimitive)?.content.orEmpty())
            "conversation.item.input_audio_transcription.completed" -> RealtimeEvent.Transcription(
                itemId = (obj["item_id"] as? JsonPrimitive)?.content.orEmpty(),
                transcript = (obj["transcript"] as? JsonPrimitive)?.content.orEmpty(),
                failed = false,
            )
            "conversation.item.input_audio_transcription.failed" -> RealtimeEvent.Transcription(
                itemId = (obj["item_id"] as? JsonPrimitive)?.content.orEmpty(),
                transcript = "",
                failed = true,
            )
            "response.created" -> {
                val response = obj["response"] as? JsonObject
                RealtimeEvent.ResponseCreated((response?.get("id") as? JsonPrimitive)?.content.orEmpty())
            }
            "response.output_audio.delta" -> RealtimeEvent.AudioDelta(
                responseId = (obj["response_id"] as? JsonPrimitive)?.content.orEmpty(),
                itemId = (obj["item_id"] as? JsonPrimitive)?.content.orEmpty(),
                contentIndex = (obj["content_index"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 0,
                pcm = decodeBase64((obj["delta"] as? JsonPrimitive)?.content),
            )
            "response.output_audio_transcript.delta" -> RealtimeEvent.TranscriptDelta(
                responseId = (obj["response_id"] as? JsonPrimitive)?.content.orEmpty(),
                delta = (obj["delta"] as? JsonPrimitive)?.content.orEmpty(),
            )
            "response.done" -> RealtimeEvent.ResponseDone
            else -> null
        }
    }

    private fun dispatch(event: RealtimeEvent) {
        when (event) {
            is RealtimeEvent.Ready -> {
                // The web throws on a wrong sample rate (realtime.ts:359); the
                // audio loop is 24 kHz end to end, so a mismatch is fatal.
                if (event.sampleRate != SAMPLE_RATE) {
                    _phase.value = CallPhase.Failed("Wrong sample rate (${event.sampleRate}).")
                    return
                }
                _phase.value = CallPhase.Ready(event.model, event.voice)
                lastPongMs = System.currentTimeMillis()
            }
            is RealtimeEvent.Error -> {
                if (event.fatal) _phase.value = CallPhase.Failed(event.message)
                else Timber.w("realtime: non-fatal %s", event.message)
            }
            RealtimeEvent.Pong -> lastPongMs = System.currentTimeMillis()
            is RealtimeEvent.SpeechStarted -> _audio.update { it.copy(userSpeaking = true) }
            is RealtimeEvent.SpeechStopped -> _audio.update { it.copy(userSpeaking = false) }
            is RealtimeEvent.Transcription -> {
                if (event.failed) {
                    _audio.update { it.copy(userSpeaking = false) }
                    Timber.w("realtime: transcription failed for %s", event.itemId)
                    return
                }
                _audio.update { it.copy(userSpeaking = false) }
                _transcripts.update { it.copy(user = event.transcript) }
                respond(event.itemId)
            }
            is RealtimeEvent.ResponseCreated -> {
                activeResponseId = event.responseId
                _audio.update { it.copy(assistantSpeaking = true) }
            }
            is RealtimeEvent.AudioDelta -> {
                if (event.pcm.isNotEmpty()) _audioOut.tryEmit(event.pcm)
            }
            is RealtimeEvent.TranscriptDelta ->
                _transcripts.update { it.copy(assistant = it.assistant + event.delta) }
            RealtimeEvent.ResponseDone -> {
                activeResponseId = null
                _audio.update { it.copy(assistantSpeaking = false) }
            }
        }
    }

    /** True when the last pong is older than the web's 45 s liveness window
     *  (realtime.ts:192) — the caller pings and fails the call on a stale pong. */
    fun pongStale(): Boolean =
        _phase.value is CallPhase.Ready && System.currentTimeMillis() - lastPongMs > PONG_TIMEOUT_MS

    private fun decodeBase64(value: String?): ByteArray {
        if (value.isNullOrEmpty()) return ByteArray(0)
        return runCatching { Base64.getDecoder().decode(value) }.getOrDefault(ByteArray(0))
    }

    /** The bearer credential for the instance origin (null cross-origin — the
     *  token never rides to a different server). Internal for tests. */
    internal fun tokenFor(url: String): String? {
        val settings = session.settingsSnapshot()
        if (settings.serverUrl.isNotBlank() && !sameOrigin(settings.serverUrl, url)) return null
        return session.credentialFor(url)
    }

    companion object {
        /** The realtime audio clock — capture AND playback are 24 kHz
         *  (realtime.py:488,500; realtime.ts:138,359). */
        const val SAMPLE_RATE = 24_000
        const val PONG_TIMEOUT_MS = 45_000L
    }
}

/** A decoded realtime event (pure — table-driven tested). */
internal sealed interface RealtimeEvent {
    data class Ready(val model: String?, val voice: String?, val sampleRate: Int) : RealtimeEvent
    data class Error(val message: String, val fatal: Boolean) : RealtimeEvent
    data object Pong : RealtimeEvent
    data class SpeechStarted(val itemId: String) : RealtimeEvent
    data class SpeechStopped(val itemId: String) : RealtimeEvent
    data class Transcription(val itemId: String, val transcript: String, val failed: Boolean) : RealtimeEvent
    data class ResponseCreated(val responseId: String) : RealtimeEvent
    data class AudioDelta(val responseId: String, val itemId: String, val contentIndex: Int, val pcm: ByteArray) :
        RealtimeEvent {
        override fun equals(other: Any?): Boolean = other is AudioDelta &&
            other.responseId == responseId && other.itemId == itemId &&
            other.contentIndex == contentIndex && other.pcm.contentEquals(pcm)
        override fun hashCode(): Int = pcm.contentHashCode()
    }
    data class TranscriptDelta(val responseId: String, val delta: String) : RealtimeEvent
    data object ResponseDone : RealtimeEvent
}