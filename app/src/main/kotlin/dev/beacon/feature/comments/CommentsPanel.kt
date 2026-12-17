package dev.beacon.feature.comments

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.beacon.core.api.CommentRow
import dev.beacon.core.api.CommentsApis
import dev.beacon.feature.surfaces.epochToMillis
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * B8 comments (gap-analysis): threaded comments with replies, reactions and
 * edit/delete, mounted on a resource (routers/comments.py). The chat rides
 * resource_type "chat" (the web embeds the same panel in its chat tabs,
 * Tabs.svelte:2453). Wire proofs: docs/protocol-notes.md §Comments.
 * Server contract highlights baked into the rules below:
 * - rows are ASC by created_at (:137); a delete is SOFT — text and author are
 *   wiped but the row survives to keep replies/quotes intact (:369-377);
 * - edit needs the row's etag in the FORM body, delete/reactions take it as a
 *   QUERY param; a stale etag 409s (:326-327, :365-366);
 * - reactions are per-name aggregates with the caller's own `reacted` flag
 *   (models/comments.py:120-127); re-reacting is idempotent (:404-409).
 */
data class CommentsUi(
    val loading: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null,
    /** The resource title from GET /context (utils/comments.py:98-104). */
    val title: String? = null,
    val comments: List<CommentRow> = emptyList(),
    val cursor: String? = null,
    val total: Int? = null,
    /** Non-null when a thread is open — the starting comment id. */
    val openId: String? = null,
    val openRow: CommentRow? = null,
    val replies: List<CommentRow> = emptyList(),
    val repliesCursor: String? = null,
    /** Root composer draft. */
    val composer: String = "",
    /** Thread composer draft. */
    val threadComposer: String = "",
    /** Quote target inside the thread (reply_to_id, routers/comments.py:277). */
    val replyToId: String? = null,
    val replyToName: String? = null,
    /** Edit state: the comment being edited + its draft. */
    val editingId: String? = null,
    val editDraft: String = "",
)

@HiltViewModel
class CommentsViewModel @Inject constructor(
    private val apis: CommentsApis,
) : ViewModel() {
    private val _ui = MutableStateFlow(CommentsUi())
    val ui: StateFlow<CommentsUi> = _ui

    private var boundType: String? = null
    private var boundId: String? = null

    /** Binds the panel to a resource; a DIFFERENT resource resets everything
     *  (the list cursor and the open thread belong to the old resource). */
    fun bind(resourceType: String, resourceId: String) {
        if (boundType == resourceType && boundId == resourceId) return
        boundType = resourceType
        boundId = resourceId
        _ui.value = CommentsUi(loading = true)
        viewModelScope.launch {
            val context = runCatching { apis.context(resourceType, resourceId) }
            val page = runCatching { apis.list(resourceType, resourceId) }
            _ui.update {
                it.copy(
                    title = context.getOrNull()?.title,
                    comments = page.getOrNull()?.items ?: emptyList(),
                    cursor = page.getOrNull()?.next_cursor,
                    total = page.getOrNull()?.total,
                    loading = false,
                    error = if (page.isFailure) page.exceptionOrNull()?.message else null,
                )
            }
        }
    }

    /** The user closed and re-opened the panel — silent re-sync, keep drafts. */
    fun refresh() {
        val type = boundType ?: return
        val id = boundId ?: return
        viewModelScope.launch {
            val page = runCatching { apis.list(type, id) }
            if (page.isSuccess) {
                _ui.update {
                    it.copy(
                        comments = page.getOrThrow().items,
                        cursor = page.getOrThrow().next_cursor,
                        total = page.getOrThrow().total,
                        error = null,
                    )
                }
            }
        }
    }

    fun loadMore() {
        val type = boundType ?: return
        val id = boundId ?: return
        val cursor = _ui.value.cursor ?: return
        viewModelScope.launch {
            _ui.update { it.copy(loading = true) }
            val page = runCatching { apis.list(type, id, cursor = cursor) }
            _ui.update {
                it.copy(
                    comments = it.comments + page.getOrDefault(dev.beacon.core.api.CommentPage()).items,
                    cursor = page.getOrNull()?.next_cursor,
                    loading = false,
                    error = if (page.isFailure) page.exceptionOrNull()?.message else it.error,
                )
            }
        }
    }

    fun setComposer(text: String) {
        _ui.update { it.copy(composer = text) }
    }

    fun setThreadComposer(text: String) {
        _ui.update { it.copy(threadComposer = text) }
    }

    /** POST / with a fresh temp_id UUID — the server de-duplicates on it
     *  (routers/comments.py:180, :194-206), so a retry never double-posts. */
    fun send() {
        val type = boundType ?: return
        val id = boundId ?: return
        val content = _ui.value.composer.trim()
        if (content.isEmpty() || _ui.value.busy) return
        _ui.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            val result = runCatching { apis.create(type, id, content, tempId = UUID.randomUUID().toString()) }
            _ui.update {
                it.copy(
                    busy = false,
                    composer = if (result.isSuccess) "" else it.composer,
                    comments = if (result.isSuccess) it.comments + result.getOrNull()!! else it.comments,
                    error = if (result.isFailure) result.exceptionOrNull()?.message else it.error,
                )
            }
        }
    }

    fun open(commentId: String) {
        val row = _ui.value.comments.firstOrNull { it.id == commentId } ?: return
        _ui.update { it.copy(openId = commentId, openRow = row, replies = emptyList(), threadComposer = "", replyToId = null, replyToName = null) }
        viewModelScope.launch {
            val page = runCatching { apis.replies(commentId) }
            _ui.update {
                it.copy(
                    replies = page.getOrDefault(dev.beacon.core.api.CommentPage()).items,
                    repliesCursor = page.getOrNull()?.next_cursor,
                    error = if (page.isFailure) page.exceptionOrNull()?.message else it.error,
                )
            }
        }
    }

    fun closeThread() {
        _ui.update { it.copy(openId = null, openRow = null, replies = emptyList(), threadComposer = "", replyToId = null, replyToName = null) }
    }

    fun loadMoreReplies() {
        val id = _ui.value.openId ?: return
        val cursor = _ui.value.repliesCursor ?: return
        viewModelScope.launch {
            val page = runCatching { apis.replies(id, cursor = cursor) }
            _ui.update {
                it.copy(
                    replies = it.replies + page.getOrDefault(dev.beacon.core.api.CommentPage()).items,
                    repliesCursor = page.getOrNull()?.next_cursor,
                )
            }
        }
    }

    /** Quote a reply: reply_to_id must reference the starting comment or one
     *  of its replies (routers/comments.py:279-281). */
    fun quote(reply: CommentRow) {
        _ui.update { it.copy(replyToId = reply.id, replyToName = reply.user?.name ?: "deleted") }
    }

    fun clearQuote() {
        _ui.update { it.copy(replyToId = null, replyToName = null) }
    }

    fun sendReply() {
        val id = _ui.value.openId ?: return
        val content = _ui.value.threadComposer.trim()
        if (content.isEmpty() || _ui.value.busy) return
        _ui.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            val result = runCatching {
                apis.reply(id, content, replyToId = _ui.value.replyToId, tempId = UUID.randomUUID().toString())
            }
            _ui.update {
                it.copy(
                    busy = false,
                    threadComposer = if (result.isSuccess) "" else it.threadComposer,
                    replyToId = if (result.isSuccess) null else it.replyToId,
                    replyToName = if (result.isSuccess) null else it.replyToName,
                    replies = if (result.isSuccess) it.replies + result.getOrNull()!! else it.replies,
                    error = if (result.isFailure) result.exceptionOrNull()?.message else it.error,
                )
            }
        }
    }

    /** Tap a reaction chip: PUT to react, DELETE to unreact (bare bools).
     *  Optimistic on the row, then a silent re-sync keeps aggregates honest. */
    fun react(commentId: String, name: String, reacted: Boolean) {
        viewModelScope.launch {
            val result = runCatching {
                if (reacted) apis.unreact(commentId, name) else apis.react(commentId, name)
            }
            _ui.update {
                it.copy(
                    comments = it.comments.map { row -> row.withReactionToggled(commentId, name, reacted) },
                    replies = it.replies.map { row -> row.withReactionToggled(commentId, name, reacted) },
                    openRow = it.openRow?.let { row ->
                        if (row.id == commentId) row.withReactionToggled(commentId, name, reacted) else row
                    },
                    error = if (result.isFailure) result.exceptionOrNull()?.message else it.error,
                )
            }
            if (result.isSuccess) refresh()
        }
    }

    fun startEdit(comment: CommentRow) {
        _ui.update { it.copy(editingId = comment.id, editDraft = comment.content) }
    }

    fun setEditDraft(text: String) {
        _ui.update { it.copy(editDraft = text) }
    }

    fun cancelEdit() {
        _ui.update { it.copy(editingId = null, editDraft = "") }
    }

    /** PATCH with the row's etag; a stale etag 409s — surface it, keep the
     *  draft so the text survives a reload (routers/comments.py:326-327). */
    fun saveEdit() {
        val current = _ui.value
        val id = current.editingId ?: return
        val row = (current.comments + current.replies).firstOrNull { it.id == id } ?: return
        val content = current.editDraft.trim()
        if (content.isEmpty()) return
        _ui.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            val result = runCatching { apis.edit(id, content, etag = row.etag) }
            _ui.update {
                it.copy(
                    busy = false,
                    editingId = if (result.isSuccess) null else it.editingId,
                    editDraft = if (result.isSuccess) "" else it.editDraft,
                    comments = it.comments.map { r -> if (r.id == id) result.getOrDefault(r) else r },
                    replies = it.replies.map { r -> if (r.id == id) result.getOrDefault(r) else r },
                    error = if (result.isFailure) result.exceptionOrNull()?.message else it.error,
                )
            }
        }
    }

    /** DELETE ?etag= → bare bool; a stale etag 409s (:365-366). The row stays
     *  (soft delete) and flips to its wiped state from the server answer —
     *  re-fetch instead of guessing what "deleted" looks like. */
    fun remove(commentId: String, etag: String) {
        viewModelScope.launch {
            val result = runCatching { apis.remove(commentId, etag) }
            _ui.update { it.copy(error = if (result.isFailure) result.exceptionOrNull()?.message else it.error) }
            if (result.getOrDefault(false)) refresh()
        }
    }
}

/** Optimistic reaction toggle on ONE row: flip `reacted` and adjust the count
 *  by ±1, dropping a name that hits zero. Rows with another id are returned
 *  unchanged; a silent re-sync corrects any drift afterwards. */
internal fun CommentRow.withReactionToggled(commentId: String, name: String, wasReacted: Boolean): CommentRow {
    if (id != commentId) return this
    val reactions = reactions.map { r ->
        if (r.name != name) return@map r
        val newReacted = !wasReacted
        val newCount = (r.count + if (newReacted) 1 else -1).coerceAtLeast(0)
        r.copy(count = newCount, reacted = newReacted)
    }
    return copy(reactions = reactions.filter { it.count > 0 })
}

// ── Rules (proofs: docs/protocol-notes.md §Comments) ─────────────────────────

/** The author label: a deleted comment has its author WIPED (user_id null,
 *  routers/comments.py:373) — the row reads "(deleted)" instead of vanishing,
 *  because replies and quotes stay mounted under it (:376-377). */
internal fun commentAuthorLabel(row: CommentRow): String {
    val name = row.user?.name?.trim()
    if (!name.isNullOrEmpty()) return name
    return if (row.user_id == null) "(deleted)" else "Unknown"
}

/** A soft-deleted row: the server nulls user_id AND empties content (:373). */
internal fun commentIsDeleted(row: CommentRow): Boolean = row.user_id == null

/** Compact relative time for comment timestamps (ns — epochToMillis
 *  normalizes by magnitude, SurfaceWriteScreens.kt). Pure: `nowMillis` is a
 *  parameter so tests pin the clock. */
internal fun commentTimeLabel(created_at: Long?, nowMillis: Long): String {
    val ms = epochToMillis(created_at) ?: return ""
    val delta = nowMillis - ms
    return when {
        delta < 0 -> "now"
        delta < 60_000 -> "now"
        delta < 3_600_000 -> "${delta / 60_000}m"
        delta < 86_400_000 -> "${delta / 3_600_000}h"
        delta < 7 * 86_400_000 -> "${delta / 86_400_000}d"
        else -> java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM)
            .format(java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()))
    }
}

/** The reaction chip label: the emoji plus the count when >1
 *  (models/comments.py:120-124 — count is everyone's, reacted is the caller's). */
internal fun reactionChipLabel(name: String, count: Int): String =
    if (count > 1) "$name $count" else name

/** The quick-reaction set offered by the add affordance — the server accepts
 *  ANY 1..100-char name (models/comments.py:390-393), these are just the
 *  common ones from the web's emoji set. */
internal val quickReactions = listOf("👍", "❤️", "😂", "🎉", "👀", "✅", "❌")

// ── Panel ────────────────────────────────────────────────────────────────────

/** The comments panel for one resource — embedded full-screen over the chat
 *  (material3 has no Dialog in 1.4; overlays are Box-ordered children). */
@Composable
fun CommentsPanel(
    ui: CommentsUi,
    vm: CommentsViewModel,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxSize()
            .semantics { testTag = "comments_panel" },
    ) {
        Column(Modifier.fillMaxSize()) {
            // ── header ──
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                IconButton(onClick = onClose) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Close comments")
                }
                Text(
                    ui.title?.takeIf { it.isNotBlank() }?.let { "Comments — $it" } ?: "Comments",
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                ui.total?.takeIf { it > 0 }?.let {
                    Text("$it", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            HorizontalDivider()

            if (ui.openId != null) {
                ThreadView(ui = ui, vm = vm)
            } else {
                ThreadList(ui = ui, vm = vm)
            }

            ui.error?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun ThreadList(ui: CommentsUi, vm: CommentsViewModel) {
    Column(Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 4.dp),
        ) {
            if (ui.loading && ui.comments.isEmpty()) {
                item {
                    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
            }
            items(ui.comments, key = { "c_${it.id}" }) { row ->
                CommentItem(row = row, ui = ui, vm = vm)
                HorizontalDivider()
            }
            if (ui.cursor != null) {
                item(key = "comments_more") {
                    TextButton(onClick = vm::loadMore, modifier = Modifier.fillMaxWidth()) {
                        Text("Load more")
                    }
                }
            }
            if (ui.comments.isEmpty() && !ui.loading && ui.error == null) {
                item {
                    Text(
                        "No comments yet.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        }
        Composer(
            value = ui.composer,
            busy = ui.busy,
            onValue = vm::setComposer,
            onSend = vm::send,
            placeholder = "Add a comment…",
        )
    }
}

@Composable
private fun ThreadView(ui: CommentsUi, vm: CommentsViewModel) {
    Column(Modifier.fillMaxSize()) {
        ui.openRow?.let { parent ->
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(commentAuthorLabel(parent), style = MaterialTheme.typography.labelLarge)
                Text(
                    parent.content,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HorizontalDivider()
        }
        LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
            items(ui.replies, key = { "r_${it.id}" }) { row ->
                CommentItem(row = row, ui = ui, vm = vm, inThread = true)
                HorizontalDivider()
            }
            if (ui.repliesCursor != null) {
                item(key = "replies_more") {
                    // The replies route paginates too (:233-246) — same cursor shape.
                    TextButton(
                        onClick = vm::loadMoreReplies,
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Load more replies") }
                }
            }
        }
        ui.replyToId?.let {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            ) {
                Text(
                    "Replying to ${ui.replyToName ?: "deleted"}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = vm::clearQuote) { Text("✕") }
            }
        }
        Composer(
            value = ui.threadComposer,
            busy = ui.busy,
            onValue = vm::setThreadComposer,
            onSend = vm::sendReply,
            placeholder = "Reply…",
        )
    }
}

@Composable
private fun CommentItem(row: CommentRow, ui: CommentsUi, vm: CommentsViewModel, inThread: Boolean = false) {
    val deleted = commentIsDeleted(row)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .semantics { testTag = "comment_${row.id}" },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                commentAuthorLabel(row),
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            Text(
                commentTimeLabel(row.created_at, System.currentTimeMillis()),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(2.dp))
        if (deleted) {
            Text(
                "This comment was deleted.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else if (ui.editingId == row.id) {
            OutlinedTextField(
                value = ui.editDraft,
                onValueChange = vm::setEditDraft,
                modifier = Modifier.fillMaxWidth(),
                maxLines = 6,
            )
            Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                TextButton(onClick = vm::cancelEdit) { Text("Cancel") }
                TextButton(onClick = vm::saveEdit) { Text("Save") }
            }
        } else {
            Text(row.content, style = MaterialTheme.typography.bodyMedium)
        }

        // Reactions: tap a chip to toggle your own (PUT/DELETE are bare bools,
        // models/comments.py:390-441); "+" opens the quick set — the server
        // accepts ANY 1..100-char name (:391-393).
        if (!deleted) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                row.reactions.forEach { reaction ->
                    FilterChip(
                        selected = reaction.reacted,
                        onClick = { vm.react(row.id, reaction.name, reaction.reacted) },
                        label = { Text(reactionChipLabel(reaction.name, reaction.count)) },
                    )
                }
                var addOpen by remember(row.id) { mutableStateOf(false) }
                Box {
                    IconButton(onClick = { addOpen = true }) {
                        Icon(Icons.Filled.Add, contentDescription = "Add reaction")
                    }
                    androidx.compose.material3.DropdownMenu(
                        expanded = addOpen,
                        onDismissRequest = { addOpen = false },
                    ) {
                        quickReactions.forEach { name ->
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text(name) },
                                onClick = {
                                    addOpen = false
                                    val already = row.reactions.any { it.name == name && it.reacted }
                                    vm.react(row.id, name, already)
                                },
                            )
                        }
                    }
                }
            }
        }

        if (!deleted) {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (!inThread) {
                    TextButton(onClick = { vm.open(row.id) }) {
                        Icon(Icons.AutoMirrored.Filled.Reply, contentDescription = null)
                        Spacer(Modifier.width(iconLabelGap))
                        Text(
                            if (row.reply_count > 0) "Reply (${row.reply_count})" else "Reply",
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
                if (row.can_edit && ui.editingId != row.id) {
                    TextButton(onClick = { vm.startEdit(row) }) {
                        Icon(Icons.Filled.Edit, contentDescription = null)
                        Spacer(Modifier.width(iconLabelGap))
                        Text("Edit", style = MaterialTheme.typography.labelLarge)
                    }
                }
                if (row.can_delete) {
                    TextButton(onClick = { vm.remove(row.id, row.etag) }) {
                        Icon(Icons.Filled.Delete, contentDescription = null)
                        Spacer(Modifier.width(iconLabelGap))
                        Text("Delete", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}

/** Spacer width between an icon and its label in the action row. */
private val iconLabelGap = 4.dp

@Composable
private fun Composer(
    value: String,
    busy: Boolean,
    onValue: (String) -> Unit,
    onSend: () -> Unit,
    placeholder: String,
) {
    Row(
        verticalAlignment = Alignment.Bottom,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = onValue,
            placeholder = { Text(placeholder) },
            modifier = Modifier.weight(1f),
            maxLines = 6,
        )
        IconButton(onClick = onSend, enabled = !busy && value.isNotBlank()) {
            Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send")
        }
    }
}