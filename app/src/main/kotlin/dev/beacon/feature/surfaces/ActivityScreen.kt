package dev.beacon.feature.surfaces

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import dev.beacon.core.api.ActivityActorRow
import dev.beacon.core.api.ActivityApis
import dev.beacon.core.api.ActivityItemRow
import dev.beacon.core.api.ActivityPage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * B2 activity feed (gap-analysis): read-only, NO config gate — the router is
 * always mounted (main.py:807). Wire proofs: docs/protocol-notes.md §Activity.
 * Rows arrive pre-collapsed by the server (a run of the same actor doing the
 * same thing to the same object is ONE row with count > 1,
 * routers/activity.py:565-571); timestamps carry MIXED ns/sec units
 * (:30-31) — epochToMillis normalizes by magnitude.
 */
data class ActivityUi(
    val loading: Boolean = false,
    val error: String? = null,
    val items: List<ActivityItemRow> = emptyList(),
    /** null = no filter (server default shows everything). */
    val kindFilter: String? = null,
)

data class ActivityActions(
    val onBack: () -> Unit = {},
    val onSetKind: (String?) -> Unit = {},
)

@HiltViewModel
class ActivityViewModel @Inject constructor(
    private val apis: ActivityApis,
) : ViewModel() {
    private val _state = MutableStateFlow(ActivityUi())
    val state: StateFlow<ActivityUi> = _state

    fun refresh() {
        val kind = _state.value.kindFilter
        _state.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            val result = runCatching { apis.list(limit = 20, show = kind) }
            _state.update {
                it.copy(
                    items = result.getOrDefault(ActivityPage()).items,
                    loading = false,
                    error = if (result.isSuccess) null else result.exceptionOrNull()?.message,
                )
            }
        }
    }

    fun setKind(kind: String?) {
        _state.update { it.copy(kindFilter = kind) }
        refresh()
    }
}

// ── Rules (proofs: docs/protocol-notes.md §Activity) ─────────────────────────

/**
 * The verb label for a "<kind>.<verb>" type. The server emits exactly these
 * 20 verbs (routers/activity.py — grepped quoted literals; chat verbs
 * :191-199/:262-263, automation at :317, task at :291-348, comment/channel
 * at :384-431, note/calendar/knowledge/team at :409-531); an unknown verb
 * falls back to a capitalized tail so schema velocity renders instead of
 * crashing.
 */
internal fun activityVerbLabel(type: String): String = when (type.substringAfter('.', "")) {
    "answered" -> "Answered"
    "added" -> "Added"
    "created" -> "Created"
    "failed" -> "Failed"
    "file_added" -> "Added a file"
    "pinned" -> "Pinned"
    "posted" -> "Posted"
    "replied" -> "Replied"
    "ran" -> "Ran"
    "scheduled" -> "Scheduled"
    "shared" -> "Shared"
    "updated" -> "Updated"
    "waiting" -> "Waiting"
    "wrote" -> "Wrote"
    "working" -> "Working"
    else -> type.substringAfter('.', "").ifBlank { type }.replaceFirstChar { it.uppercase() }
}

/** The kind segment of a "<kind>.<verb>" type — the filter key (KINDS,
 *  routers/activity.py:17-28); blank when the type has no dot. */
internal fun activityKindOf(type: String): String? =
    type.substringBefore('.', "").takeIf { it.isNotEmpty() && it != type }

/** The actor's display name: the server fills user names at the end of the
 *  request (:575-578) and model actors carry one inline (:132-133); a blank
 *  name falls back to "Someone" — the row still reads. */
internal fun activityActorLabel(actor: ActivityActorRow?): String =
    actor?.name?.takeIf { it.isNotBlank() } ?: "Someone"

/** The count chip: "" for the common single events, "×N" for a collapsed run
 *  (count > 1, routers/activity.py:565-571). */
internal fun activityCountLabel(count: Int): String = if (count > 1) "×$count" else ""

/** The object label: title when present, else "#<number>" (issue-style
 *  objects carry number), else the kind capitalized — object.type IS the
 *  bare kind ("chat", "note", …; item()'s object dicts, routers/activity.py:
 *  :201-217), never a dotted pair — else "it". */
internal fun activityObjectLabel(obj: dev.beacon.core.api.ActivityObjectRow?): String {
    val title = obj?.title?.takeIf { it.isNotBlank() }
    if (title != null) return title
    obj?.number?.let { return "#$it" }
    return obj?.type?.ifBlank { "it" }?.replaceFirstChar { it.uppercase() } ?: "it"
}

// ── Screen ──────────────────────────────────────────────────────────────────

/** The kind filter chips — one per KINDS key, in the server's own order
 *  (routers/activity.py:17-28). */
private val activityKinds = listOf(
    "chats", "automations", "tasks", "channels", "comments",
    "notes", "calendar", "knowledge", "workspace", "teams",
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActivityScreen(
    ui: ActivityUi,
    actions: ActivityActions,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier.semantics { testTag = "activity_screen" },
        topBar = {
            TopAppBar(
                title = { Text("Activity", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = actions.onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            LazyRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                item(key = "activity_kind_all") {
                    FilterChip(
                        selected = ui.kindFilter == null,
                        onClick = { actions.onSetKind(null) },
                        label = { Text("All") },
                    )
                }
                items(activityKinds, key = { "activity_kind_$it" }) { kind ->
                    FilterChip(
                        selected = ui.kindFilter == kind,
                        onClick = { actions.onSetKind(kind) },
                        label = { Text(activityKindLabel(kind)) },
                    )
                }
            }
            ui.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp))
            }
            if (ui.loading && ui.items.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            LazyColumn(modifier = Modifier.fillMaxSize()) {
                items(ui.items, key = { it.id }) { item ->
                    ActivityRow(item = item)
                    HorizontalDivider()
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

/** The chip label for a KINDS key — capitalized. */
private fun activityKindLabel(kind: String): String = kind.replaceFirstChar { it.uppercase() }

/** One feed row: actor + verb + object, timestamp, collapsed-run count. */
@Composable
private fun ActivityRow(item: ActivityItemRow) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 12.dp)
            .semantics { testTag = "activity_row_" + item.id },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                buildString {
                    append(activityActorLabel(item.actor))
                    append(' ')
                    append(activityVerbLabel(item.type))
                    append(' ')
                    append(activityObjectLabel(item.`object`))
                },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                activityTimestampLabel(item.created_at),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        activityCountLabel(item.count).takeIf { it.isNotEmpty() }?.let {
            Text(
                it,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
    }
}

/** The row timestamp: mixed ns/sec units normalized by magnitude
 *  (routers/activity.py:30-31), localized date. */
private fun activityTimestampLabel(created_at: Long?): String {
    val ms = epochToMillis(created_at) ?: return ""
    return java.time.format.DateTimeFormatter.ofLocalizedDateTime(
        java.time.format.FormatStyle.SHORT,
    ).format(java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()))
}