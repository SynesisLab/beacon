package dev.beacon.feature.surfaces

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.beacon.core.api.AutomationAction
import dev.beacon.core.api.AutomationData
import dev.beacon.core.api.AutomationRow
import dev.beacon.core.api.AutomationsApis
import dev.beacon.core.api.OwuiApi
import dev.beacon.core.api.dto.OwuiModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject

/**
 * B4 automations surface (gap-analysis): the scheduled/webhook automations
 * behind `automations.enable` (routers/automations.py:62-68) — paged list
 * (30/page server-side), create, edit, toggle, run, delete. State-driven like
 * the other surfaces: goldens render without a VM.
 *
 * TIMESTAMP TRAP: every timestamp is epoch NANOSECONDS (models/automations.py:
 * 246, :387, :440) — normalized by epochToMillis (magnitude-based), never by
 * the chats/tasks seconds rules.
 */
data class AutomationsUi(
    val loading: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null,
    val items: List<AutomationRow> = emptyList(),
    val total: Int = 0,
    /** Derived — the wire has NO has_more (routers/automations.py:312). */
    val hasMore: Boolean = false,
    /** Chat models for the action's model_id picker (OwuiApi.models()). */
    val models: List<OwuiModel> = emptyList(),
    val openAutomationId: String? = null,
)

/**
 * The edit set for POST /{id}/update. The update is a FULL REPLACE
 * (models/automations.py:356-389), so the VM echoes the untouched fields
 * (folder_id, meta, is_active, expires_at, machine, target) around these.
 */
data class AutomationsChanges(
    val name: String,
    val prompt: String,
    val rrule: String,
    val webhook: Boolean,
    val modelId: String,
)

data class AutomationsActions(
    val onBack: () -> Unit = {},
    val onCreate: (name: String, prompt: String, rrule: String, webhook: Boolean, modelId: String) -> Unit = { _, _, _, _, _ -> },
    val onSave: (automationId: String, changes: AutomationsChanges) -> Unit = { _, _ -> },
    val onToggle: (String) -> Unit = {},
    val onRun: (String) -> Unit = {},
    val onDelete: (String) -> Unit = {},
    val onOpen: (AutomationRow) -> Unit = {},
    val onClose: () -> Unit = {},
    val onLoadMore: () -> Unit = {},
)

@HiltViewModel
class AutomationsViewModel @Inject constructor(
    private val apis: AutomationsApis,
    private val api: OwuiApi,
) : ViewModel() {
    private val _state = MutableStateFlow(AutomationsUi())
    val state: StateFlow<AutomationsUi> = _state

    private var page = 0
    private var loadRunning = false

    fun refresh() {
        page = 0
        _state.update { it.copy(loading = true) }
        load(reset = true)
        // Model picker data for the editor (GET /api/v1/models/list, OwuiApi).
        viewModelScope.launch {
            val models = runCatching { api.models() }.getOrNull()?.items ?: return@launch
            _state.update { it.copy(models = models) }
        }
    }

    fun loadMore() {
        val s = _state.value
        if (!s.hasMore || s.busy || loadRunning) return
        load(reset = false)
    }

    private fun load(reset: Boolean) {
        loadRunning = true
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            try {
                val next = page + 1
                val result: dev.beacon.core.api.AutomationListPage = apis.list(next)
                page = next
                _state.update { s ->
                    val items = if (reset) result.items else s.items + result.items
                    s.copy(
                        loading = false,
                        busy = false,
                        items = items,
                        total = result.total,
                        // No has_more on the wire (routers/automations.py:312) —
                        // derive it from the fixed page size.
                        hasMore = next * AUTOMATIONS_PAGE_SIZE < result.total,
                    )
                }
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, busy = false, error = e.message) }
            } finally {
                loadRunning = false
            }
        }
    }

    fun open(row: AutomationRow) {
        _state.update { it.copy(openAutomationId = row.id) }
    }

    fun close() {
        _state.update { it.copy(openAutomationId = null) }
    }

    fun create(name: String, prompt: String, rrule: String, webhook: Boolean, modelId: String) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val body = buildAutomationForm(
                name = name.trim(),
                folderId = null,
                existing = null,
                rrule = rrule.trim(),
                webhook = webhook,
                prompt = prompt,
                modelId = modelId,
                meta = null,
                isActive = true,
                expiresAt = null,
            )
            val ok = runCatching { apis.create(body) }.isSuccess
            _state.update { it.copy(busy = false, error = if (ok) null else "Creating the automation failed") }
            if (ok) refresh()
        }
    }

    fun save(automationId: String, changes: AutomationsChanges) {
        val row = _state.value.items.firstOrNull { it.id == automationId } ?: return
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            // FULL REPLACE (models/automations.py:356-389): echo everything the
            // editor does not own — an omitted meta would be CLEARED and an
            // omitted is_active would RE-ENABLE (form default true).
            val body = buildAutomationForm(
                name = changes.name.trim(),
                folderId = row.folder_id,
                existing = row.data,
                rrule = changes.rrule.trim(),
                webhook = changes.webhook,
                prompt = changes.prompt,
                modelId = changes.modelId,
                meta = row.meta,
                isActive = row.is_active,
                expiresAt = row.expires_at,
            )
            val ok = runCatching { apis.update(automationId, body) }.isSuccess
            _state.update { it.copy(busy = false, error = if (ok) null else "Saving the automation failed") }
            if (ok) refresh()
        }
    }

    /** POST /{id}/toggle — flips is_active server-side (routers/automations.py:471-492). */
    fun toggle(automationId: String) {
        mutate { apis.toggle(automationId) }
    }

    /** POST /{id}/run — fire-and-forget; the run lands in the automation's folder. */
    fun run(automationId: String) {
        mutate { apis.run(automationId) }
    }

    fun delete(automationId: String) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val ok = runCatching { apis.delete(automationId) }.getOrDefault(false)
            _state.update { it.copy(busy = false, error = if (ok) null else "Deleting the automation failed") }
            if (ok) {
                close()
                refresh()
            }
        }
    }

    private fun mutate(call: suspend () -> dev.beacon.core.api.AutomationRow) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val ok = runCatching { call() }.isSuccess
            _state.update { it.copy(busy = false, error = if (ok) null else "Updating the automation failed") }
            if (ok) refresh()
        }
    }
}

// ── Wire rules (proofs: docs/protocol-notes.md §Automations) ────────────────

/** routers/automations.py:54 — PAGE_ITEM_COUNT is fixed; the client derives "more". */
internal const val AUTOMATIONS_PAGE_SIZE = 30

/**
 * The trigger line for list rows and the detail header: the schedule rrule,
 * the webhook marker, or "Manual only" (empty triggers = manual-only,
 * models/automations.py:146-148).
 */
internal fun automationTriggerSummary(data: AutomationData?): String {
    if (data == null) return "Manual only"
    val schedule = data.triggers.firstOrNull { it.type == "schedule" && !it.rrule.isNullOrBlank() }
    if (schedule != null) return "Schedule · ${schedule.rrule}"
    if (data.triggers.any { it.type == "webhook" }) return "Webhook trigger"
    return "Manual only"
}

/** The action chip: 'prompt' | 'code' humanized; unknown ids never crash. */
internal fun automationActionLabel(data: AutomationData?): String {
    val type = data?.action?.type?.takeIf { it.isNotBlank() } ?: return "—"
    return humanizeStatus(type)
}

/** The picker label: the model's name when known, else the raw id. */
internal fun modelLabel(models: List<OwuiModel>, id: String?): String {
    if (id.isNullOrBlank()) return "—"
    return models.firstOrNull { it.id == id }?.name?.takeIf { it.isNotBlank() } ?: id
}

/**
 * The full AutomationForm body (models/automations.py:211-217). Update is a
 * FULL REPLACE, so this rebuilds the COMPLETE form: untouched fields are
 * echoed by the caller, the webhook trigger keeps its server-owned token
 * (:370-374), and machine/target refs are echoed so they survive.
 */
internal fun buildAutomationForm(
    name: String,
    folderId: String?,
    existing: AutomationData?,
    rrule: String,
    webhook: Boolean,
    prompt: String,
    modelId: String,
    meta: JsonElement?,
    isActive: Boolean,
    expiresAt: Long?,
): JsonObject = buildJsonObject {
    put("name", name)
    if (folderId != null) put("folder_id", folderId)
    val triggers = buildList {
        if (rrule.isNotBlank()) {
            add(buildJsonObject {
                put("type", "schedule")
                put("rrule", rrule)
            })
        }
        if (webhook) {
            val prev = existing?.triggers?.firstOrNull { it.type == "webhook" }
            add(buildJsonObject {
                put("type", "webhook")
                prev?.token?.let { put("token", it) }
                put("allow_get", prev?.allow_get ?: false)
            })
        }
    }
    val action: AutomationAction? = existing?.action
    val isCode = action?.type == "code"
    put("data", buildJsonObject {
        put("triggers", buildJsonArray { triggers.forEach { add(it) } })
        put("action", buildJsonObject {
            put("type", if (isCode) "code" else "prompt")
            if (isCode) put("code", prompt) else put("prompt", prompt)
            if (modelId.isNotBlank()) put("model_id", modelId)
            action?.machine?.let { m ->
                put("machine", buildJsonObject {
                    put("server_id", m.server_id)
                    if (m.cwd != null) put("cwd", m.cwd)
                })
            }
            action?.target?.let { t ->
                put("target", buildJsonObject {
                    put("type", t.type)
                    t.channel_id?.let { put("channel_id", it) }
                    t.new_chat?.let { put("new_chat", it) }
                    t.chat_id?.let { put("chat_id", it) }
                    t.new_thread?.let { put("new_thread", it) }
                    t.thread_id?.let { put("thread_id", it) }
                    t.reply_in_thread?.let { put("reply_in_thread", it) }
                })
            }
        })
    })
    if (meta != null) put("meta", meta)
    // is_active is ALWAYS explicit: the form default is True, so omitting it
    // would silently RE-ENABLE a paused automation (models/automations.py:216,
    // :383-384).
    put("is_active", isActive)
    if (expiresAt != null) put("expires_at", expiresAt)
}

// ── Screen ──────────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AutomationsScreen(
    ui: AutomationsUi,
    actions: AutomationsActions,
    modifier: Modifier = Modifier,
) {
    val open = ui.items.firstOrNull { it.id == ui.openAutomationId }
    var createOpen by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize()) {
        Scaffold(
            modifier = modifier.semantics { testTag = "automations_screen" },
            topBar = {
                TopAppBar(
                    title = { Text("Automations", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = {
                        IconButton(onClick = actions.onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    },
                )
            },
            floatingActionButton = {
                FloatingActionButton(onClick = { createOpen = true }) {
                    Icon(Icons.Filled.Add, contentDescription = "New automation")
                }
            },
        ) { padding ->
            Column(Modifier.padding(padding).fillMaxSize().fillMaxWidth()) {
                ui.error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp))
                }
                if (ui.loading && ui.items.isEmpty()) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
                val listState = androidx.compose.foundation.lazy.rememberLazyListState()
                // Scroll-end → the next page (30/page server-side, derived has_more).
                LaunchedEffect(listState, ui.items.size) {
                    val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: return@LaunchedEffect
                    if (ui.hasMore && ui.items.isNotEmpty() && last >= ui.items.size - 4) actions.onLoadMore()
                }
                LazyColumn(state = listState) {
                    items(ui.items, key = { it.id }) { row ->
                        AutomationRowCard(row = row, onClick = { actions.onOpen(row) })
                        HorizontalDivider()
                    }
                }
                if (ui.items.isEmpty() && !ui.loading && ui.error == null) {
                    Text(
                        "No automations yet — create one with +.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        }

        // The editor overlay stacks ABOVE the scaffold (topBar/FAB draw after
        // the content slot, so an overlay inside it would sit UNDER the bar).
        if (open != null) {
            AutomationsDetailSheet(
                automation = open,
                models = ui.models,
                busy = ui.busy,
                onClose = actions.onClose,
                onSave = { changes -> actions.onSave(open.id, changes) },
                onToggle = { actions.onToggle(open.id) },
                onRun = { actions.onRun(open.id) },
                onDelete = { confirmDelete = true },
            )
        }
    }

    if (createOpen) {
        CreateAutomationDialog(
            models = ui.models,
            onDismiss = { createOpen = false },
            onCreate = { name, prompt, rrule, webhook, modelId ->
                createOpen = false
                actions.onCreate(name, prompt, rrule, webhook, modelId)
            },
        )
    }

    if (confirmDelete && open != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete automation") },
            text = { Text("Delete \"${open.name}\"? Its runs go with it.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    actions.onDelete(open.id)
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text("Cancel") }
            },
        )
    }
}

/** One list row: active dot · name · status · trigger · action chip. */
@Composable
private fun AutomationRowCard(row: AutomationRow, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp)
            .semantics { testTag = "automation_row_" + row.id },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            androidx.compose.foundation.Canvas(
                Modifier
                    .size(10.dp)
                    .semantics { testTag = "automation_status_" + row.id },
            ) {
                drawCircle(color = if (row.is_active) Color(0xFF2E7D32) else Color(0xFF9E9E9E))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    row.name.ifBlank { "Untitled" },
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        if (row.is_active) "Active" else "Paused",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (row.is_active) Color(0xFF2E7D32) else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                    MetaText(automationTriggerSummary(row.data))
                    MetaText(automationActionLabel(row.data))
                }
            }
        }
    }
}

@Composable
private fun MetaText(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

/**
 * The automation editor: full-screen overlay (the tasks pattern — material3
 * 1.4.0 has no Dialog; a full-screen Surface is golden-deterministic). Drafts
 * initialize per automation id; Save sends the edits and the VM echoes the
 * untouched fields (FULL REPLACE update, models/automations.py:356-389).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AutomationsDetailSheet(
    automation: AutomationRow,
    models: List<OwuiModel>,
    busy: Boolean,
    onClose: () -> Unit,
    onSave: (AutomationsChanges) -> Unit,
    onToggle: () -> Unit,
    onRun: () -> Unit,
    onDelete: () -> Unit,
) {
    val action = automation.data?.action
    val isCode = action?.type == "code"
    var name by remember(automation.id) { mutableStateOf(automation.name) }
    var prompt by remember(automation.id) { mutableStateOf(action?.prompt ?: action?.code ?: "") }
    var rrule by remember(automation.id) {
        mutableStateOf(automation.data?.triggers?.firstOrNull { it.type == "schedule" }?.rrule.orEmpty())
    }
    var webhook by remember(automation.id) {
        mutableStateOf(automation.data?.triggers?.any { it.type == "webhook" } == true)
    }
    var modelId by remember(automation.id) { mutableStateOf(action?.model_id.orEmpty()) }

    Surface(
        modifier = Modifier.fillMaxSize().semantics { testTag = "automation_detail" },
    ) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            TopAppBar(
                title = {
                    Text(automation.name.ifBlank { "Automation" }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    TextButton(onClick = onDelete) { Text("Delete") }
                    TextButton(
                        onClick = {
                            onSave(
                                AutomationsChanges(
                                    name = name,
                                    prompt = prompt,
                                    rrule = rrule,
                                    webhook = webhook,
                                    modelId = modelId,
                                )
                            )
                            onClose()
                        },
                        enabled = !busy && name.isNotBlank() && modelId.isNotBlank(),
                    ) { Text("Save") }
                },
            )
            Column(Modifier.padding(horizontal = 16.dp)) {
                Text(
                    (if (automation.is_active) "Active" else "Paused") + " · " + automationTriggerSummary(automation.data),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 10.dp),
                ) {
                    OutlinedButton(onClick = onRun, enabled = !busy) { Text("Run now") }
                    OutlinedButton(onClick = onToggle, enabled = !busy) {
                        Text(if (automation.is_active) "Pause" else "Resume")
                    }
                }
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                )
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    label = { Text(if (isCode) "Code" else "Prompt") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                )
                OutlinedTextField(
                    value = rrule,
                    onValueChange = { rrule = it },
                    label = { Text("Schedule (RRULE)") },
                    supportingText = { Text("Blank runs manually only") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 8.dp),
                ) {
                    Text("Webhook trigger", Modifier.weight(1f))
                    Switch(checked = webhook, onCheckedChange = { webhook = it })
                }
                LabelledDropdown(
                    label = "Model",
                    value = modelLabel(models, modelId),
                    options = models.map { (it.name.ifBlank { it.id }) to it.id },
                    onSelect = { modelId = it },
                )
            }
        }
    }
}

/** Label + dropdown-menu picker (the tasks pattern — no exposed-dropdown dependency). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LabelledDropdown(label: String, value: String, options: List<Pair<String, String>>, onSelect: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box(Modifier.fillMaxWidth().padding(top = 4.dp)) {
            OutlinedTextField(
                value = value,
                onValueChange = {},
                readOnly = true,
                singleLine = true,
                trailingIcon = { Text("▾", color = MaterialTheme.colorScheme.onSurfaceVariant) },
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { open = true }
                    .semantics { testTag = "auto_dropdown_$label" },
            )
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                options.forEach { (display, id) ->
                    DropdownMenuItem(
                        text = { Text(display) },
                        onClick = { open = false; onSelect(id) },
                    )
                }
            }
        }
    }
}

/**
 * Create: name + prompt + optional schedule rrule + optional webhook trigger +
 * model pick. is_active starts true (AutomationForm default, models/
 * automations.py:216); the webhook token is server-generated (:248).
 */
@Composable
private fun CreateAutomationDialog(
    models: List<OwuiModel>,
    onDismiss: () -> Unit,
    onCreate: (name: String, prompt: String, rrule: String, webhook: Boolean, modelId: String) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var prompt by remember { mutableStateOf("") }
    var rrule by remember { mutableStateOf("") }
    var webhook by remember { mutableStateOf(false) }
    var modelId by remember { mutableStateOf(models.firstOrNull()?.id.orEmpty()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New automation") },
        text = {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    label = { Text("Prompt") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                )
                OutlinedTextField(
                    value = rrule,
                    onValueChange = { rrule = it },
                    label = { Text("Schedule (RRULE)") },
                    supportingText = { Text("Blank runs manually only") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 8.dp),
                ) {
                    Text("Webhook trigger", Modifier.weight(1f))
                    Switch(checked = webhook, onCheckedChange = { webhook = it })
                }
                LabelledDropdown(
                    label = "Model",
                    value = modelLabel(models, modelId),
                    options = models.map { (it.name.ifBlank { it.id }) to it.id },
                    onSelect = { modelId = it },
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onCreate(name, prompt, rrule, webhook, modelId) },
                enabled = name.isNotBlank() && modelId.isNotBlank(),
            ) { Text("Create") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
