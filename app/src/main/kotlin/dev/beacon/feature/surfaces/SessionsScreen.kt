package dev.beacon.feature.surfaces

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import dev.beacon.core.api.SessionRow
import dev.beacon.core.api.SessionsApis
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * B11 session management (gap-analysis): the renewable human sessions on
 * /api/v1/auths/sessions. Gated by features.auth_sessions (main.py:2497 —
 * HARDCODED True on v0.14.0+; pre-0.14 servers omit the key → null → row
 * hidden). Wire proofs: docs/protocol-notes.md §Sessions.
 *
 * Each row is a live session (the list already filters expired + never-exchanged
 * rows, models/auth_sessions.py:78-95): the client-chosen `name`, the created
 * stamp, and the idle-expiry stamp. Revoke DELETEs the session — the next call
 * with its token 401s and the device signs out. The OAuth-session disconnect
 * (DELETE /auths/oauth/sessions/{provider}, auths.py:1051) rides the API layer
 * (SessionsApis.deleteOAuthSession) for the wire tests; the web surfaces it in
 * the MCP integrations menu (IntegrationsMenu.svelte:795).
 */
data class SessionsUi(
    val loading: Boolean = false,
    val error: String? = null,
    val items: List<SessionRow> = emptyList(),
)

@HiltViewModel
class SessionsViewModel @Inject constructor(
    private val apis: SessionsApis,
) : ViewModel() {
    private val _state = MutableStateFlow(SessionsUi())
    val state: StateFlow<SessionsUi> = _state

    /** Full load; failures keep the last list and surface the error. */
    fun load() {
        _state.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            val rows = runCatching { apis.list() }
            _state.update {
                it.copy(
                    items = rows.getOrDefault(it.items),
                    loading = false,
                    error = rows.exceptionOrNull()?.message ?: it.error,
                )
            }
        }
    }

    /** Silent re-sync (resume): keep the list, refresh in the background. */
    fun refresh() {
        viewModelScope.launch {
            val rows = runCatching { apis.list() }
            if (rows.isSuccess) _state.update { it.copy(items = rows.getOrNull() ?: it.items) }
        }
    }

    /** Revoke a session; on success drop the row (the server already deleted
     *  it). On failure surface the error and keep the row. */
    fun revoke(id: String) {
        viewModelScope.launch {
            runCatching { apis.revoke(id) }
                .onSuccess { _state.update { ui -> ui.copy(items = ui.items.filterNot { it.id == id }) } }
                .onFailure { e -> _state.update { it.copy(error = e.message ?: it.error) } }
        }
    }
}

// ── Rules (proofs: docs/protocol-notes.md §Sessions) ─────────────────────────

/** Relative time from an epoch-SECOND stamp (models/auth_sessions.py:52 —
 *  `int(time.time())`; epochToMillis normalizes by magnitude). Pure:
 *  `nowMillis` is a parameter so tests pin the clock. Unparseable → "". */
internal fun sessionCreatedLabel(created_at: Long, nowMillis: Long): String {
    val ms = epochToMillis(created_at) ?: return ""
    val delta = nowMillis - ms
    return when {
        delta < 60_000 -> "Created now"
        delta < 3_600_000 -> "Created ${delta / 60_000}m ago"
        delta < 86_400_000 -> "Created ${delta / 3_600_000}h ago"
        delta < 7 * 86_400_000 -> "Created ${delta / 86_400_000}d ago"
        else -> "Created " + java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM)
            .format(java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()))
    }
}

/** The idle-expiry line: sessions expire `auth.session_expiry` after their last
 *  use (routers/sessions.py:90-95). Pure: `nowMillis` is a parameter. The list
 *  already filters expired rows, so "Expired" is a defensive fallback. */
internal fun sessionExpiresLabel(expires_at: Long, nowMillis: Long): String {
    val ms = epochToMillis(expires_at) ?: return ""
    val delta = ms - nowMillis
    return when {
        delta <= 0 -> "Expired"
        delta < 86_400_000 -> "Expires today"
        delta < 7 * 86_400_000 -> "Expires in ${delta / 86_400_000}d"
        else -> "Expires " + java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM)
            .format(java.time.Instant.ofEpochMilli(ms).atZone(java.time.ZoneId.systemDefault()))
    }
}

/** The secondary line under the name: created + expiry. Pure. */
internal fun sessionStatusLine(row: SessionRow, nowMillis: Long): String =
    listOf(sessionCreatedLabel(row.created_at, nowMillis), sessionExpiresLabel(row.expires_at, nowMillis))
        .filter { it.isNotBlank() }
        .joinToString(" · ")

// ── Screen ──────────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionsScreen(
    ui: SessionsUi,
    onBack: () -> Unit,
    onRevoke: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier.semantics { testTag = "sessions_screen" },
        topBar = {
            TopAppBar(
                title = { Text("Sessions", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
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
                    SessionRowView(row = row, onRevoke = onRevoke)
                    HorizontalDivider()
                }
                if (ui.items.isEmpty() && !ui.loading && ui.error == null) {
                    item {
                        Text(
                            "No active sessions.",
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

/** One session row: the client-chosen name, the created/expiry line, and a
 *  Revoke action. The name is the only client-visible field — the refresh
 *  token and encrypted token never ride the wire (models/auth_sessions.py:88). */
@Composable
private fun SessionRowView(row: SessionRow, onRevoke: (String) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .semantics { testTag = "session_row_" + row.id },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                row.name.ifBlank { "Unnamed session" },
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                sessionStatusLine(row, System.currentTimeMillis()),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = { onRevoke(row.id) }) { Text("Revoke") }
    }
}