package dev.beacon.feature.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.beacon.core.api.OwuiApi
import dev.beacon.core.api.ChatsApi
import dev.beacon.core.api.FolderRow
import dev.beacon.core.api.WorkspaceApis
import dev.beacon.core.api.dto.BannerRow
import dev.beacon.core.api.dto.ChatTagRow
import dev.beacon.core.data.ChatRepository
import dev.beacon.core.data.SessionStore
import dev.beacon.core.data.local.ChatEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * Chats home (UI v2.0 §4.2, tab 1 / START destination): Room-backed chat rows
 * (Pinned / Folders / date groups come from the state-driven screen), folders
 * CRUD, search, row actions, pagination. The drawer's recents REPLACED —
 * one path to the data.
 */
@HiltViewModel
class ChatsHomeViewModel @Inject constructor(
    private val repository: ChatRepository,
    private val apis: WorkspaceApis,
    private val owui: OwuiApi,
    private val chats: ChatsApi,
    private val session: SessionStore,
) : ViewModel() {

    data class UiState(
        val chats: List<ChatEntity> = emptyList(),
        val folders: List<FolderRow> = emptyList(),
        val loading: Boolean = false,
        val error: String? = null,
        /** Server-side search query (GET /api/v1/chats/search, chats.py:900). */
        val search: String = "",
        /** C3 · every tag the user has used (GET /chats/all/tags) — filter chips. */
        val tags: List<ChatTagRow> = emptyList(),
        /** C3 · the active tag filter (a tag NAME); null = no filter. */
        val tagFilter: String? = null,
        /** C3 · the chat whose tag editor is open (null = closed). */
        val tagEditorChatId: String? = null,
        /** C3 · the open editor's current tags (GET /{id}/tags, server-authoritative). */
        val tagEditorTags: List<String> = emptyList(),
    )

    private data class Load(val loading: Boolean = true, val error: String? = null)

    private val roomChats = repository.observeChats()
    private val load = MutableStateFlow(Load())
    private val foldersFlow = MutableStateFlow<List<FolderRow>>(emptyList())
    private val searchFlow = MutableStateFlow("")
    /** Server search hits for the active query; null = blank query or request failed (→ local filter). */
    private val serverSearchFlow = MutableStateFlow<List<ChatEntity>?>(null)
    /** C3 · every tag the user has used (GET /chats/all/tags) — the filter chips. */
    private val tagsFlow = MutableStateFlow<List<ChatTagRow>>(emptyList())
    /** C3 · the active tag filter (a tag NAME); null = no filter. */
    private val tagFilterFlow = MutableStateFlow<String?>(null)
    /** C3 · the chat whose tag editor is open (null = closed). */
    private val tagEditorChatIdFlow = MutableStateFlow<String?>(null)
    /** C3 · the open editor's current tags (server-authoritative). */
    private val tagEditorTagsFlow = MutableStateFlow<List<String>>(emptyList())
    /** GET /api/v1/configs/banners rows minus the ids dismissed on-device. */
    private val bannersFlow = MutableStateFlow<List<BannerRow>>(emptyList())
    private var dismissedBanners: Set<String> = emptySet()
    private var page = 1
    private var exhausted = false

    private companion object {
        /** Cooldown for the ambient (quiet) list refreshes: 10s. */
        const val QUIET_REFRESH_COOLDOWN_MS = 10_000L
    }

    init {
        refresh()
        refreshTags()
        viewModelScope.launch {
            dismissedBanners = session.settings.first().dismissedBannerIds.orEmpty().toSet()
            refreshBanners()
        }
        // Debounced server search (chats.py:900); on failure fall back to the
        // local Room filter so the field never goes dead offline.
        viewModelScope.launch {
            searchFlow
                .debounce(300)
                .distinctUntilChanged()
                .collectLatest { q ->
                    val query = q.trim()
                    serverSearchFlow.value = if (query.isBlank()) {
                        null
                    } else {
                        runCatching { repository.searchServer(query) }.getOrNull()
                    }
                }
        }
    }

    /** Intermediate bundles — kotlinx.coroutines has no >5 typed combine overload. */
    private data class BaseUi(
        val chats: List<ChatEntity>,
        val folders: List<FolderRow>,
        val search: String,
        val serverSearch: List<ChatEntity>?,
        val load: Load,
    )

    private data class TagUi(val tags: List<ChatTagRow>, val tagFilter: String?)

    private data class EditorUi(val chatId: String?, val tags: List<String>)

    val ui: StateFlow<UiState> = combine(
        combine(roomChats, foldersFlow, searchFlow, serverSearchFlow, load) { chats, folders, search, serverSearch, l ->
            BaseUi(chats, folders, search, serverSearch, l)
        },
        combine(tagsFlow, tagFilterFlow) { tags, tagFilter -> TagUi(tags, tagFilter) },
        combine(tagEditorChatIdFlow, tagEditorTagsFlow) { chatId, tags -> EditorUi(chatId, tags) },
    ) { base, tagUi, editorUi ->
        val q = base.search.trim()
        val searched = when {
            q.isBlank() -> base.chats
            base.serverSearch != null -> base.serverSearch
            else -> base.chats.filter { it.title.contains(q, ignoreCase = true) }
        }
        UiState(
            chats = tagUi.tagFilter?.let { tf -> searched.filter { it.tags.contains(tf) } } ?: searched,
            folders = if (q.isBlank()) base.folders else base.folders.filter { it.name.contains(q, ignoreCase = true) },
            loading = base.load.loading,
            error = base.load.error,
            search = base.search,
            tags = tagUi.tags,
            tagFilter = tagUi.tagFilter,
            tagEditorChatId = editorUi.chatId,
            tagEditorTags = editorUi.tags,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), UiState())

    /** Home banner strip (GET /api/v1/configs/banners, routers/configs.py:505). */
    val banners: StateFlow<List<BannerRow>> = bannersFlow.asStateFlow()

    /** Permanently (device-side) hide a dismissible banner by id. */
    fun dismissBanner(id: String) {
        dismissedBanners += id
        bannersFlow.value = bannersFlow.value.filterNot { it.id == id }
        viewModelScope.launch {
            session.update { it.copy(dismissedBannerIds = dismissedBanners.toList()) }
        }
    }

    /** Independent of the chat fetch (defaults-chain rule): a banner failure
     *  never blanks the list. Re-fetched after open / pull-refresh. */
    private suspend fun refreshBanners() {
        bannersFlow.value = runCatching { apis.banners() }
            .getOrElse { e ->
                timber.log.Timber.w(e, "banners fetch failed")
                bannersFlow.value
            }
            .filterNot { it.id in dismissedBanners }
    }

    fun setSearch(q: String) {
        searchFlow.value = q
    }

    // ── C3 · tags (filter + manual tagging) ──────────────────────────────────

    /** GET /api/v1/chats/all/tags → the filter chips + editor suggestions.
     *  Independent fetch (defaults-chain rule): a failure never blanks the list. */
    fun refreshTags() {
        viewModelScope.launch {
            tagsFlow.value = runCatching { chats.allTags() }
                .getOrElse { e ->
                    timber.log.Timber.w(e, "tags fetch failed")
                    tagsFlow.value
                }
        }
    }

    /** Toggle the tag filter (a tag NAME); null clears it. */
    fun setTagFilter(tag: String?) {
        tagFilterFlow.value = if (tagFilterFlow.value == tag) null else tag
    }

    /** Open the tag editor for [chatId]: load its server tags (GET /{id}/tags). */
    fun openTagEditor(chatId: String) {
        tagEditorChatIdFlow.value = chatId
        tagEditorTagsFlow.value = emptyList()
        viewModelScope.launch {
            tagEditorTagsFlow.value = runCatching { chats.chatTags(chatId).map { it.name } }
                .getOrDefault(emptyList())
        }
    }

    fun closeTagEditor() {
        tagEditorChatIdFlow.value = null
        tagEditorTagsFlow.value = emptyList()
    }

    /** POST /{id}/tags {name} → persist the refreshed names to Room + refresh chips. */
    fun addTag(chatId: String, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            runCatching { chats.addTag(chatId, trimmed) }
                .onSuccess { rows ->
                    val names = rows.map { it.name }
                    repository.setChatTags(chatId, names)
                    tagEditorTagsFlow.value = names
                }
                .onFailure { timber.log.Timber.w(it, "addTag failed") }
            refreshTags()
        }
    }

    /** DELETE /{id}/tags {name} → persist the refreshed names to Room + refresh chips. */
    fun deleteTag(chatId: String, name: String) {
        viewModelScope.launch {
            runCatching { chats.deleteTag(chatId, name) }
                .onSuccess { rows ->
                    val names = rows.map { it.name }
                    repository.setChatTags(chatId, names)
                    tagEditorTagsFlow.value = names
                }
                .onFailure { timber.log.Timber.w(it, "deleteTag failed") }
            refreshTags()
        }
    }

    fun refresh() {
        viewModelScope.launch {
            load.value = Load(loading = true)
            // Independent fetches (defaults-chain rule): a folder failure must
            // not blank the chat list.
            val chats = runCatching { repository.refreshChats(page = 1) }
            if (chats.isFailure) {
                timber.log.Timber.w(chats.exceptionOrNull(), "chats refresh failed")
            }
            page = 1
            exhausted = false
            foldersFlow.value = runCatching { apis.folders() }
                .getOrElse { e ->
                    timber.log.Timber.w(e, "folders fetch failed")
                    foldersFlow.value
                }
            load.value = Load(loading = false, error = chats.exceptionOrNull()?.message)
        }
    }

    /** Infinite scroll (§9.3): next chat page when the list end is reached. */
    fun loadNextPage() {
        if (exhausted || load.value.loading) return
        viewModelScope.launch {
            try {
                val before = repository.chatsCount()
                repository.refreshChats(page = page + 1)
                val after = repository.chatsCount()
                if (after == before) exhausted = true else page += 1
            } catch (_: Exception) {
                exhausted = true
            }
        }
    }

    /**
     * Ambient refresh for the chats surfaces (drawer open, rail popover,
     * home re-entry): throttled on [lastQuietRefreshAt] so repeated opens
     * never hammer the list endpoint, silent — Room already shows the last
     * known rows — and error-swallowed (offline = keep the cache, no banner).
     */
    private var lastQuietRefreshAt: Long = 0L

    fun refreshQuiet() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastQuietRefreshAt < QUIET_REFRESH_COOLDOWN_MS) return
        lastQuietRefreshAt = now
        viewModelScope.launch {
            runCatching { repository.refreshChats(page = 1) }
            runCatching { apis.folders() }
        }
    }

    fun togglePin(chatId: String) = viewModelScope.launch { repository.togglePin(chatId) }

    fun toggleArchive(chatId: String) = viewModelScope.launch { repository.toggleArchive(chatId) }

    fun delete(chatId: String) = viewModelScope.launch { repository.deleteChat(chatId) }

    /** POST /api/v1/chats/{id}/share → the {origin}/s/{share_id} link. */
    suspend fun shareLink(chatId: String): String? = runCatching { owui.shareChat(chatId) }.getOrNull()

    /** Folder writes (SurfaceWriteViewModel parity); lists re-read after. */
    fun createFolder(name: String, onDone: () -> Unit = {}) {
        viewModelScope.launch {
            runCatching { apis.createFolder(name) }
            foldersFlow.value = runCatching { apis.folders() }.getOrDefault(foldersFlow.value)
            onDone()
        }
    }

    fun renameFolder(folderId: String, name: String, onDone: () -> Unit = {}) {
        viewModelScope.launch {
            runCatching { apis.renameFolder(folderId, name) }
            foldersFlow.value = runCatching { apis.folders() }.getOrDefault(foldersFlow.value)
            onDone()
        }
    }

    fun deleteFolder(folderId: String, onDone: () -> Unit = {}) {
        viewModelScope.launch {
            runCatching { apis.deleteFolder(folderId) }
            foldersFlow.value = runCatching { apis.folders() }.getOrDefault(foldersFlow.value)
            onDone()
        }
    }
}
