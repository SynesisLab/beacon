package dev.beacon.feature.surfaces

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.beacon.core.api.ChannelRow
import dev.beacon.core.api.FolderRow
import dev.beacon.core.api.FileRow
import dev.beacon.core.api.KnowledgeRow
import dev.beacon.core.api.MemoryRow
import dev.beacon.core.api.NoteRow
import dev.beacon.core.api.OwuiApi
import dev.beacon.core.api.PromptRow
import dev.beacon.core.api.ToolRow
import dev.beacon.core.api.WorkspaceApis
import dev.beacon.core.api.dto.OwuiModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One drawer-surface state (M4-d1): the lists + the capability gates + the
 * account summary. The surfaces' fetches run PARALLEL with a 15s cap each; a
 * slow/failed surface degrades its rows, never the whole drawer (user report:
 * a sequentially-loaded surface could pin the spinner forever).
 */
@HiltViewModel
class SurfaceViewModel @Inject constructor(
    private val loader: WorkspaceApisLoader,
    private val apis: WorkspaceApis,
) : ViewModel() {
    val state: StateFlow<LoaderState> = loader.state

    init {
        loader.refresh()
    }

    fun refresh() = loader.refresh()

    // ── C4 · prompts write (gated by promptsWriteGate in the UI) ─────────────

    /** POST /api/v1/prompts/create → refresh the list. */
    fun createPrompt(command: String, name: String, content: String) {
        viewModelScope.launch {
            apis.createPrompt(command.trim(), name.trim(), content)
            loader.refreshPrompts()
        }
    }

    /** POST /api/v1/prompts/id/{id}/update → refresh the list. */
    fun updatePrompt(promptId: String, command: String, name: String, content: String) {
        viewModelScope.launch {
            apis.updatePrompt(promptId, command.trim(), name.trim(), content)
            loader.refreshPrompts()
        }
    }

    /** DELETE /api/v1/prompts/id/{id}/delete → refresh the list. */
    fun deletePrompt(promptId: String) {
        viewModelScope.launch {
            apis.deletePrompt(promptId)
            loader.refreshPrompts()
        }
    }

    // ── C4 · models presets write (gated by modelsGate in the UI) ────────────

    /** POST /api/v1/models/create → refresh the list. */
    fun createModel(id: String, baseModelId: String?, name: String, description: String) {
        viewModelScope.launch {
            apis.createModel(id.trim(), baseModelId, name.trim(), description)
            loader.refreshModels()
        }
    }

    /** POST /api/v1/models/model/update (id in the body) → refresh the list. */
    fun updateModel(id: String, baseModelId: String?, name: String, description: String) {
        viewModelScope.launch {
            apis.updateModel(id.trim(), baseModelId, name.trim(), description)
            loader.refreshModels()
        }
    }

    /** POST /api/v1/models/model/toggle?id= → refresh the list. */
    fun toggleModel(id: String) {
        viewModelScope.launch {
            apis.toggleModel(id)
            loader.refreshModels()
        }
    }

    /** POST /api/v1/models/model/delete {id} → refresh the list. */
    fun deleteModel(id: String) {
        viewModelScope.launch {
            apis.deleteModel(id)
            loader.refreshModels()
        }
    }
}

data class LoaderState(
    val loading: Boolean = true,
    val error: String? = null,
    val folders: List<FolderRow> = emptyList(),
    val notes: List<NoteRow> = emptyList(),
    val memories: List<MemoryRow> = emptyList(),
    val channels: List<ChannelRow> = emptyList(),
    val files: List<FileRow> = emptyList(),
    val prompts: List<PromptRow> = emptyList(),
    val tools: List<ToolRow> = emptyList(),
    val knowledge: List<KnowledgeRow> = emptyList(),
    /** C4 · the WORKSPACE models list (GET /api/v1/models/list — the web's
     *  Workspace Models section source, Models.svelte:211). Rows carry
     *  is_active + write_access. */
    val models: List<OwuiModel> = emptyList(),
    /** C4 · the base-model picker source: the chat registry
     *  (GET /api/models) minus machine-owned rows (web parity:
     *  stores/index.ts:110-111 + machines.ts:39). Feeds the create editor's
     *  base-model dropdown. */
    val baseModels: List<OwuiModel> = emptyList(),
    val accountName: String? = null,
    val accountEmail: String? = null,
    val foldersGate: Boolean = false,
    val notesGate: Boolean = false,
    val memoriesGate: Boolean = false,
    val channelsGate: Boolean = false,
    val workspaceGate: Boolean = false,
    /** tasks.enable (main.py:2414) — gates the Tasks sidebar/rail row + route. */
    val tasksGate: Boolean = false,
    /** automations.enable (main.py:2539) — gates the Automations row + route. */
    val automationsGate: Boolean = false,
    /** calendar.enable (main.py:2535) — gates the Calendar row + route. */
    val calendarGate: Boolean = false,
    /** teams.enable (main.py:2531) — gates the Teams row + route. */
    val teamsGate: Boolean = false,
    /** notifications.enable (main.py:2543; server default TRUE config.py:
     *  2197) — gates the Notifications row + route. Every inbox route 404s
     *  while the gate is off (routers/notifications.py:35-37). */
    val notificationsGate: Boolean = false,
    /** apps.enable (main.py:2534; server default FALSE config.py:2156) —
     *  gates the Apps row + route. Every route 404s while off
     *  (routers/apps.py:47-48). */
    val appsGate: Boolean = false,
    /** auth_sessions (main.py:2497) — gates the Sessions row + route.
     *  HARDCODED True on v0.14.0+; pre-0.14 servers omit the key (schema
     *  velocity → null → row hidden). */
    val sessionsGate: Boolean = false,
    /** channels.encryption.enable (main.py:2533; config.py:3359) — gates the
     *  encrypted-channel entry in ChannelChatScreen (the web's "Join encrypted
     *  chat" affordance, Channel.svelte:596-601). */
    val encryptedChannelsGate: Boolean = false,
    /** tether (main.py:2498 — ENABLE_WEBSOCKET_SUPPORT AND single-worker or
     *  redis) — gates the B16 tether feed (TetherClient + TetherCoordinator;
     *  the coordinator consumes this gate itself — no Settings row). */
    val tetherGate: Boolean = false,
    /** Per-user workspace permission `skills` — NOT a config flag: the session
     *  payload carries it (auths.py:256); gates the Workspace Skills section
     *  exactly like the web (Workspace.svelte:56). */
    val skillsGate: Boolean = false,
    /** C4 · per-user workspace permission `prompts` (Workspace.svelte:55) —
     *  gates the Workspace prompts WRITE affordances (＋ New prompt, edit /
     *  delete). Read stays visible regardless (the list is the read path). */
    val promptsWriteGate: Boolean = false,
    /** C4 · per-user workspace permission `models` (Workspace.svelte:53,161) —
     *  gates the Workspace Models section (list + write). */
    val modelsGate: Boolean = false,
)

@Singleton
class WorkspaceApisLoader @Inject constructor(
    private val apis: WorkspaceApis,
    private val session: dev.beacon.core.data.SessionStore,
    private val api: OwuiApi,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(LoaderState())
    val state: StateFlow<LoaderState> = _state

    init {
        scope.launch {
            // The account rows ride the session settings (onboarding-populated).
            launch {
                session.settings.collect { settings ->
                    _state.value = _state.value.copy(
                        accountName = settings.userName,
                        accountEmail = settings.signedInEmail,
                    )
                }
            }
            refresh()
        }
    }

    /** One capped, fault-isolated fetch; null rows on failure/timeouts. */
    private suspend fun <T> safeSlot(call: suspend () -> List<T>): List<T>? = try {
        withTimeout(15_000) { call() }
    } catch (_: Exception) {
        null
    }

    fun refresh() {
        scope.launch {
            _state.value = _state.value.copy(loading = true, error = null)
            // Gates from /api/config (the verified keys;).
            configGateJob = scope.launch {
                try {
                    val features = api.config().features
                    _state.value = _state.value.copy(
                        foldersGate = features?.enable_folders == true,
                        notesGate = features?.enable_notes == true,
                        memoriesGate = features?.enable_memories == true,
                        channelsGate = features?.enable_channels == true,
                        workspaceGate = features?.enable_tools == true || features?.enable_functions == true,
                        tasksGate = features?.enable_tasks == true,
                        automationsGate = features?.enable_automations == true,
                        calendarGate = features?.enable_calendar == true,
                        teamsGate = features?.enable_teams == true,
                        notificationsGate = features?.enable_notifications == true,
                        appsGate = features?.enable_apps == true,
                        sessionsGate = features?.auth_sessions == true,
                        encryptedChannelsGate = features?.enable_encrypted_channels == true,
                        tetherGate = features?.tether == true,
                    )
                } catch (_: Exception) {
                }
            }
            // The skills gate is PER-USER, not a config flag: the session
            // payload carries `permissions` (auths.py:256; get_permissions,
            // access_control/__init__.py:47-67). The web shows its Workspace
            // skills tab for `role === 'admin' || permissions.workspace.skills`
            // (Workspace.svelte:56) — same rule here.
            launch {
                runCatching { api.sessionUser() }.getOrNull()?.let { user ->
                    _state.value = _state.value.copy(
                        skillsGate = user.role == "admin" || user.permissions?.workspace?.skills == true,
                        promptsWriteGate = user.role == "admin" || user.permissions?.workspace?.prompts == true,
                        modelsGate = user.role == "admin" || user.permissions?.workspace?.models == true,
                    )
                }
            }

            val results = kotlinx.coroutines.coroutineScope {
                val f = async { safeSlot { apis.folders() } }
                val n = async { safeSlot { apis.notes() } }
                val me = async { safeSlot { apis.memories() } }
                val c = async { safeSlot { apis.channels() } }
                val fl = async { safeSlot { apis.files() } }
                val p = async { safeSlot { apis.prompts() } }
                val t = async { safeSlot { apis.tools() } }
                val k = async { safeSlot { apis.knowledge() } }
                val m = async { safeSlot { apis.workspaceModels() } }
                // C4 · the base-model picker source: the chat registry minus
                // machine-owned rows (web parity: stores/index.ts:110-111).
                val bm = async {
                    safeSlot {
                        api.models().items.filter { it.owned_by != "machine" && it.owned_by != "terminal" }
                    }
                }
                val all = awaitAll(f, n, me, c, fl, p, t, k, m, bm)
                @Suppress("UNCHECKED_CAST")
                all as List<List<Any>?>
            }
            val timedOut = results.count { it == null }
            _state.value = _state.value.copy(
                loading = false,
                folders = (results[0] as List<FolderRow>?) ?: _state.value.folders,
                notes = (results[1] as List<NoteRow>?) ?: _state.value.notes,
                memories = (results[2] as List<MemoryRow>?) ?: _state.value.memories,
                channels = (results[3] as List<ChannelRow>?) ?: _state.value.channels,
                files = (results[4] as List<FileRow>?) ?: _state.value.files,
                prompts = (results[5] as List<PromptRow>?) ?: _state.value.prompts,
                tools = (results[6] as List<ToolRow>?) ?: _state.value.tools,
                knowledge = (results[7] as List<KnowledgeRow>?) ?: _state.value.knowledge,
                models = (results[8] as List<OwuiModel>?) ?: _state.value.models,
                baseModels = (results[9] as List<OwuiModel>?) ?: _state.value.baseModels,
                error = if (timedOut > 0) {
                    "One or more surfaces timed out — pull down to reload."
                } else {
                    null
                },
            )
        }
    }

    private var configGateJob: kotlinx.coroutines.Job? = null

    /** C4 · re-fetch ONLY the prompts list after a write (no full-refresh flash). */
    fun refreshPrompts() {
        scope.launch {
            safeSlot { apis.prompts() }?.let { rows ->
                _state.value = _state.value.copy(prompts = rows)
            }
        }
    }

    /** C4 · re-fetch ONLY the models list after a write (no full-refresh flash). */
    fun refreshModels() {
        scope.launch {
            safeSlot { apis.workspaceModels() }?.let { rows ->
                _state.value = _state.value.copy(models = rows)
            }
        }
    }
}