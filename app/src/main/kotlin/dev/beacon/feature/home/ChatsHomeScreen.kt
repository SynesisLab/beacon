package dev.beacon.feature.home

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import kotlin.math.roundToInt
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.beacon.core.api.dto.BannerRow
import dev.beacon.core.api.dto.ChatTagRow
import dev.beacon.core.data.local.ChatEntity
import dev.beacon.feature.chat.LandingCritter
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.launch

/**
 * Chats home (UI v2.0 §4.2 / mockup 06) — tab 1 and the START destination:
 * serif Chats header · search · ＋ = new folder · Pinned (coral ✦) → Folders
 * (name · meta · ⋯) → All chats date-grouped (Today / Yesterday / Previous
 * 7 / Earlier). One row-actions sheet; FAB black `+ New chat`. The drawer is
 * GONE: recents live exactly here, one back-press from any chat.
 *
 * State-driven (no VM inside): the host wires [ChatsHomeActions] — goldens
 * render this composable with a fixture [ChatsHomeViewModel.UiState].
 */
data class ChatsHomeActions(
    val search: (String) -> Unit = {},
    val openChat: (String) -> Unit = {},
    val openFolderChats: (String, String) -> Unit = { _, _ -> },
    /** 0.3: the Archived surface (GET /chats/archived + unarchive). */
    val openArchived: () -> Unit = {},
    val newChat: () -> Unit = {},
    val pinToggle: (String) -> Unit = {},
    val archive: (String) -> Unit = {},
    val delete: (String) -> Unit = {},
    /** Resolves POST /chats/{id}/share and fires the chooser (host-side). */
    val shareLink: suspend (String) -> Unit = {},
    val createFolder: (String) -> Unit = {},
    val renameFolder: (String, String) -> Unit = { _, _ -> },
    val deleteFolder: (String) -> Unit = {},
    /** C3 · toggle the tag filter (a tag NAME); null clears it. */
    val setTagFilter: (String?) -> Unit = {},
    /** C3 · open the tag editor for a chat (loads its server tags). */
    val openTagEditor: (String) -> Unit = {},
    /** C3 · close the tag editor. */
    val closeTagEditor: () -> Unit = {},
    /** C3 · POST /{id}/tags {name}. */
    val addTag: (String, String) -> Unit = { _, _ -> },
    /** C3 · DELETE /{id}/tags {name}. */
    val deleteTag: (String, String) -> Unit = { _, _ -> },
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatsHomeScreen(
    state: ChatsHomeViewModel.UiState,
    actions: ChatsHomeActions,
    banners: List<BannerRow> = emptyList(),
    onDismissBanner: (String) -> Unit = {},
    /**
     * v4 FoldAware posture (beacon-foldable-design.md §3). Default PHONE = v3
     * unchanged. TABLETOP: the list occupies the FAR (top) pane and the ＋ New
     * chat FAB relocates to the NEAR (bottom) pane's trailing edge.
     */
    posture: PostureState = PostureState.PHONE,
) {
    var menuFolder by remember { mutableStateOf<Pair<String, String>?>(null) } // id to name
    var menuChat by remember { mutableStateOf<ChatEntity?>(null) }
    var dialogMode by remember { mutableStateOf<String?>(null) } // create | rename
    var folderIdDraft by remember { mutableStateOf("") }
    var folderNameDraft by remember { mutableStateOf("") }
    val context = LocalContext.current
    val shareScope = rememberCoroutineScope()

    val pinned = state.chats.filter { it.pinned && !it.archived }
    val buckets = remember(state.chats) { bucketChats(state.chats) }

    val hinge = posture.hinge
    val tabletop = posture.isTabletop && hinge != null && hinge.isHorizontal &&
        hinge.topPanePx > 0 && hinge.bottomPanePx > 0

    Scaffold(
        topBar = {
            TabHeader("Chats", trailing = {
                IconButton(onClick = {
                    // ＋ header = NEW FOLDER (§4.2); chats come from the FAB.
                    folderNameDraft = ""
                    dialogMode = "create"
                }) {
                    Icon(Icons.Filled.Add, contentDescription = "New folder")
                }
            })
        },
        floatingActionButton = {
            // v4 §3 tabletop: the FAB lives in the NEAR pane instead (below).
            if (!tabletop) FloatingActionButton(
                // v2: black pill `+ New chat` (ink container, cream icon).
                onClick = actions.newChat,
                containerColor = MaterialTheme.colorScheme.onBackground,
                contentColor = MaterialTheme.colorScheme.background,
                shape = RoundedCornerShape(50),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 4.dp),
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null)
                    Text("New chat", style = MaterialTheme.typography.titleMedium)
                }
            }
        },
        modifier = Modifier.semantics { testTag = "chats_home" },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
                .imePadding(),
        ) {
            LaunchedEffect(state.loading) { } // refresh() is the host's job

            // v4 §3 tabletop: the list segment occupies the FAR pane only (exactly
            // the hinge's top height minus the chrome above); the hinge band is
            // excluded, then the NEAR pane carries the FAB. Phone/book: weighted.
            val listSegmentModifier = if (tabletop) {
                val density = LocalDensity.current
                val topDp = with(density) {
                    (hinge!!.topPanePx - padding.calculateTopPadding().roundToPx()).coerceAtLeast(1).toDp()
                }
                Modifier.height(topDp).fillMaxWidth()
            } else {
                Modifier.weight(1f).fillMaxWidth()
            }
            Column(listSegmentModifier) {
            SearchField(state.search, actions.search)

            // Server banners (GET /api/v1/configs/banners, routers/configs.py:505):
            // admin announcements above the list, web AlertBanner parity.
            BannerStrip(banners, onDismissBanner)

            // C3 · tag filter chips (GET /chats/all/tags). Hidden when the user
            // has no tags — hide, don't crash (capability-flag rule).
            if (state.tags.isNotEmpty()) {
                TagFilterRow(
                    tags = state.tags,
                    activeTag = state.tagFilter,
                    onSelect = actions.setTagFilter,
                )
            }

            // Fetching latest chats: hairline indeterminate progress under the
            // search field — cached rows keep painting underneath.
            if (state.loading) {
                androidx.compose.material3.LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 2.dp),
                    strokeCap = androidx.compose.ui.graphics.StrokeCap.Round,
                )
            }

            // Fetch failure must be VISIBLE — a silent empty list is what made
            // refresh problems look like "no chats exist".
            state.error?.let { error ->
                Text(
                    error,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }

            if (state.chats.isEmpty() && state.folders.isEmpty() && !state.loading) {
                EmptyState()
            } else {
                LazyColumn(
                    state = rememberLazyListState(),
                    contentPadding = PaddingValues(bottom = 96.dp, top = 4.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    // 0.3: the Archived surface entry (archive was toggle-only
                    // before — archived chats were unreachable on the phone).
                    item(key = "sect_archived_row") {
                        ArchivedRow(
                            count = state.chats.count { it.archived },
                            open = actions.openArchived,
                        )
                    }
                    if (pinned.isNotEmpty()) {
                        item(key = "sect_pinned") { SectionLabel("Pinned") }
                        items(pinned, key = { "pin_" + it.chatId }) { chat ->
                            ChatRow(chat, rowSubtitle(chat), star = true,
                                open = { actions.openChat(chat.chatId) },
                                menuOpen = { menuChat = chat })
                        }
                    }
                    if (state.folders.isNotEmpty()) {
                        item(key = "sect_folders") { SectionLabel("Folders") }
                        items(state.folders, key = { "fold_" + it.id }) { folder ->
                            FolderRowView(folder,
                                open = { actions.openFolderChats(folder.id, folder.name) },
                                menuOpen = { menuFolder = folder.id to folder.name })
                        }
                    }
                    listOf("Today", "Yesterday", "Previous 7 days", "Earlier").forEach { label ->
                        val chatsInBucket = buckets[label].orEmpty()
                        if (chatsInBucket.isNotEmpty()) {
                            item(key = "sect_$label") { SectionLabel(label) }
                            items(chatsInBucket, key = { it.chatId }) { chat ->
                                ChatRow(chat, rowSubtitle(chat), star = false,
                                    open = { actions.openChat(chat.chatId) },
                                    menuOpen = { menuChat = chat })
                            }
                        }
                    }
                    state.error?.let { err ->
                        item(key = "home_error") {
                            Text(
                                err,
                                color = MaterialTheme.colorScheme.error,
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
            } // close the list segment Column
            if (tabletop) {
                HingeGap(hinge!!)
                // §3: the ＋ New chat FAB relocates to the NEAR pane's trailing edge.
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    FloatingActionButton(
                        onClick = actions.newChat,
                        containerColor = MaterialTheme.colorScheme.onBackground,
                        contentColor = MaterialTheme.colorScheme.background,
                        shape = RoundedCornerShape(50),
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(16.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        ) {
                            Icon(Icons.Filled.Add, contentDescription = null)
                            Text("New chat", style = MaterialTheme.typography.titleMedium)
                        }
                    }
                }
            }
        }
    }

    // ── row-actions sheet (one for every chat ⋯) ─────────────────────────────
    menuChat?.let { chat ->
        ModalBottomSheet(onDismissRequest = { menuChat = null }) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                SheetTitle(chat.title.ifBlank { "Chat" })
                SheetRow(if (chat.pinned) "Unpin" else "Pin") {
                    menuChat = null
                    actions.pinToggle(chat.chatId)
                }
                SheetRow(if (chat.archived) "Unarchive" else "Archive") {
                    menuChat = null
                    actions.archive(chat.chatId)
                }
                SheetRow("Share link") {
                    menuChat = null
                    shareScope.launch { actions.shareLink(chat.chatId) }
                }
                SheetRow("Tags") {
                    menuChat = null
                    actions.openTagEditor(chat.chatId)
                }
                SheetRow("Delete") {
                    menuChat = null
                    actions.delete(chat.chatId)
                }
            }
        }
    }
    menuFolder?.let { (folderId, name) ->
        ModalBottomSheet(onDismissRequest = { menuFolder = null }) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                SheetTitle(name)
                SheetRow("Open") { menuFolder = null; actions.openFolderChats(folderId, name) }
                SheetRow("Rename") {
                    menuFolder = null
                    folderIdDraft = folderId
                    folderNameDraft = name
                    dialogMode = "rename"
                }
                SheetRow("Delete") {
                    menuFolder = null
                    actions.deleteFolder(folderId)
                }
            }
        }
    }
    dialogMode?.let { mode ->
        NameSheetDialog(
            title = if (mode == "create") "New folder" else "Rename folder",
            initial = folderNameDraft,
            confirmLabel = if (mode == "create") "Create" else "Rename",
            onDismiss = { dialogMode = null },
            onConfirm = { name ->
                if (mode == "create") {
                    actions.createFolder(name)
                } else {
                    actions.renameFolder(folderIdDraft, name)
                }
                dialogMode = null
            },
        )
    }
    // C3 · tag editor (manual tagging). Opens from the chat ⋯ menu; the VM
    // loads the chat's server tags (GET /{id}/tags) into state.tagEditorTags.
    state.tagEditorChatId?.let { chatId ->
        TagEditorSheet(
            tags = state.tagEditorTags,
            suggestions = state.tags.map { it.name }.filterNot { it in state.tagEditorTags },
            onDismiss = actions.closeTagEditor,
            onAdd = { name -> actions.addTag(chatId, name) },
            onRemove = { name -> actions.deleteTag(chatId, name) },
        )
    }
}

@Composable
private fun SearchField(value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        singleLine = true,
        shape = RoundedCornerShape(50),
        placeholder = { Text("Search chats", style = MaterialTheme.typography.bodyMedium) },
        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .height(56.dp),
        colors = OutlinedTextFieldDefaults.colors(
            focusedBorderColor = MaterialTheme.colorScheme.outline,
            unfocusedBorderColor = MaterialTheme.colorScheme.outline,
        ),
    )
}

@Composable
private fun SectionLabel(label: String) {
    Text(
        label.uppercase(),
        style = MaterialTheme.typography.labelMedium.copy(
            fontSize = 11.sp,
            letterSpacing = 0.8.sp,
        ),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 20.dp, top = 18.dp, bottom = 6.dp),
    )
}

/**
 * The home banner strip (GET /api/v1/configs/banners rows; web parity:
 * AppHtml → the AlertBanner block above app content). Semantic accent dot:
 * error→error / warning→tertiary / success→primary / else info→secondary.
 * The ✕ appears only for dismissible=true rows (dismissal is device-side,
 * ServerSettings.dismissedBannerIds — the wire has no per-user dismissed
 * store, routers/configs.py:505-510).
 */
@Composable
private fun BannerStrip(banners: List<BannerRow>, onDismiss: (String) -> Unit) {
    banners.forEach { banner ->
        val accent = when (banner.type) {
            "error" -> MaterialTheme.colorScheme.error
            "warning" -> MaterialTheme.colorScheme.tertiary
            "success" -> MaterialTheme.colorScheme.primary
            else -> MaterialTheme.colorScheme.secondary
        }
        Row(
            verticalAlignment = Alignment.Top,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(12.dp))
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(12.dp))
                .padding(start = 12.dp, end = 2.dp, top = 10.dp, bottom = 10.dp),
        ) {
            Box(
                Modifier
                    .padding(end = 10.dp)
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(accent),
            )
            Column(Modifier.weight(1f)) {
                banner.title?.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.labelLarge, color = accent)
                }
                if (banner.content.isNotBlank()) {
                    Text(
                        banner.content,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = if (banner.title != null) 2.dp else 0.dp),
                    )
                }
            }
            if (banner.dismissible) {
                IconButton(onClick = { onDismiss(banner.id) }, modifier = Modifier.size(32.dp)) {
                    Icon(
                        Icons.Filled.Close,
                        contentDescription = "Dismiss banner",
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

/** The Archived surface entry — an archive-icon row under the search field. */
@Composable
private fun ArchivedRow(count: Int, open: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { open() }
            .padding(start = 16.dp, end = 20.dp, top = 10.dp, bottom = 2.dp),
    ) {
        Text(
            "\uD83D\uDCE6", // package/box glyph — the archive box
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 13.sp,
            modifier = Modifier.width(24.dp),
        )
        Text(
            "Archived",
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.weight(1f),
        )
        if (count > 0) {
            Text(
                "$count",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Chat row: star marker (coral ✦ pinned / faint ◌), title · time · ⋯. */
@Composable
private fun ChatRow(
    chat: ChatEntity,
    subtitle: String,
    star: Boolean,
    open: () -> Unit,
    menuOpen: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { open() }
            .padding(start = 16.dp, end = 6.dp, top = 14.dp, bottom = 14.dp),
    ) {
        Text(
            if (star) "✦" else "◌",
            color = if (chat.pinned) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 13.sp,
            modifier = Modifier.width(24.dp),
        )
        Column(Modifier.weight(1f)) {
            Text(
                chat.title.ifBlank { "Untitled chat" },
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(subtitle, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(onClick = menuOpen) { Text("⋯", style = MaterialTheme.typography.titleMedium) }
    }
}

/** Folder row: ▸ name · meta · ⋯. */
@Composable
private fun FolderRowView(
    folder: dev.beacon.core.api.FolderRow,
    open: () -> Unit,
    menuOpen: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { open() }
            .padding(start = 16.dp, end = 6.dp, top = 14.dp, bottom = 14.dp),
    ) {
        Icon(
            Icons.Filled.KeyboardArrowDown,
            contentDescription = null,
            modifier = Modifier.width(24.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
        Column(Modifier.weight(1f)) {
            Text(folder.name, style = MaterialTheme.typography.bodyLarge)
            Text(
                if (folder.unread_count > 0) "${folder.unread_count} new" else "folder",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = menuOpen) { Text("⋯", style = MaterialTheme.typography.titleMedium) }
    }
}

@Composable
private fun EmptyState() {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier
            .fillMaxSize()
            .padding(top = 80.dp),
    ) {
        LandingCritter(size = 84.dp)
        Text(
            "No chats yet — start a conversation",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun SheetTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(vertical = 8.dp),
    )
}

@Composable
private fun SheetRow(label: String, onClick: () -> Unit) {
    Text(
        label,
        style = MaterialTheme.typography.bodyLarge,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(vertical = 13.dp),
    )
}

/** The new/rename-folder dialog (create + rename share one sheet). */
@Composable
private fun NameSheetDialog(
    title: String,
    initial: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var value by remember { mutableStateOf(initial) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = { TextButton(onClick = { onConfirm(value.trim()) }) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * C3 · tag filter chips (GET /chats/all/tags). A horizontal FilterChip row;
 * tapping the active chip clears the filter (the VM toggles). Hidden when the
 * user has no tags — hide, don't crash.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TagFilterRow(
    tags: List<ChatTagRow>,
    activeTag: String?,
    onSelect: (String?) -> Unit,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 4.dp),
    ) {
        tags.forEach { tag ->
            FilterChip(
                selected = tag.name == activeTag,
                onClick = { onSelect(tag.name) },
                label = { Text(tag.name, style = MaterialTheme.typography.labelMedium) },
            )
        }
    }
}

/**
 * C3 · tag editor (manual tagging). Existing tags render as removable chips;
 * an input + suggestions (from allTags) add new ones. Writes ride
 * POST/DELETE /chats/{id}/tags {name} via the host actions.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TagEditorSheet(
    tags: List<String>,
    suggestions: List<String>,
    onDismiss: () -> Unit,
    onAdd: (String) -> Unit,
    onRemove: (String) -> Unit,
) {
    var input by remember { mutableStateOf("") }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            SheetTitle("Tags")
            if (tags.isNotEmpty()) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(bottom = 12.dp),
                ) {
                    tags.forEach { tag ->
                        AssistChip(
                            onClick = { onRemove(tag) },
                            label = { Text(tag) },
                            trailingIcon = {
                                Icon(Icons.Filled.Close, contentDescription = "Remove $tag")
                            },
                        )
                    }
                }
            } else {
                Text(
                    "No tags yet — add one below.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 12.dp),
                )
            }
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                singleLine = true,
                label = { Text("Add tag") },
                trailingIcon = {
                    TextButton(
                        onClick = {
                            if (input.isNotBlank()) {
                                onAdd(input)
                                input = ""
                            }
                        },
                    ) { Text("Add") }
                },
                modifier = Modifier.fillMaxWidth(),
            )
            if (suggestions.isNotEmpty()) {
                Text(
                    "Suggestions",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp, bottom = 6.dp),
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                ) {
                    suggestions.take(10).forEach { name ->
                        AssistChip(onClick = { onAdd(name) }, label = { Text(name) })
                    }
                }
            }
        }
    }
}

// ── pure helpers (v2 §4.2 grouping; epoch-ms server truth) ───────────────────

/**
 * The wall-clock source the date grouping reads. Robolectric does NOT shadow
 * System.currentTimeMillis (verified 2026-12-21: it stays the real wall clock
 * in both looper modes), so the screenshot tests freeze this hook explicitly
 * (V3ScreensScreenshotTest.freezeClock) — otherwise the goldens' grouping
 * drifts with the real date once it passes the frozen fixture's date.
 */
internal object ChatDateClock {
    var nowMillis: () -> Long = { System.currentTimeMillis() }
}

internal fun chatDateBucket(epochMillis: Long?): String {
    if (epochMillis == null || epochMillis <= 0) return "Earlier"
    val today = Instant.ofEpochMilli(ChatDateClock.nowMillis()).atZone(ZoneId.systemDefault()).toLocalDate()
    val day = Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()).toLocalDate()
    return when (day) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> if (day.isAfter(today.minusDays(7))) "Previous 7 days" else "Earlier"
    }
}

internal fun bucketChats(chats: List<ChatEntity>): Map<String, List<ChatEntity>> {
    val sorted = chats.filter { !it.archived }.sortedByDescending { it.updatedAt ?: 0L }
    val buckets = linkedMapOf(
        "Today" to mutableListOf<ChatEntity>(),
        "Yesterday" to mutableListOf<ChatEntity>(),
        "Previous 7 days" to mutableListOf<ChatEntity>(),
        "Earlier" to mutableListOf<ChatEntity>(),
    )
    sorted.forEach { chat -> buckets.getOrPut(chatDateBucket(chat.updatedAt)) { mutableListOf() }.add(chat) }
    return buckets.mapValues { it.value.toList() }
}

/** Row subtitle: time-of-day today / "yesterday" / short date. */
internal fun rowSubtitle(chat: ChatEntity): String {
    val ms = chat.updatedAt ?: return ""
    val zone = ZoneId.systemDefault()
    return when (chatDateBucket(ms)) {
        // The chat's OWN last-active time (not Instant.now() — that made the
        // golden time-of-day dependent AND showed every today-chat the same
        // "now" time). ofEpochMilli(ms) is deterministic under the frozen test
        // clock and correct in production.
        "Today" -> DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).format(
            java.time.LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), zone),
        )
        "Yesterday" -> "yesterday"
        else -> DateTimeFormatter.ofLocalizedDate(FormatStyle.SHORT).format(
            Instant.ofEpochMilli(ms).atZone(zone),
        )
    }
}
