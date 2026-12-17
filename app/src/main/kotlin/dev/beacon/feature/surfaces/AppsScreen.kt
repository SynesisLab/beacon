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
import dev.beacon.core.api.AppRow
import dev.beacon.core.api.AppsApis
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import javax.inject.Inject

/**
 * B10 external apps (gap-analysis): the installed-apps list on
 * /api/v1/apps. Gated by features.enable_apps (main.py:2534; the server gate
 * defaults FALSE, config.py:2156) — every route 404s while off
 * (routers/apps.py:46-47). Wire proofs: docs/protocol-notes.md §Apps.
 * READ-ONLY by design: create/preview/connect/uninstall are admin flows the
 * web keeps in Settings/Apps.svelte; the API layer carries them
 * (AppsApis) so the wire is exercised and tested, but the mobile surface
 * only lists. connection_status is one of
 * connecting/connected/disconnected (models/apps.py:249); `configured` is
 * the only client-visible trace of the api_key (utils/apps.py:229).
 */
data class AppsUi(
    val loading: Boolean = false,
    val error: String? = null,
    val items: List<AppRow> = emptyList(),
)

@HiltViewModel
class AppsViewModel @Inject constructor(
    private val apis: AppsApis,
) : ViewModel() {
    private val _state = MutableStateFlow(AppsUi())
    val state: StateFlow<AppsUi> = _state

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
}

// ── Rules (proofs: docs/protocol-notes.md §Apps) ────────────────────────────

/** The connection chip: the server's three literals verbatim, unknown ones
 *  capitalized (schema velocity renders, never crashes) —
 *  models/apps.py:249. */
internal fun appConnectionLabel(status: String): String =
    when (status) {
        "connected" -> "Connected"
        "connecting" -> "Connecting"
        "disconnected" -> "Disconnected"
        else -> status.ifBlank { "Unknown" }.replaceFirstChar { it.uppercase() }
    }

/** Read a string field out of an app row's raw `data` blob, walking `path`
 *  (e.g. "manifest", "description") — tolerant of schema velocity: a missing
 *  blob, a non-object segment, or a non-string value all yield "". */
internal fun appDataString(row: AppRow, vararg path: String): String {
    var node: JsonElement? = row.data
    for (segment in path) {
        node = (node as? JsonObject)?.get(segment)
    }
    val primitive = node as? JsonPrimitive ?: return ""
    return if (primitive is JsonNull) "" else primitive.content
}

/** The manifest description — the app's own pitch (data.manifest.description,
 *  models/apps.py:55). Empty when the blob is absent. */
internal fun appDescription(row: AppRow): String = appDataString(row, "manifest", "description")

/** The granted scopes list (data.granted_scopes, models/apps.py:57) —
 *  strings only; nulls and non-string entries (schema drift) are skipped,
 *  empty when absent. */
internal fun appScopes(row: AppRow): List<String> {
    val arr = row.data?.get("granted_scopes") as? JsonArray ?: return emptyList()
    return arr.mapNotNull {
        (it as? JsonPrimitive)?.takeIf { p -> p !is JsonNull && p.isString }?.content
    }
}

/** The status line under the name: active/configured markers so an admin
 *  sees at a glance why an app is listed but idle — is_active and `configured`
 *  (bool(api_key), utils/apps.py:229) are the only client-visible states. */
internal fun appStatusLine(row: AppRow): String = buildString {
    append(appConnectionLabel(row.connection_status))
    if (row.is_active) append(" · active")
    if (!row.configured) append(" · not configured")
}

// ── App channel messages (B10 interactions) ─────────────────────────────────
// An APP message carries `app_id` (models/messages.py:83) and a raw `data`
// blob whose `app` key holds the rich reply payload:
//   {app: {embeds: [...], actions: [...]}}  (AppChannelReply, models/apps.py:
//   186-200; the channel message route answers MessageUserResponse =
//   MessageModel + user, routers/channels.py:988 — data passes through raw).
// Tolerant readers: a missing blob, a non-object `app`, or malformed rows all
// yield empty lists — render, never crash (schema velocity).

private val messageJson = Json { ignoreUnknownKeys = true; isLenient = true }

/** The embeds of an app channel message (data.app.embeds) — empty when the
 *  message is not an app row or carries none. */
internal fun messageAppEmbeds(data: JsonObject?): List<dev.beacon.core.api.AppEmbedRow> {
    val arr = (data?.get("app") as? JsonObject)?.get("embeds") as? JsonArray
        ?: return emptyList()
    return arr.mapNotNull { el ->
        runCatching { messageJson.decodeFromJsonElement(dev.beacon.core.api.AppEmbedRow.serializer(), el) }
            .getOrNull()
    }
}

/** The actions of an app channel message (data.app.actions) — empty when the
 *  message is not an app row or carries none. Each row is either an
 *  action_id (POST an interaction) or a url (open it) — the server enforces
 *  the xor (models/apps.py:155-158); rows missing BOTH are skipped. */
internal fun messageAppActions(data: JsonObject?): List<dev.beacon.core.api.AppActionRow> {
    val arr = (data?.get("app") as? JsonObject)?.get("actions") as? JsonArray
        ?: return emptyList()
    return arr.mapNotNull { el ->
        runCatching { messageJson.decodeFromJsonElement(dev.beacon.core.api.AppActionRow.serializer(), el) }
            .getOrNull()
    }
}

/** True when the channel message was posted BY an app (app_id set,
 *  models/messages.py:83) — web parity: the message gets an "App" marker
 *  (Message.svelte:562) and renders its embed/action payload (:708). */
internal fun isAppMessage(appId: String?) = !appId.isNullOrBlank()

// ── Screen ──────────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppsScreen(
    ui: AppsUi,
    onBack: () -> Unit,
    onRefresh: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier.semantics { testTag = "apps_screen" },
        topBar = {
            TopAppBar(
                title = { Text("Apps", maxLines = 1, overflow = TextOverflow.Ellipsis) },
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
                    AppRowView(row)
                    HorizontalDivider()
                }
                if (ui.items.isEmpty() && !ui.loading && ui.error == null) {
                    item {
                        Text(
                            "No apps installed.",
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

/** One app row: name + slug, the connection/active line, the manifest
 *  description and the granted scopes. Read-only — the row has no tap target
 *  (management lives on the web admin surface). */
@Composable
private fun AppRowView(row: AppRow) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .semantics { testTag = "app_row_" + row.id },
        verticalAlignment = Alignment.Top,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                row.name.ifBlank { row.slug },
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                appStatusLine(row),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            appDescription(row).takeIf { it.isNotBlank() }?.let { desc ->
                Text(
                    desc,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            appScopes(row).takeIf { it.isNotEmpty() }?.let { scopes ->
                Text(
                    scopes.joinToString(", "),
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