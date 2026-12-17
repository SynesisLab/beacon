package dev.beacon.feature.playground

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.beacon.core.api.OwuiApi
import dev.beacon.core.api.dto.OwuiModel
import dev.beacon.core.data.SessionStore
import dev.beacon.core.sse.OwuiStreamParser
import dev.beacon.core.sse.SseFrameScanner
import dev.beacon.core.sse.StreamEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import javax.inject.Inject

/**
 * B15 playground (gap-analysis): the standalone completions/images playground
 * (web parity src/routes/(app)/playground — Chat / Completions / Images tabs,
 * Playground.svelte:60-90). Gated by the ADMIN role (Sidebar.svelte:486-487 —
 * `$user?.role === 'admin'`), NOT a config flag: the row vanishes for
 * non-admins exactly like every capability gate.
 *
 * The chat/completions tabs ride the SAME transport as the main chat
 * (`POST /api/chat/completions`, SSE) but are EPHEMERAL — no Room, no
 * branches, no chat id (web parity: Chat.svelte keeps `messages = []` in
 * local state). The Images tab POSTs /api/v1/images/generations {prompt}
 * (images.py:544-551; 403 when ENABLE_IMAGE_GENERATION is off).
 */
data class PlaygroundUi(
    val isAdmin: Boolean = false,
    val models: List<OwuiModel> = emptyList(),
    val selectedModelId: String? = null,
    /** Chat tab: the ephemeral message list (role = "user" | "assistant"). */
    val chatMessages: List<PlaygroundMessage> = emptyList(),
    val chatStreaming: Boolean = false,
    val systemPrompt: String = "",
    /** Completions tab: the streaming text-completion area. */
    val completionText: String = "",
    val completionStreaming: Boolean = false,
    /** Images tab: generated image URLs (newest first, web parity
     *  Images.svelte:92 `[...result, ...generatedImages]`). */
    val generatedImages: List<String> = emptyList(),
    val imagesLoading: Boolean = false,
    val error: String? = null,
)

data class PlaygroundMessage(val id: String, val role: String, val text: String)

@HiltViewModel
class PlaygroundViewModel @Inject constructor(
    private val api: OwuiApi,
    private val session: SessionStore,
    private val json: Json,
) : ViewModel() {
    private val _ui = MutableStateFlow(PlaygroundUi())
    val ui: StateFlow<PlaygroundUi> = _ui

    private var chatCall: Call? = null
    private var completionCall: Call? = null
    private var messageSeq = 0

    init {
        // The admin gate is a USER ROLE, not a config flag (Sidebar.svelte:
        // 486-487). Read it from the session snapshot.
        _ui.update { it.copy(isAdmin = session.settingsSnapshot().userRole == "admin") }
    }

    /** Loads the model picker (non-hidden models; the first becomes the pick). */
    fun refresh() {
        viewModelScope.launch {
            try {
                val page = api.models()
                val visible = page.items.filterNot { it.hidden }
                _ui.update {
                    it.copy(
                        models = visible,
                        selectedModelId = it.selectedModelId?.takeIf { id -> visible.any { m -> m.id == id } }
                            ?: visible.firstOrNull()?.id,
                    )
                }
            } catch (_: Exception) {
                // The picker stays empty; the tabs still render.
            }
        }
    }

    fun selectModel(id: String) {
        _ui.update { it.copy(selectedModelId = id) }
    }

    fun setSystemPrompt(text: String) {
        _ui.update { it.copy(systemPrompt = text) }
    }

    /** Chat tab: appends the user message + streams the assistant reply. */
    fun sendChat(text: String) {
        if (text.isBlank()) return
        val model = _ui.value.selectedModelId ?: return
        messageSeq += 1
        val userMsg = PlaygroundMessage("u-$messageSeq", "user", text)
        messageSeq += 1
        val assistantId = "a-$messageSeq"
        _ui.update {
            it.copy(
                chatMessages = it.chatMessages + userMsg + PlaygroundMessage(assistantId, "assistant", ""),
                chatStreaming = true,
                error = null,
            )
        }
        val history = _ui.value.chatMessages.dropLast(2) + userMsg
        val body = buildJsonObject {
            put("model", model)
            put("stream", true)
            put("messages", buildMessagesList(history, _ui.value.systemPrompt))
        }
        chatCall = api.streamingCompletion(json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), body))
        viewModelScope.launch {
            drainCompletion(chatCall!!) { delta ->
                _ui.update { ui ->
                    ui.copy(
                        chatMessages = ui.chatMessages.map { m ->
                            if (m.id == assistantId) m.copy(text = m.text + delta) else m
                        },
                    )
                }
            }
            _ui.update { it.copy(chatStreaming = false) }
        }
    }

    /** Completions tab: streams a text completion into the area. */
    fun sendCompletion(text: String) {
        if (text.isBlank()) return
        val model = _ui.value.selectedModelId ?: return
        _ui.update { it.copy(completionStreaming = true, error = null) }
        val body = buildJsonObject {
            put("model", model)
            put("stream", true)
            put(
                "messages",
                kotlinx.serialization.json.JsonArray(
                    listOf(
                        buildJsonObject {
                            put("role", "assistant")
                            put("content", text)
                        },
                    ),
                ),
            )
        }
        completionCall = api.streamingCompletion(json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), body))
        viewModelScope.launch {
            drainCompletion(completionCall!!) { delta ->
                _ui.update { it.copy(completionText = it.completionText + delta) }
            }
            _ui.update { it.copy(completionStreaming = false) }
        }
    }

    /** Images tab: POST /api/v1/images/generations {prompt} → URL list. */
    fun generateImages(prompt: String) {
        if (prompt.isBlank()) return
        _ui.update { it.copy(imagesLoading = true, error = null) }
        viewModelScope.launch {
            try {
                val urls = api.imageGenerations(prompt)
                _ui.update { it.copy(generatedImages = urls + it.generatedImages, imagesLoading = false) }
            } catch (e: Exception) {
                _ui.update { it.copy(imagesLoading = false, error = e.message ?: "Generation failed.") }
            }
        }
    }

    /** Stops the in-flight chat/completion stream (the web's stopResponse). */
    fun stop() {
        chatCall?.cancel()
        completionCall?.cancel()
        _ui.update { it.copy(chatStreaming = false, completionStreaming = false) }
    }

    /** The wire messages array: optional system prompt + the history. */
    private fun buildMessagesList(history: List<PlaygroundMessage>, system: String): kotlinx.serialization.json.JsonArray {
        val items = mutableListOf<kotlinx.serialization.json.JsonObject>()
        if (system.isNotBlank()) {
            items.add(buildJsonObject {
                put("role", "system")
                put("content", system)
            })
        }
        history.forEach { m ->
            items.add(buildJsonObject {
                put("role", m.role)
                put("content", m.text)
            })
        }
        return kotlinx.serialization.json.JsonArray(items)
    }

    /**
     * Drains one completion call: SSE → SseFrameScanner → OwuiStreamParser →
     * Content deltas (the SAME fold the engine uses, minus branches/Room).
     * Plain-JSON bodies buffer and parse as one frame (§6.1 jsonCompletion).
     */
    private suspend fun drainCompletion(call: Call, onContent: (String) -> Unit) = withContext(Dispatchers.IO) {
        val parser = OwuiStreamParser(json)
        val scanner = SseFrameScanner()
        runCatching {
            call.execute().use { response ->
                val body = response.body ?: return@use
                val contentType = response.header("Content-Type")
                if (contentType?.contains("text/event-stream") == true) {
                    val source = body.source()
                    val chunk = ByteArray(8192)
                    while (!source.exhausted()) {
                        val read = source.inputStream().read(chunk)
                        if (read <= 0) break
                        scanner.feed(chunk.copyOf(read)).forEach { frame ->
                            parser.onFrame(frame).forEach { event ->
                                if (event is StreamEvent.Content) onContent(event.text)
                            }
                        }
                    }
                    scanner.flush().forEach { frame ->
                        parser.onFrame(frame).forEach { event ->
                            if (event is StreamEvent.Content) onContent(event.text)
                        }
                    }
                } else {
                    val text = body.string()
                    parser.onFrame(SseFrameScanner.Frame(null, text)).forEach { event ->
                        if (event is StreamEvent.Content) onContent(event.text)
                    }
                }
            }
        }
    }
}