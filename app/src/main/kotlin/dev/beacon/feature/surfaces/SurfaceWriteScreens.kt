package dev.beacon.feature.surfaces

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.beacon.core.api.ChannelMessageRow
import dev.beacon.core.api.WorkspaceApis
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * M4-d2: the write-flow surfaces (user request: "folders, notes, channels…
 * don't work — complete them") — folders create/rename/delete + the folder's
 * chats; notes create/read/write (TipTap doc round-trip); channel read/post.
 */
@HiltViewModel
class SurfaceWriteViewModel @Inject constructor(
    private val apis: WorkspaceApis,
    private val chatsApi: dev.beacon.core.api.ChatsApi,
    private val appsApi: dev.beacon.core.api.AppsApis,
    private val socket: dev.beacon.core.network.socket.OwuiSocket,
) : ViewModel() {

    data class UiState(
        val busy: Boolean = false,
        val error: String? = null,
        /** Lite rows from the paged folder-list route (/folder/{id}/list) —
         *  the full-tree route OOM'd on large folders (0.3 report). */
        val folderChats: List<dev.beacon.core.api.dto.ChatsListRow> = emptyList(),
        /** true = a page came back empty; the list is complete. */
        val folderChatsExhausted: Boolean = false,
        val archived: List<dev.beacon.core.api.dto.ChatsListRow> = emptyList(),
        val archivedExhausted: Boolean = false,
        val channelMessages: List<ChannelMessageRow> = emptyList(),
        val note: Pair<String, String>? = null, // title to plain content
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    private fun set(reducer: UiState.() -> UiState) {
        _state.value = _state.value.reducer()
    }

    // ── folders ─────────────────────────────────────────────────────────────

    fun createFolder(name: String, onDone: () -> Unit) {
        async { apis.createFolder(name) }.invokeOnCompletion { onDone() }
    }

    fun deleteFolder(folderId: String, onDone: () -> Unit) {
        async { apis.deleteFolder(folderId) }.invokeOnCompletion { onDone() }
    }

    fun renameFolder(folderId: String, name: String, onDone: () -> Unit) {
        async { apis.renameFolder(folderId, name) }.invokeOnCompletion { onDone() }
    }

    /**
     * Folder chats, PAGED lite rows: the first [EAGER_PAGES] pages land with
     * the initial screen (small folders complete in one round); the screen's
     * scroll-end calls [loadMoreFolderChats]. The old single-shot full-tree
     * fetch killed large folders (0.3 report): /folder/{id} returned every
     * chat's whole history; the lite /list rows decode in microseconds.
     */
    fun folderChats(folderId: String) {
        activeFolderId = folderId
        folderPage = 0
        folderExhausted = false
        viewModelScope.launch {
            set { copy(busy = true, error = null, folderChats = emptyList(), folderChatsExhausted = false) }
            try {
                val rows = ArrayList<dev.beacon.core.api.dto.ChatsListRow>()
                var exhausted = false
                repeat(EAGER_PAGES) {
                    if (exhausted) return@repeat
                    val page = withTimeoutSafe { apis.folderChats(folderId, ++folderPage) }
                    if (page == null) {
                        set { copy(error = "Couldn't reach the folder list — pull to retry.") }
                        return@launch
                    }
                    rows += page
                    // A short page = no more data (60/page on 0.6.x, 10 on newer).
                    if (page.size < PAGE_HINT) exhausted = true
                }
                set {
                    copy(busy = false, folderChats = rows, folderChatsExhausted = exhausted)
                }
            } catch (e: Exception) {
                set { copy(busy = false, error = e.message) }
            }
        }
    }

    fun loadMoreFolderChats() {
        val folderId = activeFolderId ?: return
        if (folderExhausted || _state.value.busy || loadMoreRunning) return
        loadMoreRunning = true
        viewModelScope.launch {
            try {
                val page = runCatching { apis.folderChats(folderId, folderPage + 1) }.getOrNull()
                if (page != null) {
                    folderPage += 1
                    if (page.size < PAGE_HINT || page.isEmpty()) folderExhausted = true
                    set { copy(folderChats = folderChats + page, folderChatsExhausted = folderExhausted) }
                }
            } catch (_: Exception) {
            } finally {
                loadMoreRunning = false
            }
        }
    }

    /** The chat list may have moved in/out of the archive after unrearchiving. */
    var activeFolderId: String? = null
    private var folderPage = 0
    private var folderExhausted = false
    private var loadMoreRunning = false

    // ── archived chats (0.3: the parity surface for OWUI's archive) ─────────

    fun archivedChats() {
        archivedPage = 0
        archivedExhausted = false
        viewModelScope.launch {
            set { copy(busy = true, error = null, archived = emptyList(), archivedExhausted = false) }
            try {
                val rows = ArrayList<dev.beacon.core.api.dto.ChatsListRow>()
                var exhausted = false
                repeat(EAGER_PAGES) {
                    if (exhausted) return@repeat
                    val page = withTimeoutSafe { apis.archivedChats(++archivedPage) }
                    if (page == null) return@launch
                    rows += page
                    if (page.size < PAGE_HINT) exhausted = true
                }
                set { copy(busy = false, archived = rows, archivedExhausted = exhausted) }
            } catch (e: Exception) {
                set { copy(busy = false, error = e.message) }
            }
        }
    }

    /** Unarchive = the same toggle route that archives (POST /{id}/archive). */
    fun unarchiveChat(chatId: String, onDone: () -> Unit) {
        viewModelScope.launch {
            runCatching { chatsApi.archive(chatId) }
            set { copy(archived = archived.filterNot { it.id == chatId }) }
            onDone()
        }
    }

    fun loadMoreArchivedChats() {
        if (archivedExhausted || _state.value.busy || loadMoreRunning) return
        loadMoreRunning = true
        viewModelScope.launch {
            try {
                val page = runCatching { apis.archivedChats(archivedPage + 1) }.getOrNull()
                if (page != null) {
                    archivedPage += 1
                    if (page.size < PAGE_HINT || page.isEmpty()) archivedExhausted = true
                    set { copy(archived = archived + page, archivedExhausted = archivedExhausted) }
                }
            } catch (_: Exception) {
            } finally {
                loadMoreRunning = false
            }
        }
    }

    private var archivedPage = 0
    private var archivedExhausted = false    // ── notes ────────────────────────────────────────────────────────────────

    fun loadNote(noteId: String) {
        viewModelScope.launch {
            set { copy(busy = true, error = null) }
            try {
                val loaded = withTimeoutSafe { apis.note(noteId) }
                set { copy(busy = false, note = loaded) }
            } catch (e: Exception) {
                set { copy(busy = false, error = e.message) }
            }
        }
    }

    fun saveNote(noteId: String, title: String, content: String, onSaved: () -> Unit) {
        viewModelScope.launch {
            set { copy(busy = true) }
            val ok = runCatching { apis.updateNote(noteId, title, content) }.getOrDefault(false)
            set { copy(busy = false, error = if (ok) null else "Saving failed") }
            if (ok) onSaved()
        }
    }

    fun createNote(title: String, content: String, onDone: (String?) -> Unit) {
        viewModelScope.launch {
            val id = runCatching { apis.createNote(title, content) }.getOrNull()
            onDone(id)
        }
    }

    fun deleteNote(noteId: String, onDone: () -> Unit) {
        async { apis.deleteNote(noteId) }.invokeOnCompletion { onDone() }
    }

    fun pinNote(noteId: String, onDone: () -> Unit) {
        async { apis.pinNote(noteId) }.invokeOnCompletion { onDone() }
    }

    // ── memories ─────────────────────────────────────────────────────────────

    fun createMemory(content: String, onDone: () -> Unit) {
        async { apis.addMemory(content) }.invokeOnCompletion { onDone() }
    }

    fun updateMemory(id: String, content: String, onDone: () -> Unit) {
        async { apis.updateMemory(id, content) }.invokeOnCompletion { onDone() }
    }

    fun deleteMemory(id: String, onDone: () -> Unit) {
        async { apis.deleteMemory(id) }.invokeOnCompletion { onDone() }
    }

    fun clearMemories(onDone: () -> Unit) {
        async { apis.deleteAllMemories() }.invokeOnCompletion { onDone() }
    }

    // ── channels ─────────────────────────────────────────────────────────────

    fun channelMessages(channelId: String) {
        viewModelScope.launch {
            set { copy(busy = true, error = null) }
            activeChannelId = channelId
            try {
                val messages = withTimeoutSafe { apis.channelMessages(channelId) }
                set { copy(busy = false, channelMessages = messages ?: emptyList()) }
            } catch (e: Exception) {
                set { copy(busy = false, error = e.message) }
            }
        }
    }

    /**
     * LIVE CHANNEL EVENTS (M4): the server emits `events:channel` to the
     * `channel:{id}` room on every post (channels.py:1440-1455; the user's
     * socket session joins its channel rooms at user-join, socket/main.py:
     * 670-675). The open screen folds them by REFETCHING the open channel —
     * debounced, so bursts collapse into one read; the row key dedupes.
     */
    private var activeChannelId: String? = null
    private var lastChannelRefetch = 0L
    private var channelEventsJob: Job? = null

    init {
        channelEventsJob = viewModelScope.launch {
            socket.events.collect { envelope ->
                val id = envelope.channelId
                if (id == null || id != activeChannelId) return@collect
                val type = (envelope.data["type"] as? kotlinx.serialization.json.JsonPrimitive)?.content
                if (type != "message" && type != "message:reply") return@collect
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastChannelRefetch < 300) return@collect
                lastChannelRefetch = now
                refetchChannel(id)
            }
        }
    }

    /** A live-event refresh: NO busy spinner, silent failures (the socket
     *  bursts may be several; the next one retries). */
    private fun refetchChannel(channelId: String) = viewModelScope.launch {
        try {
            val messages = withTimeoutSafe { apis.channelMessages(channelId) }
            if (messages != null) set { copy(channelMessages = messages) }
        } catch (_: Exception) {
        }
    }

    fun postChannelMessage(channelId: String, content: String) {
        if (content.isBlank()) return
        viewModelScope.launch {
            set { copy(busy = true) }
            val tempId = java.util.UUID.randomUUID().toString()
            val ok = runCatching { apis.postChannelMessage(channelId, content, tempId) }.getOrDefault(false)
            set { copy(busy = false, error = if (ok) null else "Posting failed") }
            if (ok) channelMessages(channelId)
        }
    }

    /**
     * B10 app interaction (routers/apps.py:249-279): POST
     * /api/v1/apps/{app_id}/interactions {message_id, action_id} — the server
     * invokes the app server over the signed channel and may CREATE a
     * channel-visible message or UPDATE the source (utils/apps.py:576-584),
     * so the channel refetches after a successful call (the {type:'ack'}
     * answer changes nothing visible, but the refetch is one read either
     * way). A stale/unknown action answers 400/404 and surfaces as an error.
     */
    fun interact(appId: String, messageId: String, actionId: String, channelId: String) {
        viewModelScope.launch {
            set { copy(busy = true, error = null) }
            val result = runCatching { appsApi.interact(appId, messageId, actionId) }
            set {
                copy(
                    busy = false,
                    error = result.exceptionOrNull()?.message?.let { "App action failed" },
                )
            }
            if (result.isSuccess) channelMessages(channelId)
        }
    }

    private fun async(block: suspend () -> Unit) = viewModelScope.launch {
        try {
            block()
        } catch (e: Exception) {
            set { copy(error = e.message) }
        }
    }

    private suspend fun <T> withTimeoutSafe(block: suspend () -> T): T? = try {
        kotlinx.coroutines.withTimeout(15_000) { block() }
    } catch (_: Exception) {
        null
    }

    companion object {
        /** Pages requested eagerly for a paged list; the rest rides scroll-end. */
        const val EAGER_PAGES = 3
        /** A page at or below this = probably the last (10 = newer-server limit). */
        const val PAGE_HINT = 10
    }
}

// ── Surface screens (compose) ────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FoldersScreen(
    writeModel: SurfaceWriteViewModel,
    loaderState: LoaderState,
    onBack: () -> Unit,
    onOpenFolderChats: (String) -> Unit,
    /** Re-fetch the listing after a mutation (M4 fix: the list went stale). */
    onChanged: () -> Unit = {},
) {
    val state by writeModel.state.collectAsStateWithLifecycle()
    var createOpen by remember { mutableStateOf(false) }
    var menuFor by remember { mutableStateOf<Pair<String, String>?>(null) } // id to name

    Scaffold(
        topBar = { SurfaceTopBar("Folders", onBack) },
        floatingActionButton = {
            FloatingActionButton(onClick = { createOpen = true }) {
                Icon(Icons.Filled.Add, contentDescription = "New folder")
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().fillMaxWidth()) {
            if (loaderState.folders.isEmpty() && !loaderState.loading) {
                HintRow("No folders yet — create one with +.")
            }
            LazyColumn {
                items(loaderState.folders, key = { it.id }) { folder ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenFolderChats(folder.id) }
                            .padding(horizontal = 20.dp, vertical = 14.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(folder.name, style = MaterialTheme.typography.titleMedium)
                            if (folder.unread_count > 0) {
                                Text(
                                    "${folder.unread_count} new",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                        TextButton(onClick = { menuFor = folder.id to folder.name }) { Text("Rename") }
                        TextButton(onClick = { writeModel.deleteFolder(folder.id) { onChanged() } }) { Text("Delete") }
                    }
                    HorizontalDivider()
                }
            }
        }
    }

    if (createOpen || menuFor != null) {
        val existingName = menuFor?.second.orEmpty()
        NameDialog(
            title = if (createOpen) "New folder" else "Rename folder",
            initial = existingName,
            confirmLabel = "Save",
            onDismiss = { createOpen = false; menuFor = null },
            onConfirm = { value ->
                if (createOpen) {
                    writeModel.createFolder(value) { createOpen = false; onChanged() }
                } else {
                    menuFor?.let { (id, _) -> writeModel.renameFolder(id, value) { menuFor = null; onChanged() } }
                }
            },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun FolderChatsScreen(
    writeModel: SurfaceWriteViewModel,
    folderName: String,
    onBack: () -> Unit,
    onOpenChat: (String) -> Unit,
) {
    val state by writeModel.state.collectAsStateWithLifecycle()
    androidx.compose.runtime.LaunchedEffect(Unit) {
        // the chat's folder id arrives via the route's call
    }
    Scaffold(
        topBar = { SurfaceTopBar(folderName.ifBlank { "Folder" }, onBack) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (state.busy) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            state.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp))
            }
            val listState = androidx.compose.foundation.lazy.rememberLazyListState()
            // Scroll-end → the next lite page (large folders load > 1 page).
            androidx.compose.runtime.LaunchedEffect(listState, state.folderChats.size) {
                val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: return@LaunchedEffect
                val total = state.folderChats.size
                if (!state.folderChatsExhausted && total > 0 && last >= total - 4) {
                    writeModel.loadMoreFolderChats()
                }
            }
            LazyColumn(state = listState) {
                items(
                    state.folderChats,
                    key = { it.id },
                ) { chat ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenChat(chat.id) }
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                chat.title.ifBlank { "Untitled" },
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                            chat.updated_at?.let { ts ->
                                epochToMillis(ts)?.let { ms ->
                                    Text(
                                        java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(ms)),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                    HorizontalDivider()
                }
            }
            if (state.folderChats.isEmpty() && !state.busy) {
                HintRow("No chats in this folder.")
            }
        }
    }
}

/**
 * Archived chats (0.3, OWUI parity): a paged lite list from
 * GET /api/v1/chats/archived (chats.py:324-358); unarchive = the same
 * toggle the row-actions sheet uses (POST /{id}/archive). Lives as its own
 * destination so archived chats are findable without leaving the phone UI.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ArchivedChatsScreen(
    writeModel: SurfaceWriteViewModel,
    onBack: () -> Unit,
    onOpenChat: (String) -> Unit,
) {
    val state by writeModel.state.collectAsStateWithLifecycle()
    androidx.compose.runtime.LaunchedEffect(Unit) {
        writeModel.archivedChats()
    }
    Scaffold(
        topBar = { SurfaceTopBar("Archived", onBack) },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            if (state.busy) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            state.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp))
            }
            val listState = androidx.compose.foundation.lazy.rememberLazyListState()
            androidx.compose.runtime.LaunchedEffect(listState, state.archived.size) {
                val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: return@LaunchedEffect
                val total = state.archived.size
                if (!state.archivedExhausted && total > 0 && last >= total - 4) {
                    writeModel.loadMoreArchivedChats()
                }
            }
            LazyColumn(state = listState) {
                items(
                    state.archived,
                    key = { it.id },
                ) { chat ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenChat(chat.id) }
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                chat.title.ifBlank { "Untitled" },
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                            chat.updated_at?.let { ts ->
                                epochToMillis(ts)?.let { ms ->
                                    Text(
                                        java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(ms)),
                                        style = MaterialTheme.typography.labelLarge,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                        TextButton(onClick = { writeModel.unarchiveChat(chat.id) {} }) {
                            Text("Unarchive")
                        }
                    }
                    HorizontalDivider()
                }
            }
            if (state.archived.isEmpty() && !state.busy) {
                HintRow("Nothing archived. Chats you archive from a row's ⋯ menu land here.")
            }
        }
    }
}

/** The M6 Notes surface: dedicated rows (title · date · Pinned tag) with a
 *  per-row pin/delete menu; the generic M4-d1 list only showed a title. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotesScreen(
    writeModel: SurfaceWriteViewModel,
    loaderState: LoaderState,
    onBack: () -> Unit,
    onOpenNote: (String) -> Unit,
    onNewNote: () -> Unit,
    /** Re-fetch the listing after a mutation (M4 fix: the list went stale). */
    onChanged: () -> Unit = {},
    /** Hosted-in-tab header (v2 Notes tab = the TabHeader chrome); null = the default back bar. */
    header: (@Composable () -> Unit)? = null,
) {
    Scaffold(
        topBar = { header?.invoke() ?: SurfaceTopBar("Notes", onBack) },
        floatingActionButton = {
            FloatingActionButton(onClick = onNewNote) {
                Icon(Icons.Filled.Add, contentDescription = "New note")
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().fillMaxWidth()) {
            if (loaderState.notes.isEmpty() && !loaderState.loading) {
                HintRow("No notes yet — create one with +.")
            }
            LazyColumn {
                items(loaderState.notes, key = { it.id }) { note ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenNote(note.id) }
                            .padding(horizontal = 20.dp, vertical = 14.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                note.title,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                            updatedAtLabel(note.updated_at)?.let {
                                Text(
                                    it,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (note.is_pinned == true) {
                            Text(
                                "Pinned",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        NoteRowMenu(
                            pinned = note.is_pinned == true,
                            onPin = { writeModel.pinNote(note.id) { onChanged() } },
                            onDelete = { writeModel.deleteNote(note.id) { onChanged() } },
                        )
                    }
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun NoteRowMenu(pinned: Boolean, onPin: () -> Unit, onDelete: () -> Unit) {
    androidx.compose.foundation.layout.Box {
        var open by remember { mutableStateOf(false) }
        IconButton(onClick = { open = true }) { Text("⋯") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(
                text = { Text(if (pinned) "Unpin" else "Pin") },
                onClick = { open = false; onPin() },
            )
            DropdownMenuItem(
                text = { Text("Delete") },
                onClick = { open = false; onDelete() },
            )
        }
    }
}

/**
 * OWUI surfaces disagree on timestamp units: notes store epoch NANoseconds
 * (`int(time.time_ns())`, models/notes.py:553-554) while memories store epoch
 * SECONDS (`int(time.time())`, models/memories.py:61) — normalize by magnitude
 * to millis .
 */
internal fun epochToMillis(t: Long?): Long? {
    val v = t ?: return null
    if (v <= 0L) return null
    return when {
        v >= 100_000_000_000_000_000L -> v / 1_000_000 // ns → ms
        v >= 100_000_000_000L -> v                     // already ms
        else -> v * 1_000                              // seconds → ms
    }
}

private fun updatedAtLabel(updated_at: Long?): String? {
    val ms = epochToMillis(updated_at) ?: return null
    return java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM)
        .format(java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()))
}

/** The M4 Memories surface (memories.py) — Claude-app "Memory/About" analog:
 *  rows of what the server remembers about the user, with add/edit/delete +
 *  a "Clear all" topbar action (wipe = DELETE /delete/user, memories.py:514). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoriesScreen(
    writeModel: SurfaceWriteViewModel,
    loaderState: LoaderState,
    onBack: () -> Unit,
    onChanged: () -> Unit = {},
) {
    var editing by remember { mutableStateOf<dev.beacon.core.api.MemoryRow?>(null) }
    var creating by remember { mutableStateOf(false) }
    var confirmWipe by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Memories", maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
                actions = {
                    TextButton(
                        onClick = { confirmWipe = true },
                        enabled = loaderState.memories.isNotEmpty(),
                    ) { Text("Clear") }
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { creating = true }) {
                Icon(Icons.Filled.Add, contentDescription = "New memory")
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().fillMaxWidth()) {
            if (loaderState.memories.isEmpty() && !loaderState.loading) {
                HintRow("No memories yet — the server remembers what you tell it. Add one with +.")
            }
            LazyColumn {
                items(loaderState.memories, key = { it.id }) { memory ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { editing = memory }
                            .padding(horizontal = 20.dp, vertical = 14.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                memory.content,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 4,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            )
                            val date = updatedAtLabel(memory.updated_at)
                            val meta = listOfNotNull(
                                memory.path,
                                if (memory.type == "user") "About you" else null,
                                date,
                            ).joinToString(" · ")
                            if (meta.isNotEmpty()) {
                                Text(
                                    meta,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        MemoryRowMenu(
                            onEdit = { editing = memory },
                            onDelete = { writeModel.deleteMemory(memory.id) { onChanged() } },
                        )
                    }
                    HorizontalDivider()
                }
            }
        }
    }

    if (creating || editing != null) {
        MemoryDialog(
            title = if (creating) "New memory" else "Edit memory",
            initial = editing?.content.orEmpty(),
            onDismiss = { creating = false; editing = null },
        ) { content ->
            if (content.isNotBlank()) {
                if (creating) {
                    writeModel.createMemory(content) { onChanged() }
                } else {
                    editing?.let { writeModel.updateMemory(it.id, content) { onChanged() } }
                }
            }
            creating = false
            editing = null
        }
    }
    if (confirmWipe) {
        ConfirmDialog(
            title = "Clear memories?",
            text = "Every memory on this server for your account is deleted. This cannot be undone.",
            confirmLabel = "Clear",
            onDismiss = { confirmWipe = false },
            onConfirm = {
                writeModel.clearMemories { onChanged() }
                confirmWipe = false
            },
        )
    }
}

@Composable
private fun MemoryRowMenu(onEdit: () -> Unit, onDelete: () -> Unit) {
    androidx.compose.foundation.layout.Box {
        var open by remember { mutableStateOf(false) }
        IconButton(onClick = { open = true }) { Text("⋯") }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            DropdownMenuItem(text = { Text("Edit") }, onClick = { open = false; onEdit() })
            DropdownMenuItem(text = { Text("Delete") }, onClick = { open = false; onDelete() })
        }
    }
}

@Composable
private fun MemoryDialog(
    title: String,
    initial: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var value by remember(initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                label = { Text("Remember that…") },
                minLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(value) }, enabled = value.isNotBlank()) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun ConfirmDialog(
    title: String,
    text: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NoteEditorScreen(
    writeModel: SurfaceWriteViewModel,
    noteId: String?,
    title: String,
    onBack: () -> Unit,
    onCreated: (String) -> Unit,
    onSaved: () -> Unit,
) {
    val state by writeModel.state.collectAsStateWithLifecycle()
    var titleDraft by remember(noteId) { mutableStateOf(title) }
    var contentDraft by remember(noteId) { mutableStateOf("") }
    var loaded by remember(noteId) { mutableStateOf(noteId == null) }

    androidx.compose.runtime.LaunchedEffect(noteId) {
        if (noteId != null) writeModel.loadNote(noteId)
    }
    androidx.compose.runtime.LaunchedEffect(state.note) {
        state.note?.let { (t, c) ->
            titleDraft = t
            contentDraft = c
            loaded = true
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        if (noteId == null) "New note" else titleDraft.ifBlank { "Note" },
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    TextButton(
                        onClick = {
                            if (noteId == null) {
                                writeModel.createNote(titleDraft.ifBlank { "Untitled" }, contentDraft) { id ->
                                    id?.let(onCreated) ?: onSaved()
                                }
                            } else {
                                writeModel.saveNote(noteId, titleDraft, contentDraft, onSaved)
                            }
                        },
                        enabled = !state.busy && loaded,
                    ) { Text("Save") }
                },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().fillMaxWidth()) {
            OutlinedTextField(
                value = titleDraft,
                onValueChange = { titleDraft = it },
                label = { Text("Title") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            )
            OutlinedTextField(
                value = contentDraft,
                onValueChange = { contentDraft = it },
                label = { Text("Content") },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).weight(1f),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChannelChatScreen(
    writeModel: SurfaceWriteViewModel,
    channelId: String,
    channelName: String,
    encryptedGate: Boolean = false,
    onOpenEncrypted: () -> Unit = {},
    onBack: () -> Unit,
) {
    val state by writeModel.state.collectAsStateWithLifecycle()
    var draft by remember { mutableStateOf("") }
    // Hoisted: app-action url chips open the browser from a non-composable
    // lambda (ChannelMessageRowView's onAction), so LocalContext must be read
    // here in the composable scope.
    val context = androidx.compose.ui.platform.LocalContext.current

    androidx.compose.runtime.LaunchedEffect(channelId) {
        writeModel.channelMessages(channelId)
    }

    Scaffold(
        topBar = {
            SurfaceTopBar(
                channelName.ifBlank { "Channel" },
                onBack,
                // B13: the web's "Join encrypted chat" affordance
                // (Channel.svelte:596-601), gated by
                // features.enable_encrypted_channels (main.py:2533).
                actions = if (encryptedGate) {
                    {
                        IconButton(onClick = onOpenEncrypted) {
                            Icon(Icons.Filled.Lock, contentDescription = "Encrypted chat")
                        }
                    }
                } else {
                    null
                },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            state.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp))
            }
            LazyColumn(
                reverseLayout = true,
                modifier = Modifier.weight(1f).fillMaxWidth(),
            ) {
                items(state.channelMessages, key = { it.id }) { message ->
                    ChannelMessageRowView(
                        message = message,
                        onAction = { action ->
                            val appId = message.app_id.orEmpty()
                            when {
                                action.action_id != null && appId.isNotBlank() ->
                                    writeModel.interact(appId, message.id, action.action_id, channelId)
                                action.url != null -> {
                                    runCatching {
                                        context.startActivity(
                                            android.content.Intent(
                                                android.content.Intent.ACTION_VIEW,
                                                android.net.Uri.parse(action.url),
                                            ),
                                        )
                                    }
                                }
                            }
                        },
                    )
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(10.dp),
            ) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    label = { Text("Message") },
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = {
                        writeModel.postChannelMessage(channelId, draft)
                        draft = ""
                    },
                    enabled = draft.isNotBlank() && !state.busy,
                ) {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Post")
                }
            }
        }
    }
}

/** One channel message (B10): plain rows show the content; APP rows (app_id
 *  set, models/messages.py:83) additionally carry an "App" marker (web parity,
 *  Message.svelte:562) and the rich reply payload — embeds (author/title/
 *  description/fields/footer, models/apps.py:124-141) and action chips.
 *  action_id chips POST an interaction (routers/apps.py:249-279); url chips
 *  open the browser — exactly one of the two, server-enforced
 *  (models/apps.py:155-158). */
@Composable
internal fun ChannelMessageRowView(
    message: ChannelMessageRow,
    onAction: (dev.beacon.core.api.AppActionRow) -> Unit,
) {
    Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
        if (isAppMessage(message.app_id)) {
            Text(
                "App",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        Text(
            message.content.orEmpty(),
            style = MaterialTheme.typography.bodyLarge,
        )
        messageAppEmbeds(message.data).forEach { embed ->
            AppEmbedView(embed, Modifier.padding(top = 6.dp))
        }
        val actions = messageAppActions(message.data)
        if (actions.isNotEmpty()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(top = 6.dp),
            ) {
                actions.forEach { action ->
                    OutlinedButton(
                        onClick = { onAction(action) },
                        enabled = action.action_id != null || action.url != null,
                    ) {
                        Text(action.label, maxLines = 1)
                    }
                }
            }
        }
    }
}

/** One app embed card (models/apps.py:124-141) — author, title, description,
 *  field lines, footer. Color is admin chrome (models/apps.py:128) and the
 *  web renders it as a border tint (AppChannelReply.svelte); the mobile row
 *  keeps the text payload and skips the tint. */
@Composable
private fun AppEmbedView(embed: dev.beacon.core.api.AppEmbedRow, modifier: Modifier = Modifier) {
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        embed.author?.name?.takeIf { it.isNotBlank() }?.let {
            Text(it, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
        embed.title.takeIf { it.isNotBlank() }?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
            )
        }
        embed.description.takeIf { it.isNotBlank() }?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        embed.fields.forEach { field ->
            Text(
                "${field.name}: ${field.value}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        embed.footer?.text?.takeIf { it.isNotBlank() }?.let {
            Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SurfaceTopBar(title: String, onBack: () -> Unit, actions: (@Composable () -> Unit)? = null) {
    TopAppBar(
        title = {
                    Text(title, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                },
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
        },
        actions = actions?.let { act -> { act() } } ?: {},
    )
}

@Composable
private fun HintRow(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(16.dp),
    )
}

@Composable
private fun NameDialog(
    title: String,
    initial: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var value by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
                    Text(title, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(value) }) { Text(confirmLabel) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}