package dev.beacon.feature.chat

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.serialization.json.Json
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.beacon.core.api.FilesApi
import dev.beacon.core.api.OwuiApi
import dev.beacon.core.api.dto.OwuiModel
import dev.beacon.core.chat.ChatEngine
import dev.beacon.core.chat.ChatEngineFactory
import dev.beacon.core.chat.FileAttachment
import dev.beacon.core.chat.WebpageUrls
import dev.beacon.core.data.SessionStore
import dev.beacon.core.data.UploadQueue
import dev.beacon.core.data.modelNameFor
import dev.beacon.core.data.parseChipCsv
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.serialization.json.put
import javax.inject.Inject

/**
 * Per-chat session screen: one [ChatEngine] + the model picker + attachments
 * (M3-d; the upload rides the WorkManager queue with retry/backoff,).
 * Model fallback chain (user request): pick → user setting → server's
 * `default_models` (/api/config) → the first model.
 */
@HiltViewModel
class ChatViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val factory: ChatEngineFactory,
    private val api: OwuiApi,
    private val files: FilesApi,
    private val session: SessionStore,
    @ApplicationContext private val appContext: Context,
    private val uploads: UploadQueue,
    private val terminals: dev.beacon.core.api.MachinesApi,
    private val realtime: dev.beacon.core.network.realtime.RealtimeCallClient,
) : ViewModel() {

    data class Attachment(
        val name: String,
        val mime: String = "",
        /** Local document/photo source. Null for a webpage attachment. */
        val uri: android.net.Uri? = null,
        /** Absolute HTTP(S) source; processed by retrieval/process/url at send time. */
        val webUrl: String? = null,
    )

    data class UiState(
        val engine: ChatEngine.ChatUiModel = ChatEngine.ChatUiModel(),
        val models: List<OwuiModel> = emptyList(),
        val selectedModelId: String? = null,
        val draft: String = "",
        /** HtmlCard panes share the app client (same-origin auth, §11). */
        val httpClient: okhttp3.OkHttpClient? = null,
        val instanceUrl: String? = null,
        /** The admin's artifact-embed CSP (`ui.iframe_csp`), if the server sends one. */
        val iframeCsp: String? = null,
        /** B18 · the admin's response watermark (`ui.response_watermark`), appended
         *  to every response's text (ResponseMessage.svelte:261-262). Null = none. */
        val watermark: String? = null,
        /** B19 · Google Drive picker credentials (`google_drive` config block,
         *  main.py:2627-2630). Null = connector unconfigured. */
        val googleDrive: dev.beacon.core.api.dto.GoogleDriveConfig? = null,
        /** B19 · OneDrive picker credentials (`onedrive` config block,
         *  main.py:2631-2636). Null = connector unconfigured. */
        val oneDrive: dev.beacon.core.api.dto.OneDriveConfig? = null,
        /** §9.1: a background sync found changes — show the Updated pill. */
        val updatedPill: Boolean = false,
        val attachments: List<Attachment> = emptyList(),
        val uploading: Boolean = false,
        val attachmentError: String? = null,
        /** §9.3 composer toggles + gates (hidden when the server doesn't expose them). */
        val toggles: Toggles = Toggles(),
        val tempMode: Boolean = false,
        val featuresGate: dev.beacon.core.api.dto.Features? = null,
        /** §8 voice state (the composer's mic + surfaced service errors). */
        val mic: MicState = MicState.Idle,
        val micError: String? = null,
        val micAvailable: Boolean = false,
        /** C1 · voice call mode — true when `audio.realtime.enabled` (main.py:
         *  2599-2603) AND the mic permission is granted. The composer's call
         *  chip hides otherwise (hide, don't crash). */
        val callAvailable: Boolean = false,
        /** Boot cache (ServerSettings, 2026-11-06): paints chip gates/flags and
         *  the resolved model NAME before the defaults chain lands. */
        val cachedSettings: dev.beacon.core.data.ServerSettings? = null,
        /** /api/config default_prompt_suggestions → the hero's ≤3 ✦ chips (mockup 01). */
        val promptSuggestions: List<dev.beacon.core.api.dto.PromptSuggestion> = emptyList(),
        /** Selected reasoning effort (request `params.reasoning_effort`); null = server default. */
        val reasoningEffort: String? = null,
    ) {
        /** Display label: name when known → boot-cache name → the id. */
        val modelLabel: String?
            get() = models.firstOrNull { it.id == selectedModelId }?.name
                ?: cachedSettings?.modelNameFor(selectedModelId)
                ?: selectedModelId
    }

    private val engine: ChatEngine = factory.create()
    private val modelsState = MutableStateFlow<List<OwuiModel>>(emptyList())
    private val selected = MutableStateFlow<String?>(session.settingsSnapshot().selectedModelId)
    private val draft = MutableStateFlow("")
    private val justUpdated = MutableStateFlow(false)
    private val attachments = MutableStateFlow<List<Attachment>>(emptyList())
    private val uploading = MutableStateFlow(false)
    private val attachmentError = MutableStateFlow<String?>(null)
    private val toggles = MutableStateFlow(Toggles())
    /** Persisted reasoning effort; applied to the engine at boot and on change. */
    private val reasoningEffortFlow = MutableStateFlow<String?>(
        session.settingsSnapshot().reasoningEffort,
    )
    private val tempMode = MutableStateFlow(false)
    private val micState = MutableStateFlow<MicState>(MicState.Idle)
    private val micError = MutableStateFlow<String?>(null)
    private var dictationBase: String? = null
    /** The gate rides the combine as a REAL flow — a var read inside the lambda
     *  only paints when another input happens to re-emit afterwards
     *  (the vanishing toggle chips, 2026-11-03). */
    private val configFeaturesFlow = MutableStateFlow<dev.beacon.core.api.dto.Features?>(null)
    /** ui.iframe_csp (admin CSP for artifact/embed cards) rides the /api/config fetch. */
    private val iframeCspFlow = MutableStateFlow<String?>(null)
    /** B18 · ui.response_watermark (admin footer appended to every response). */
    private val watermarkFlow = MutableStateFlow<String?>(null)
    /** B19 · drive connector credentials ride the /api/config fetch (the picker
     *  sheets read them off UiState — googleDrive / oneDrive). */
    private val googleDriveFlow = MutableStateFlow<dev.beacon.core.api.dto.GoogleDriveConfig?>(null)
    private val oneDriveFlow = MutableStateFlow<dev.beacon.core.api.dto.OneDriveConfig?>(null)
    /** C1 · audio.realtime.enabled (main.py:2599-2603) — the voice-call gate.
     *  Null = not fetched yet; false/absent = the call chip hides. */
    private val audioCallFlow = MutableStateFlow<Boolean?>(null)
    private var serverDefault: String? = null
    /** Boot cache seed (hot snapshot): the returning session paints instantly. */
    private val cachedSettings = MutableStateFlow<dev.beacon.core.data.ServerSettings?>(
        session.settingsSnapshot().takeIf { it.isOnboarded },
    )
    private val httpClient = api.publicClient()
    private val instanceUrl = session.instanceUrlSnapshot()

    /** /api/config default_prompt_suggestions (ui.prompt_suggestions). */
    private val promptSuggestionsFlow = MutableStateFlow<List<dev.beacon.core.api.dto.PromptSuggestion>>(emptyList())

    val ui: StateFlow<UiState> =
        combine(
            engine.state,
            modelsState,
            selected,
            draft,
            justUpdated,
            attachments,
            uploading,
            attachmentError,
            toggles,
            tempMode,
            micState,
            micError,
            configFeaturesFlow,
            iframeCspFlow,
            cachedSettings,
            promptSuggestionsFlow,
            reasoningEffortFlow,
            watermarkFlow,
            googleDriveFlow,
            oneDriveFlow,
            audioCallFlow,
        ) { values ->
            @Suppress("UNCHECKED_CAST")
            UiState(
                engine = values[0] as ChatEngine.ChatUiModel,
                models = values[1] as List<OwuiModel>,
                selectedModelId = values[2] as String?,
                draft = values[3] as String,
                httpClient = httpClient,
                instanceUrl = instanceUrl,
                updatedPill = values[4] as Boolean,
                attachments = values[5] as List<Attachment>,
                uploading = values[6] as Boolean,
                attachmentError = values[7] as String?,
                toggles = values[8] as Toggles,
                tempMode = values[9] as Boolean,
                // Chip visibility at boot = the CACHED gates (the live config
                // replaces them when the fetch lands).
                featuresGate = (values[12] as dev.beacon.core.api.dto.Features?)
                    ?: cachedBootGate(values[14] as dev.beacon.core.data.ServerSettings?),
                mic = values[10] as MicState,
                micError = values[11] as String?,
                iframeCsp = values[13] as String?,
                cachedSettings = values[14] as dev.beacon.core.data.ServerSettings?,
                promptSuggestions = values[15] as List<dev.beacon.core.api.dto.PromptSuggestion>,
                reasoningEffort = values[16] as String?,
                watermark = values[17] as String?,
                googleDrive = values[18] as dev.beacon.core.api.dto.GoogleDriveConfig?,
                oneDrive = values[19] as dev.beacon.core.api.dto.OneDriveConfig?,
                // C1: the call chip shows when the server enables realtime audio
                // (the tap requests the mic permission, like the mic button).
                callAvailable = (values[20] as Boolean?) == true,
                // §8.5: the mic STAYS visible; the tap requests the permission
                // (a hidden mic would never produce the prompt).
                micAvailable = true,
            )
        }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), UiState(engine = engine.state.value))

    init {
        engine.reasoningEffort = session.settingsSnapshot().reasoningEffort
        val cache = session.settingsSnapshot()
        // Boot cache seed (2026-11-06): the chips paint with the LAST session's
        // server-determined defaults instead of blank-then-pop; the fresh chain
        // ORs over this at applyModelDefaults.
        val seedIds = dev.beacon.core.data.parseChipCsv(cache.cachedChipDefaults)
        if (cache.cachedChipDefaults != null) {
            toggles.value = Toggles(
                webSearch = "web" in seedIds,
                imageGeneration = "image" in seedIds,
                videoGeneration = "video" in seedIds,
                codeInterpreter = "code" in seedIds,
                openTerminal = "terminal" in seedIds,
            )
        }
        viewModelScope.launch {
            // §9.3 share-target: pre-fill the draft when shared into Beacon.
            ShareSeed.pending?.let { seed ->
                ShareSeed.pending = null
                draft.value = seed
            }
            engine.load(savedStateHandle.get<String>(KEY_CHAT)?.takeUnless { it == NEW_CHAT })

            fetchDefaults()
            applyModelDefaults(selected.value)
            selected.value = selected.value ?: serverDefault
            applyModelDefaults(selected.value)
            persistDefaultsCache()
            // One retry pass when the first round landed empty (boot-race
            // networks); the app-resume re-entry covers later failures.
            if (modelsState.value.isEmpty() || configFeaturesFlow.value == null) {
                kotlinx.coroutines.delay(12_000)
                fetchDefaults()
                applyModelDefaults(selected.value)
                persistDefaultsCache()
            }
        }
        // (the voice partials collector starts per-dictation in startDictation —
        // a construction-time collect here would see the not-yet-initialized
        // `voice` property: the crash on 2026-11-02's device log.)
    }

    /** Write the boot cache: names json + chip defaults/gates csv. */
    private suspend fun persistDefaultsCache() {
        val names = kotlinx.serialization.json.buildJsonObject {
            modelsState.value.forEach { model ->
                put(model.id, kotlinx.serialization.json.JsonPrimitive(model.name ?: model.id))
            }
        }
        session.update { base ->
            base.copy(
                modelNamesJson = names.toString(),
                cachedChipDefaults = dev.beacon.core.data.chipsCsv(
                    buildList {
                        if (toggles.value.webSearch) add("web")
                        if (toggles.value.imageGeneration) add("image")
                        if (toggles.value.videoGeneration) add("video")
                        if (toggles.value.codeInterpreter) add("code")
                        if (toggles.value.openTerminal) add("terminal")
                    },
                ),
                cachedChipGates = dev.beacon.core.data.chipsCsv(
                    buildList {
                        val gate = configFeaturesFlow.value
                        if (gate != null) {
                            if (gate.enable_web_search == true) add("web")
                            if (gate.enable_image_generation == true) add("image")
                            if (gate.enable_video_generation == true) add("video")
                            if (gate.enable_code_interpreter == true) add("code")
                            if (gate.machinesEnabled == true) add("tool_servers")
                        }
                    },
                ),
            )
        }
    }

    /** A partial Features from the cached gates (chip visibility at boot). */
    private fun cachedBootGate(settings: dev.beacon.core.data.ServerSettings?): dev.beacon.core.api.dto.Features? {
        val csv = dev.beacon.core.data.parseChipCsv(settings?.cachedChipGates)
        if (settings?.cachedChipGates == null) return null
        return dev.beacon.core.api.dto.Features(
            enable_web_search = "web" in csv,
            enable_image_generation = "image" in csv,
            enable_video_generation = "video" in csv,
            enable_code_interpreter = "code" in csv,
            enable_tool_servers = "tool_servers" in csv,
        )
    }

    /**
     * The defaults chain, fetched INDEPENDENTLY and softly: any single failed
     * call no longer cancels the rest (device log 2026-11-03 — one throw
     * inside the old runCatching left every chip de-defaulted for the whole
     * session, with no retry).
     */
    private suspend fun fetchDefaults() {
        kotlinx.coroutines.coroutineScope {
            val models = async { runCatching { api.models().items }.getOrNull() }
            val config = async { runCatching { api.config() }.getOrNull() }
            val global = async { runCatching { api.globalDefaultFeatureIds() }.getOrNull() }
            val settings = async { runCatching { api.userSettings() }.getOrNull() }
            models.await()?.let { modelsState.value = it }
            config.await()?.also {
                configFeaturesFlow.value = it.features
                promptSuggestionsFlow.value = it.default_prompt_suggestions.orEmpty()
                // OWUI admin-assigned default: "model-a,model-b" list → first id
                serverDefault = it.default_models
                    ?.split(',')?.firstOrNull()?.trim()
                    ?.takeIf { id -> id.isNotEmpty() }
                // §7.2: honor the admin's artifact-embed CSP when present.
                iframeCspFlow.value = it.ui?.iframe_csp?.takeIf { csp -> csp.isNotBlank() }
                // B18: honor the admin's response watermark when present.
                watermarkFlow.value = it.ui?.response_watermark?.takeIf { w -> w.isNotBlank() }
                // B19: drive connector credentials for the picker sheets.
                googleDriveFlow.value = it.google_drive
                oneDriveFlow.value = it.onedrive
                // C1: the realtime voice-call gate (audio.realtime.enabled).
                audioCallFlow.value = it.audio?.realtime?.enabled
            }
            global.await()?.let { globalDefaultFeatureIds = it.orEmpty() }
            settings.await()?.let { userSettingsSnapshot = it }
        }
    }

    fun setDraft(value: String) {
        draft.value = value
    }

    /** A hero prompt chip (mockup 01): prefill + send immediately. */
    fun sendPrompt(text: String) {
        draft.value = text
        send()
    }

    fun attach(name: String, mime: String, uri: android.net.Uri) {
        attachmentError.value = null
        attachments.value = attachments.value + Attachment(name, mime, uri)
    }

    /**
     * Add the valid, unique HTTP(S) URLs from the webpage dialog. The dialog
     * stays open when this returns false so the composer can show the error.
     */
    fun attachWebpages(input: String): Boolean {
        val urls = WebpageUrls.parse(input)
        if (urls.isEmpty()) {
            attachmentError.value = "Enter at least one valid HTTP or HTTPS URL."
            return false
        }
        attachmentError.value = null
        attachments.value = attachments.value + urls.map { url ->
            Attachment(name = url, webUrl = url)
        }
        return true
    }

    fun removeAttachment(entry: Attachment) {
        attachments.value = attachments.value - entry
    }

    /** §9.3 composer toggles, gated by the server's config capabilities. */
    data class Toggles(
        val webSearch: Boolean = false,
        val imageGeneration: Boolean = false,
        /** B14: the generate_video builtin rides the next send (request
         *  features.video_generation); gated by enable_video_generation. */
        val videoGeneration: Boolean = false,
        val codeInterpreter: Boolean = false,
        /** Open Terminal attach (⊕ sheet): the next send carries the selected
         *  terminal server (terminal_id + features.open_terminal). */
        val openTerminal: Boolean = false,
    )

    fun toggleWebSearch() {
        toggles.value = toggles.value.copy(webSearch = !toggles.value.webSearch)
    }

    fun toggleImageGeneration() {
        toggles.value = toggles.value.copy(imageGeneration = !toggles.value.imageGeneration)
    }

    fun toggleVideoGeneration() {
        toggles.value = toggles.value.copy(videoGeneration = !toggles.value.videoGeneration)
    }

    fun toggleCodeInterpreter() {
        val next = !toggles.value.codeInterpreter
        toggles.value = toggles.value.copy(
            codeInterpreter = next,
            // Terminal/code share one slot (user request 2026-11-17): enabling
            // the interpreter drops any terminal attach — the sheet hides its
            // chip and nothing terminal-ish rides the send.
            openTerminal = toggles.value.openTerminal && !next,
        )
    }

    /** Open Terminal servers + the picked one (⊕ sheet selector). The list is
     *  fetched when the toggle first turns on; failures leave it empty and a
     *  re-toggle retries. */
    private val terminalServersFlow = MutableStateFlow<List<dev.beacon.core.api.Machine>>(emptyList())
    private val selectedTerminalFlow = MutableStateFlow<String?>(null)
    val terminalServers: StateFlow<List<dev.beacon.core.api.Machine>> = terminalServersFlow
    val selectedTerminalId: StateFlow<String?> = selectedTerminalFlow

    fun toggleOpenTerminal() {
        val next = !toggles.value.openTerminal
        toggles.value = if (next) {
            // Web parity: the terminal replaces the code interpreter, never rides with it.
            toggles.value.copy(openTerminal = true, codeInterpreter = false)
        } else {
            toggles.value.copy(openTerminal = false)
        }
        if (next) refreshTerminalServers()
    }

    fun selectTerminal(id: String) {
        selectedTerminalFlow.value = id
    }

    private fun refreshTerminalServers() {
        viewModelScope.launch {
            runCatching { terminals.servers() }.onSuccess { list ->
                terminalServersFlow.value = list
                val current = selectedTerminalFlow.value
                if (current == null || list.none { it.id == current }) {
                    selectedTerminalFlow.value = list.firstOrNull()?.id
                }
            }
        }
    }

    fun toggleTempMode() {
        tempMode.value = !tempMode.value
    }

    /** Model sheet's Effort row: null/blank = server default ("Recommended"). */
    fun setReasoningEffort(effort: String?) {
        val e = effort?.takeIf { it.isNotBlank() }
        reasoningEffortFlow.value = e
        engine.reasoningEffort = e
        viewModelScope.launch { session.update { it.copy(reasoningEffort = e) } }
    }

    private fun currentFeatures(): dev.beacon.core.chat.Features {
        // open_terminal stays NULL when off — the key is omitted from the wire
        // entirely (unverified keys never ride default requests), true only
        // when toggled on and the server exposes tool servers.
        val terminalRides = toggles.value.openTerminal &&
            (configFeaturesFlow.value?.machinesEnabled ?: true)
        return dev.beacon.core.chat.Features(
            web_search = toggles.value.webSearch && (configFeaturesFlow.value?.enable_web_search ?: true),
            image_generation = toggles.value.imageGeneration && (configFeaturesFlow.value?.enable_image_generation ?: true),
            video_generation = toggles.value.videoGeneration && (configFeaturesFlow.value?.enable_video_generation ?: true),
            code_interpreter = toggles.value.codeInterpreter && (configFeaturesFlow.value?.enable_code_interpreter ?: true),
            open_terminal = if (terminalRides) true else null,
        )
    }

    fun send() {
        val originalDraft = draft.value
        val text = originalDraft.trim()
        if (text.isEmpty() || uploading.value) return
        val modelId = resolveModel() ?: return
        val pending = attachments.value.toList()
        if (pending.isEmpty()) {
            try {
                val accepted = engine.send(
                    text,
                    modelId,
                    features = currentFeatures(),
                    temporary = tempMode.value,
                    toolIds = toolSelection.value.toList(),
                    skillIds = skillSelection.value.toList(),
                    // Open Terminal attach: the picked server rides only while the toggle is on.
                    terminalId = selectedTerminalFlow.value.takeIf { toggles.value.openTerminal },
                )
                // Clear only after the engine accepted the handoff. A throw or
                // a busy-engine rejection leaves the original text for retry.
                if (accepted) {
                    draft.value = ""
                } else {
                    draft.value = originalDraft
                    attachmentError.value = "Couldn't send the message — try again."
                }
            } catch (e: Exception) {
                draft.value = originalDraft
                attachmentError.value = e.message ?: "Couldn't send the message — try again."
            }
            return
        }

        // Attachments resolve before the completion request. Local files use
        // the upload queue; webpages use retrieval/process/url. Both produce
        // the same FileAttachment wire model (Chat.svelte:2588-2652).
        // Keep both the draft and chips until the send handoff succeeds.
        uploading.value = true
        attachmentError.value = null
        viewModelScope.launch {
            val uploaded = ArrayList<FileAttachment>(pending.size)
            try {
                for (entry in pending) {
                    val webUrl = entry.webUrl
                    if (webUrl != null) {
                        val response = files.processUrl(webUrl)
                        uploaded.add(FileAttachment.fromProcessUrl(webUrl, response))
                        continue
                    }

                    val uri = entry.uri
                    if (uri == null) {
                        attachmentError.value = "Couldn't read ${entry.name} — try re-attaching."
                        return@launch
                    }
                    val resolvedMime = entry.mime.ifBlank {
                        appContext.contentResolver.getType(uri) ?: "application/octet-stream"
                    }
                    val bytes = appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    if (bytes == null) {
                        attachmentError.value = "Couldn't read ${entry.name} — try re-attaching."
                        return@launch
                    }
                    val id = uploads.upload(UploadQueue.Entry(entry.name, resolvedMime, ""), bytes)
                    if (id == null) {
                        attachmentError.value = "${entry.name} failed to upload (queued for retry) — resend to try again."
                        return@launch
                    }
                    uploaded.add(FileAttachment(id = id, name = entry.name))
                }
                val accepted = engine.send(
                    text,
                    modelId,
                    uploaded,
                    features = currentFeatures(),
                    temporary = tempMode.value,
                    toolIds = toolSelection.value.toList(),
                    skillIds = skillSelection.value.toList(),
                    terminalId = selectedTerminalFlow.value.takeIf { toggles.value.openTerminal },
                )
                if (accepted) {
                    draft.value = ""
                    attachments.value = emptyList()
                } else {
                    draft.value = originalDraft
                    attachmentError.value = "Couldn't send the message — try again."
                }
            } catch (e: Exception) {
                draft.value = originalDraft
                attachmentError.value = e.message ?: "Attachment failed"
            } finally {
                uploading.value = false
            }
        }
    }

    fun stop() = engine.stop()

    /** M4-d3: the model's ask_user interaction (rendered by InputPromptDialog). */
    val inputPrompt: kotlinx.coroutines.flow.StateFlow<ChatEngine.InputRequest?> =
        engine.inputPrompt

    fun answerInput(answers: Map<String, String>) = engine.answerInput(answers)

    fun cancelInput() = engine.cancelInput()

    /** M4 approval: the pending non-ask_user tool call (rendered by ToolApprovalDialog). */
    val toolApproval: kotlinx.coroutines.flow.StateFlow<ChatEngine.ToolApprovalRequest?> =
        engine.toolApproval

    fun approveToolCall() = engine.approveToolCall()

    fun rejectToolCall() = engine.rejectToolCall()

    /** Live socket confirmation, input, and MCP elicitation queue. */
    val hostInteractions: kotlinx.coroutines.flow.StateFlow<List<dev.beacon.core.chat.HostInteractionRequest>> =
        engine.hostInteractions

    fun confirmHostInteraction(id: String) = engine.resolveHostInteraction(
        id,
        kotlinx.serialization.json.JsonPrimitive(true),
    )

    fun cancelHostInteraction(id: String) = engine.cancelHostInteraction(id)

    fun submitHostInput(id: String, value: String) = engine.submitHostInput(id, value)

    fun respondToElicitation(
        id: String,
        action: String,
        content: kotlinx.serialization.json.JsonObject? = null,
    ) = engine.respondToElicitation(id, action, content)

    /** M4: the interceptor's dead-credential flag → the re-auth banner. */
    val authExpired: kotlinx.coroutines.flow.StateFlow<Boolean> = session.authExpired

    /** display_file auto-open: terminal:display_file resolved against the fold. */
    val fileDisplays: kotlinx.coroutines.flow.SharedFlow<dev.beacon.core.render.ChatPart.File> =
        engine.fileDisplays

    fun signOutNow() {
        viewModelScope.launch { session.signOut() }
    }

    /**
     * +New chat while ALREADY on the chat/new surface (launchSingleTop makes
     * the navigate a no-op): reset the engine + composer so the surface is a
     * genuinely fresh chat.
     */
    fun resetForNewChat() {
        draft.value = ""
        attachments.value = emptyList()
        uploading.value = false
        attachmentError.value = null
        toggles.value = Toggles()
        tempMode.value = false
        viewModelScope.launch { engine.load(null) }
    }

    /** Lifecycle hook: silent reconciler sync on app resume (§9.1/§9.2). */
    fun onAppResume() {
        viewModelScope.launch {
            try {
                if (engine.sync()) justUpdated.value = true
            } catch (_: Exception) {
            }
        }
    }

    /** §9.1: true right after a background sync found changes (Updated pill). */
    val updatedPill: StateFlow<Boolean> = justUpdated

    fun clearUpdatedPill() {
        justUpdated.value = false
    }

    /**
     * §9.1 flick-to-refetch gesture → silent sync. Live streams keep their
     * §9.1 immunity; a HUNG one (silent ≥ HANG_SILENCE_MS) is aborted and
     * re-synced — the user's escape hatch for a stuck generation (2026-11-06).
     */
    fun flickRefetch() {
        // Nothing on screen (landing / brand-new chat, no message sent yet):
        // there is nothing on the server to refetch (user report 2026-11-06)
        // — skip the sync entirely. A busy stream is exempt: the flick is
        // then the hang rescue (§9.1).
        val snap = engine.state.value
        if (snap.messages.isEmpty() && !snap.busy) return
        viewModelScope.launch {
            syncing.value = true
            try {
                if (engine.flickSync()) justUpdated.value = true
            } catch (_: Exception) {
            } finally {
                syncing.value = false
            }
        }
    }

    /** True while a flick-triggered re-sync is actually on the wire — the
     *  ChatScreen "Syncing…" pill rides this (user request 2026-11-06), not
     *  a fixed 600 ms bounce. */
    val syncing: kotlinx.coroutines.flow.MutableStateFlow<Boolean> =
        kotlinx.coroutines.flow.MutableStateFlow(false)

    fun chooseModel(modelId: String) {
        selected.value = modelId
        applyModelDefaults(modelId)
        viewModelScope.launch {
            session.update { it.copy(selectedModelId = modelId) }
        }
    }

    /**
     * OWUI per-model defaults (Chat.svelte:1114-1118; utils/automations.py:186):
     * a feature's chip starts ON when the SELECTED MODEL lists it in
     * defaultFeatureIds (and it's gate-enabled server-side). Re-applied per
     * model change, not per send (the user's manual taps stay sticky).
     */
    private var defaultsAppliedFor: String? = null

    /** The admin's global defaultFeatureIds (configs/models/defaults). */
    private var globalDefaultFeatureIds: List<String> = emptyList()

    /** The raw users/user/settings object (diag + on/off reads). */
    private var userSettingsSnapshot: kotlinx.serialization.json.JsonObject? = null

    private fun alwaysOn(value: kotlinx.serialization.json.JsonElement?): Boolean =
        when (value) {
            is kotlinx.serialization.json.JsonPrimitive -> when {
                !value.isString ->
                    // boolean (content "true"/"false") or numeric 1/0
                    value.content.lowercase() == "true" || value.content == "1"
                else -> value.content.lowercase() in setOf("always", "enabled", "on", "true", "1")
            }
            else -> false
        }

    private fun alwaysOnFeature(settings: kotlinx.serialization.json.JsonObject?, feature: String): Boolean {
        val ui = settings?.get("ui") as? kotlinx.serialization.json.JsonObject ?: return false
        val legacyKey = when (feature) {
            "web_search" -> "webSearchEnabled"
            "image_generation" -> "imageGenerationEnabled"
            "video_generation" -> "videoGenerationEnabled"
            else -> feature
        }
        return when (feature) {
            "web_search" -> ui["webSearch"]
            "image_generation" -> ui["imageGeneration"]
            "video_generation" -> ui["videoGeneration"]
            else -> null
        }?.let { alwaysOn(it) } == true ||
            alwaysOn(ui[legacyKey])
    }

    private fun applyModelDefaults(modelId: String?) {
        if (modelId == null || defaultsAppliedFor == modelId) return
        val model = modelsState.value.firstOrNull { it.id == modelId } ?: return
        val gate = configFeaturesFlow.value
        // The feature truth chain (web parity + 's quick-pill semantics):
        // 1) the caller's ui.<feature> 'always'-mode (users/user/settings),
        // 2) the model's merged defaultFeatureIds — own first, then the admin
        //    global (utils/models.py:373-388 merge covers either server),
        // 3) the model's declared capabilities (Anthony's editor flags),
        // ALL gate-checked by /api/config's same-flag.
        val own = model.info?.meta?.defaultFeatureIds
        val ids = own ?: globalDefaultFeatureIds
        val caps = model.info?.meta?.capabilities ?: model.meta?.capabilities
        val gateOn = { feature: String ->
            gate?.let { f -> when (feature) {
                "web_search" -> f.enable_web_search
                "image_generation" -> f.enable_image_generation
                "video_generation" -> f.enable_video_generation
                "code_interpreter" -> f.enable_code_interpreter
                "open_terminal" -> f.machinesEnabled
                else -> false
            } } == true
        }
        val capable = { feature: String -> when (feature) {
            "web_search" -> caps?.web_search
            "image_generation" -> caps?.image_generation
            "video_generation" -> caps?.video_generation
            "code_interpreter" -> caps?.code_interpreter
            // model.capabilities.terminal — the Open Terminal default-on flag
            // (MessageInput.svelte's ModelCapability union: 'terminal').
            "open_terminal" -> caps?.terminal
            else -> false
        } == true }
        val on = { feature: String ->
            // The model's default_feature_ids may spell the terminal either way
            // (builtin name "open_terminal" or plain "terminal" — both seen).
            val listed = when (feature) {
                "open_terminal" -> ids.any { it == "open_terminal" || it == "terminal" }
                else -> ids.contains(feature)
            }
            (alwaysOnFeature(userSettingsSnapshot, feature) || listed || capable(feature)) &&
                gateOn(feature)
        }
        android.util.Log.d(
            "BeaconDefaults",
            "model=$modelId own=$own global=$globalDefaultFeatureIds " +
                "caps=$caps ui=${userSettingsSnapshot?.get("ui")} " +
                "gate(webSearch=${gate?.enable_web_search},image=${gate?.enable_image_generation}," +
                "code=${gate?.enable_code_interpreter},toolsrv=${gate?.machinesEnabled})",
        )
        // Open Terminal is FULLY model-driven (user request 2026-11-17):
        // on iff the model's capabilities.default_feature_ids declare the
        // terminal (id "open_terminal"/"terminal" or capabilities.terminal)
        // and the server exposes tool servers — no sticky OR, so a model
        // without it turns the attach back off.
        val terminalOn = on("open_terminal")
        toggles.value = Toggles(
            webSearch = on("web_search") || toggles.value.webSearch,
            imageGeneration = on("image_generation") || toggles.value.imageGeneration,
            videoGeneration = on("video_generation") || toggles.value.videoGeneration,
            // Web parity (MessageInput.svelte:1015): terminal and code
            // interpreter are mutually exclusive — terminal active wins.
            codeInterpreter = !terminalOn && (on("code_interpreter") || toggles.value.codeInterpreter),
            openTerminal = terminalOn,
        )
        if (toggles.value.openTerminal && terminalServersFlow.value.isEmpty()) {
            refreshTerminalServers()
        }
        // The model's default TOOLS + SKILLS selections (Chat.svelte:1121-1140):
        // meta.toolIds (or the caller's settings.tools when the meta has none),
        // meta.skillIds — carried monotone-sticky across model changes until
        // the composer grows a selection menu (M4+).
        val metaTools = model.default_tool_ids
        val userPinned = pinnedTools(userSettingsSnapshot)
        toolSelection.value = (toolSelection.value + metaTools + userPinned)
        skillSelection.value = (skillSelection.value + model.default_skill_ids)
        android.util.Log.d(
            "BeaconDefaults",
            "model=$modelId tools=${toolSelection.value} skills=${skillSelection.value}",
        )
        defaultsAppliedFor = modelId
    }

    /** The caller's user-settings pinned tools ($settings.tools on the web). */
    private fun pinnedTools(settings: kotlinx.serialization.json.JsonObject?): List<String> {
        val raw = settings?.get("tools") as? kotlinx.serialization.json.JsonArray ?: return emptyList()
        return raw.mapNotNull { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
    }

    /** The workspace-tool selection riding the wire (tool_ids). */
    private val toolSelection = MutableStateFlow(emptySet<String>())
    private val skillSelection = MutableStateFlow(emptySet<String>())

    /**
     * Web parity (utils/index.ts resolveDefaultModelIds + Chat.svelte
     * normalizeSelectedModels): per-chat pick first, then the account's saved
     * preference list (`$settings.models` — read from the synced user settings,
     * every id validated against AVAILABLE models), then the first non-hidden
     * model. Hidden models can never win a default — Selector.svelte:308.
     */
    private fun resolveModel(): String? {
        val models = modelsState.value
        fun available(id: String?): String? =
            id?.takeIf { wanted -> models.any { it.id == wanted && !it.hidden } }
                // The model list may not have arrived yet — accept the stored
                // pick as-is until the list lands (never block a send on it).
                ?: id?.takeIf { _ -> models.isEmpty() }
        val pick = available(selected.value)
            ?: session.settingsSnapshot().selectedModelId?.let { stored -> available(stored) }
        if (pick != null) return pick
        val prefs = userSettingsSnapshot?.get("models") as? kotlinx.serialization.json.JsonArray
        prefs.orEmpty().forEach { pref ->
            (pref as? kotlinx.serialization.json.JsonPrimitive)?.content?.let { id ->
                available(id)?.let { return it }
            }
        }
        // admin default_models (group-resolved server-side) → first available
        serverDefault?.let { sd -> available(sd)?.let { return it } }
        return models.firstOrNull { !it.hidden }?.id
    }

    // ── voice  ───────────────────────────────────

    sealed interface MicState {
        data object Idle : MicState
        data object OnDevice : MicState
        data object ServerRecording : MicState
    }

    private val voice = dev.beacon.core.speech.VoiceInput(appContext)
    private val audioApi = dev.beacon.core.api.AudioApi(
        api.publicClient(),
        kotlinx.serialization.json.Json { encodeDefaults = true; ignoreUnknownKeys = true },
        dev.beacon.core.api.InstanceSource { session.instanceUrlSnapshot() },
    )
    private val tts = dev.beacon.core.speech.TtsPlayer(audioApi)

    fun micAvailable(): Boolean = voice.hasPermission() &&
        android.speech.SpeechRecognizer.isRecognitionAvailable(appContext)

    fun micPermissionGranted(): Boolean = voice.hasPermission()

    // ── C1 · voice call mode ────────────────────────────────────────────────

    private val realtimeAudio = dev.beacon.core.network.realtime.RealtimeAudio(appContext)
    private val callJobs = mutableListOf<kotlinx.coroutines.Job>()

    /** audio.realtime.enabled — the call chip's gate (null = not fetched yet). */
    val callGate: StateFlow<Boolean?> = audioCallFlow.asStateFlow()

    /** The live call lifecycle (Idle / Connecting / Ready / Failed). */
    val callPhase: StateFlow<dev.beacon.core.network.realtime.CallPhase> = realtime.phase

    /** The live audio state (mute / user-speaking / assistant-speaking). */
    val callAudio: StateFlow<dev.beacon.core.network.realtime.CallAudioState> = realtime.audio

    /** The live transcripts (user STT + assistant TTS text). */
    val callTranscripts: StateFlow<dev.beacon.core.network.realtime.CallTranscripts> = realtime.transcripts

    /** True when the call chip should show (gate on + mic permission). */
    fun callAvailable(): Boolean = audioCallFlow.value == true && realtimeAudio.hasPermission()

    /** Starts a hands-free call: opens the realtime socket, captures the mic,
     *  plays the assistant's audio. Idempotent while a call is live. */
    fun startCall() {
        val phase = realtime.phase.value
        if (phase is dev.beacon.core.network.realtime.CallPhase.Connecting ||
            phase is dev.beacon.core.network.realtime.CallPhase.Ready
        ) {
            return
        }
        if (!realtimeAudio.hasPermission()) {
            toast("Microphone permission needed")
            return
        }
        if (!realtime.start()) return
        realtimeAudio.startPlayback()
        val micError = realtimeAudio.startCapture { realtime.feedMic(it) }
        if (micError != null) {
            toast(micError)
            realtime.end()
            return
        }
        callJobs += viewModelScope.launch {
            realtime.audioOut.collect { realtimeAudio.enqueuePlayback(it) }
        }
        callJobs += viewModelScope.launch {
            realtime.audio.collect { state ->
                // Barge-in: the user speaks → drop the queued assistant audio.
                if (state.userSpeaking) realtimeAudio.flushPlayback()
            }
        }
        callJobs += viewModelScope.launch {
            while (true) {
                kotlinx.coroutines.delay(30_000)
                if (realtime.phase.value is dev.beacon.core.network.realtime.CallPhase.Ready) {
                    realtime.ping()
                }
            }
        }
    }

    /** Ends the call (the overlay's end button / leaving the chat). */
    fun endCall() {
        realtime.end()
        realtimeAudio.stopCapture()
        realtimeAudio.stopPlayback()
        callJobs.forEach { it.cancel() }
        callJobs.clear()
    }

    /** Mute toggle — the mic keeps reading but [RealtimeCallClient.feedMic]
     *  drops chunks while muted (web parity: realtime.ts:365). */
    fun toggleCallMute() {
        realtime.setMuted(!realtime.audio.value.muted)
    }

    /** Regenerate with the resolved model (screen convenience); selections carry.
     *  An id = the PRESSED bubble → the version-tree branch at that location. */
    fun regenerate(atMessageId: String? = null) {
        val modelId = resolveModel() ?: return
        val tools = toolSelection.value.toList()
        val skills = skillSelection.value.toList()
        if (atMessageId == null) {
            engine.regenerate(modelId, toolIds = tools, skillIds = skills)
        } else {
            engine.regenerateAt(atMessageId, modelId, toolIds = tools, skillIds = skills)
        }
    }

    /**
     * §4/§9.3 edit-and-resend (0.3: the screen finally wires it — the engine
     * intent existed, no UI reached it): a sibling branch seeded by the edited
     * user turn, then a fresh completion under it. The engine's busy-guard +
     * optimistic pair cover the double-tap / mid-stream cases.
     */
    fun editAndResend(messageId: String, newContent: String) {
        if (newContent.isBlank()) return
        val modelId = resolveModel() ?: return
        engine.editAndRetry(
            messageId,
            newContent,
            modelId,
            toolIds = toolSelection.value.toList(),
            skillIds = skillSelection.value.toList(),
        )
    }

    /** §4: the branch stepper's ◀/▶ (engine: leaf walk + server tree save). */
    fun setBranch(holderId: String, index: Int) = engine.setBranch(holderId, index)

    /** Tap = on-device dictation with live partials. The permission request stays on the screen. */
    private var partialsJob: kotlinx.coroutines.Job? = null

    fun startDictation() {
        if (!voice.hasPermission()) return
        micError.value = null
        dictationBase = draft.value.trimEnd()
        val started = voice.startOnDevice { error -> if (error != null) micError.value = error }
        if (!started) {
            micState.value = MicState.Idle
            return
        }
        micState.value = MicState.OnDevice
        // Live partials stream into the composer only while dictating (§8.1).
        partialsJob = viewModelScope.launch {
            voice.partials().collect { partial ->
                when (partial) {
                    is dev.beacon.core.speech.VoicePartial.Partial ->
                        draft.value = ((dictationBase ?: "") + " " + partial.text).trimStart()
                    is dev.beacon.core.speech.VoicePartial.Final -> {
                        draft.value = ((dictationBase ?: "") + " " + partial.text).trimStart()
                        dictationBase = null
                        micState.value = MicState.Idle
                    }
                    null -> Unit
                }
            }
        }
    }

    fun stopDictation() {
        partialsJob?.cancel()
        partialsJob = null
        voice.stopOnDevice()
        micState.value = MicState.Idle
        dictationBase = null
    }

    /** Long-press = server mode: record → release → transcribe → draft. */
    fun startServerDictation() {
        val error = voice.startServerRecording()
        micState.value = if (error == null) MicState.ServerRecording else MicState.Idle
        micError.value = error
    }

    fun finishServerDictation() {
        if (micState.value != MicState.ServerRecording) return
        micState.value = MicState.Idle
        val bytes = voice.stopServerRecording() ?: run {
            micError.value = "Recording was empty."
            return
        }
        viewModelScope.launch {
            try {
                val text = audioApi.transcribe("beacon-dictation.wav", "audio/wav", bytes, null)
                    ?: "Transcription failed — check the server's STT engine."
                draft.value = (draft.value + " " + text).trim()
            } catch (e: Exception) {
                micError.value = e.message ?: "Transcription failed"
            }
        }
    }

    /** Read-aloud (server TTS). */
    fun readAloud(messageId: String, text: String) {
        viewModelScope.launch {
            val ok = runCatching {
                tts.speak(appContext, messageId, text)
            }.getOrDefault(false)
            if (!ok) micError.value = "The server's TTS engine is unavailable."
        }
    }

    fun rate(messageId: String, rating: Int) {
        engine.rate(messageId, rating)
    }

    /** Share a response out via Android's chooser (the OWUI share-equivalent on mobile). */
    fun share(messageText: String) {
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(android.content.Intent.EXTRA_TEXT, messageText)
        }
        appContext.startActivity(
            android.content.Intent.createChooser(intent, "Share response")
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    /**
     * Chat-level share (⋮ menu): POST /chats/{id}/share → `{origin}/s/{share_id}`
     * (chats.py:2083-2127; ShareChatModal.svelte:35). A server refusing the
     * chat.share permission reads as "not permitted" (401 at :2090).
     */
    /** C2 · share the chat link. [shareMode] is the sharing choice: null =
     *  "Clone only" (a frozen snapshot), "continue" = "Allow replies" (the
     *  recipient can keep the conversation going; ShareChatModal.svelte:193-194). */
    fun shareChatLink(shareMode: String? = null) {
        val chatId = engine.state.value.chatId ?: return
        viewModelScope.launch {
            val shareId = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                api.shareChat(chatId, shareMode)
            }
            if (shareId == null) {
                toast("Sharing isn't permitted on this server.")
                return@launch
            }
            val url = "${session.instanceUrlSnapshot().orEmpty()}/s/$shareId"
            val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(android.content.Intent.EXTRA_TEXT, url)
            }
            appContext.startActivity(
                android.content.Intent.createChooser(intent, "Share chat link")
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    /** B18 · share to the Open WebUI Community (gated by enable_community_sharing;
     *  ShareChatModal.svelte:42-52). The web opens openwebui.com/chats/upload in a
     *  new tab and postMessages the chat; mobile opens the upload page (the chat
     *  data rides the community site's own upload form). */
    fun shareCommunity() {
        appContext.startActivity(
            android.content.Intent(
                android.content.Intent.ACTION_VIEW,
                android.net.Uri.parse("https://openwebui.com/chats/upload"),
            ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    /** Export the active branch as Markdown onto the clipboard. */
    fun copyChatAsMarkdown() {
        val state = engine.state.value
        val md = buildString {
            append("# ").append(state.title ?: "Chat").append("\n\n")
            state.messages.forEach { m ->
                if (m.markdown.isBlank()) return@forEach
                append("**").append(if (m.role == "user") "You" else m.role).append(":**\n\n")
                append(m.markdown.trim()).append("\n\n")
            }
        }
        copyText(md, "Markdown copied")
    }

    /** Export the active branch as a JSON transcript onto the clipboard. */
    fun copyChatAsJson() {
        val state = engine.state.value
        val payload = kotlinx.serialization.json.buildJsonObject {
            put("title", state.title ?: "Chat")
            put(
                "messages",
                kotlinx.serialization.json.JsonArray(
                    state.messages.map { m ->
                        kotlinx.serialization.json.buildJsonObject {
                            put("role", m.role)
                            put("content", m.markdown)
                        }
                    },
                ),
            )
        }
        copyText(payload.toString(), "JSON copied")
    }

    private fun copyText(text: String, toastMessage: String) {
        val clipboard = appContext.getSystemService(android.content.ClipboardManager::class.java)
        clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("Beacon chat", text))
        toast(toastMessage)
    }

    private fun toast(message: String) {
        android.widget.Toast.makeText(appContext, message, android.widget.Toast.LENGTH_SHORT).show()
    }

    fun stopTts() = tts.stop()

    override fun onCleared() {
        engine.close()
        voice.release()
        tts.release()
        endCall()
        realtimeAudio.release()
        super.onCleared()
    }

    companion object {
        const val KEY_CHAT = "chatId"
        const val NEW_CHAT = "new"
    }
}

/** §9.3: the single-slot bridge between the Activity's share-intents and the chat screen. */
object ShareSeed {
    var pending: String? = null
    val requestCount = MutableStateFlow(0)

    /** C5 · the home-screen widget's tap-to-open chat: the chatId the widget
     *  requested + a counter the nav host collects (mirrors [requestCount]). */
    var openChatId: String? = null
    val openChatCount = MutableStateFlow(0)
}