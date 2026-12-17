package dev.beacon.feature.surfaces

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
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
import dev.beacon.core.api.NotificationActorRow
import dev.beacon.core.api.NotificationPage
import dev.beacon.core.api.NotificationRow
import dev.beacon.core.api.NotificationsApis
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import javax.inject.Inject

/**
 * B9 notifications inbox (gap-analysis): per-recipient activity inbox on
 * /api/v1/notifications. Gated by features.enable_notifications (main.py:
 * :2543; the server gate defaults TRUE, config.py:2197) — every route 404s
 * while off (routers/notifications.py:35-37). Wire proofs:
 * docs/protocol-notes.md §Notifications.
 * Server contract highlights baked into the rules below:
 * - timestamps are STRINGIFIED nanoseconds (utils/inbox.py:364-368) — parse,
 *   never assume a JSON number;
 * - POST /open stamps seen_at on every currently-unseen row with NO
 *   watermark (:101-103) and answers is_new on the freshly-acknowledged rows
 *   (:117-118) — that flag drives the "new" highlight;
 * - PATCH /{id} coalesces seen_at AND read_at (:131-136) — tapping is the
 *   read mark, opening the surface is only the seen mark.
 */
data class NotificationsUi(
    val loading: Boolean = false,
    val error: String? = null,
    val items: List<NotificationRow> = emptyList(),
    val cursor: String? = null,
    /** Unseen count from GET /inbox/count — the badge number. */
    val count: Int? = null,
)

data class NotificationsActions(
    val onBack: () -> Unit = {},
    /** Tap on a row that maps to a Beacon route (chat) — see notificationRoute. */
    val onOpenRoute: (String) -> Unit = {},
)

@HiltViewModel
class NotificationsViewModel @Inject constructor(
    private val apis: NotificationsApis,
) : ViewModel() {
    private val _state = MutableStateFlow(NotificationsUi())
    val state: StateFlow<NotificationsUi> = _state

    /** Silent re-sync (resume): keeps the list, refreshes the count only. */
    fun refresh() {
        viewModelScope.launch {
            val count = runCatching { apis.count() }
            if (count.isSuccess) _state.update { it.copy(count = count.getOrNull()) }
        }
    }

    /** Full load: POST /open (the web's first-panel-open parity — marks every
     *  unseen row seen and hands back the page with is_new flags) then the
     *  unseen count. On failure, falls back to a plain GET. */
    fun load() {
        _state.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            val opened = runCatching { apis.open() }
            if (opened.isSuccess) {
                val page = opened.getOrThrow()
                _state.update {
                    it.copy(
                        items = page.items,
                        cursor = page.next_cursor,
                        count = page.count,
                        loading = false,
                    )
                }
                return@launch
            }
            val fallback = runCatching { apis.inbox(limit = 20) }
            val count = runCatching { apis.count() }
            _state.update {
                it.copy(
                    items = fallback.getOrDefault(NotificationPage()).items,
                    cursor = fallback.getOrNull()?.next_cursor,
                    count = count.getOrNull(),
                    loading = false,
                    error = if (fallback.isFailure) fallback.exceptionOrNull()?.message else it.error,
                )
            }
        }
    }

    fun loadMore() {
        val cursor = _state.value.cursor ?: return
        viewModelScope.launch {
            val page = runCatching { apis.inbox(cursor = cursor) }
            _state.update {
                it.copy(
                    items = it.items + page.getOrDefault(NotificationPage()).items,
                    cursor = page.getOrNull()?.next_cursor,
                    error = if (page.isFailure) page.exceptionOrNull()?.message else it.error,
                )
            }
        }
    }

    /** Tap: PATCH the row (marks seen_at AND read_at), repaint it from the
     *  server answer, then hand the route up when the resource maps to one. */
    fun select(row: NotificationRow, onOpenRoute: (String) -> Unit) {
        viewModelScope.launch {
            val updated = runCatching { apis.read(row.id) }
            _state.update {
                it.copy(
                    items = it.items.map { r -> if (r.id == row.id) updated.getOrDefault(r) else r },
                    error = if (updated.isFailure) updated.exceptionOrNull()?.message else it.error,
                )
            }
            if (updated.isSuccess) {
                notificationRoute(updated.getOrNull())?.let(onOpenRoute)
            }
        }
    }
}

// ── Rules (proofs: docs/protocol-notes.md §Notifications) ───────────────────

/** The row label — mirrors the web's inboxLabels (InboxPanel i18n set)
 *  EXACTLY over the server's 10 event types (models/notifications.py:66-80):
 *  comment.created/replied/mentioned, channel.mentioned/replied,
 *  chat.mentioned (data.model_name), calendar.alert_triggered,
 *  automation.run_failed, task.assigned, system.announcement. Unknown types
 *  fall back to a capitalized tail so schema velocity renders, not crashes. */
internal fun notificationLabel(eventType: String, actor: NotificationActorRow?, data: JsonObject?): String {
    val name = actor?.name?.takeIf { it.isNotBlank() }
    return when (eventType) {
        "comment.created" -> "${name ?: "Someone"} commented"
        "comment.replied" -> "${name ?: "Someone"} replied"
        "comment.mentioned" -> "${name ?: "Someone"} mentioned you"
        "channel.mentioned" -> "${name ?: "Someone"} mentioned you"
        "channel.replied" -> "${name ?: "Someone"} replied"
        "chat.mentioned" -> {
            val model = data?.get("model_name")?.let {
                if (it is kotlinx.serialization.json.JsonPrimitive) it.content.takeIf { c -> c != "null" } else it.toString()
            }?.trim()?.takeIf { it.isNotEmpty() }
            "${model ?: name ?: "Someone"} mentioned you"
        }
        "calendar.alert_triggered" -> "Upcoming event"
        "automation.run_failed" -> "Automation failed"
        "task.assigned" -> "${name ?: "Someone"} assigned you a task"
        "system.announcement" -> "Announcement"
        else -> eventType.substringAfter('.', "").ifBlank { eventType }
            .replaceFirstChar { it.uppercase() }
    }
}

/** The body line: announcements carry their text in data.message
 *  (SystemData, models/notifications.py:76-77 — the preview is empty for
 *  them); everything else uses the server-joined preview (comment/message/
 *  chat_message rows, utils/inbox.py:342-346), else "". */
internal fun notificationBody(row: NotificationRow): String {
    if (row.event_type == "system.announcement") {
        val message = row.data?.get("message")?.let {
            if (it is kotlinx.serialization.json.JsonPrimitive) it.content else it.toString()
        }
        if (!message.isNullOrBlank()) return message
    }
    return row.preview
}

/** The "new" highlight: ONLY the POST /open answer carries is_new (rows
 *  the server just stamped seen_at — routers/notifications.py:117-118).
 *  A plain GET never sets it, so unread styling here means "new since you
 *  last looked", not "never seen". */
internal fun notificationIsNew(row: NotificationRow): Boolean = row.is_new == true

/** Relative time from a STRINGIFIED ns stamp (utils/inbox.py:365). Pure:
 *  `nowMillis` is a parameter so tests pin the clock. Unparseable → "". */
internal fun notificationTimeLabel(created_at: String?, nowMillis: Long): String {
    val ns = created_at?.toLongOrNull() ?: return ""
    val ms = epochToMillis(ns) ?: return ""
    val delta = nowMillis - ms
    return when {
        delta < 60_000 -> "now"
        delta < 3_600_000 -> "${delta / 60_000}m"
        delta < 86_400_000 -> "${delta / 3_600_000}h"
        delta < 7 * 86_400_000 -> "${delta / 86_400_000}d"
        else -> java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM)
            .format(java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()))
    }
}

/** Tap routing: only CHAT resources map to a Beacon route (chat/{id} —
 *  covers chat.mentioned via object chat_message AND comments on chats,
 *  matching InboxHost.svelte:62-64's chat branch). Channels need a NAME the
 *  payload doesn't carry (channel/{id}/{name}) and comments on non-chat
 *  resources have no surface — both stay put after the read mark, like the
 *  web's no-navigation fallthrough (InboxHost.svelte:41). */
internal fun notificationRoute(row: NotificationRow?): String? {
    val type = row?.resource_type
    val id = row?.resource_id
    if (type == "chat" && !id.isNullOrBlank()) return "chat/$id"
    return null
}

// ── Screen ──────────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NotificationsScreen(
    ui: NotificationsUi,
    actions: NotificationsActions,
    onSelect: (NotificationRow) -> Unit,
    onLoadMore: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier.semantics { testTag = "notifications_screen" },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        ui.count?.takeIf { it > 0 }?.let { "Notifications ($it unseen)" }
                            ?: "Notifications",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = actions.onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            ui.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp))
            }
            if (ui.loading && ui.items.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                items(ui.items, key = { it.id }) { row ->
                    NotificationRowView(row = row, onClick = { onSelect(row) })
                    HorizontalDivider()
                }
                if (ui.cursor != null) {
                    item(key = "notifications_more") {
                        TextButton(onClick = onLoadMore, modifier = Modifier.fillMaxWidth()) {
                            Text("Load more")
                        }
                    }
                }
                if (ui.items.isEmpty() && !ui.loading && ui.error == null) {
                    item {
                        Text(
                            "Nothing here yet.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                }
            }
        }
    }
}

/** One inbox row: unread dot + label + body preview + relative time. The
 *  unread dot tracks is_new (the POST /open flag), NOT read_at — same
 *  semantics as the web panel (InboxHost.svelte:38-55 marks read on select). */
@Composable
private fun NotificationRowView(row: NotificationRow, onClick: () -> Unit) {
    val isNew = notificationIsNew(row)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .clickable(onClick = onClick)
            .semantics { testTag = "notification_row_" + row.id },
        verticalAlignment = Alignment.Top,
    ) {
        if (isNew) {
            Box(
                Modifier
                    .padding(top = 6.dp, end = 8.dp)
                    .size(8.dp)
                    .background(MaterialTheme.colorScheme.primary, CircleShape)
                    .semantics { testTag = "notification_dot" },
            )
        } else {
            Spacer(Modifier.width(16.dp))
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    notificationLabel(row.event_type, row.actor, row.data),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (isNew) FontWeight.Bold else FontWeight.Normal,
                    color = if (isNew) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    notificationTimeLabel(row.created_at, System.currentTimeMillis()),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            notificationBody(row).takeIf { it.isNotBlank() }?.let { body ->
                Text(
                    body,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            row.title.takeIf { it.isNotBlank() }?.let { title ->
                Text(
                    title,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}