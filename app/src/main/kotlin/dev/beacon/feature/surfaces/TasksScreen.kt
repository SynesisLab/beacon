package dev.beacon.feature.surfaces

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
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
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.beacon.core.api.FolderRow
import dev.beacon.core.api.TaskListPage
import dev.beacon.core.api.TaskRow
import dev.beacon.core.api.TaskStatusDef
import dev.beacon.core.api.TaskTagRow
import dev.beacon.core.api.TaskUserRow
import dev.beacon.core.api.TasksApis
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject

/**
 * B3 tasks surface (gap-analysis): the user task lists behind `tasks.enable`
 * (routers/tasks.py:42-46) — paged list (50/page server-side), create, edit,
 * delete, tags. State-driven like the other surfaces: goldens render without
 * a VM. All timestamps arrive epoch SECONDS (models/tasks.py:151-176) and are
 * normalized by SurfaceWriteScreens.epochToMillis.
 */
data class TasksUi(
    val loading: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null,
    val tasks: List<TaskRow> = emptyList(),
    val total: Int = 0,
    /** Server has_more (routers/tasks.py:62) — the screen rides scroll-end. */
    val hasMore: Boolean = false,
    /** Assignees for the OPEN task's folder (GET /assignees, bare list). */
    val assignees: List<TaskUserRow> = emptyList(),
    val openTaskId: String? = null,
)

/**
 * A full edit set for POST /id/{id}/update. The server considers only fields
 * PRESENT in the body (routers/tasks.py:404) and skips unchanged values
 * (models/tasks.py:496-498), so sending the whole set is safe; a null value
 * CLEARS (title/status 400 if null — the sheet guards both).
 */
data class TaskChanges(
    val title: String,
    val description: String?,
    val status: String,
    val priority: String?,
    val assigneeId: String?,
    val dueDate: String?,
)

data class TasksActions(
    val onBack: () -> Unit = {},
    val onCreate: (folderId: String, title: String, description: String) -> Unit = { _, _, _ -> },
    val onSave: (taskId: String, changes: TaskChanges) -> Unit = { _, _ -> },
    val onDelete: (taskId: String) -> Unit = {},
    val onOpenTask: (TaskRow) -> Unit = {},
    val onCloseTask: () -> Unit = {},
    val onAddTag: (taskId: String, name: String) -> Unit = { _, _ -> },
    val onRemoveTag: (taskId: String, name: String) -> Unit = { _, _ -> },
    val onLoadMore: () -> Unit = {},
)

@HiltViewModel
class TasksViewModel @Inject constructor(
    private val apis: TasksApis,
) : ViewModel() {
    private val _state = MutableStateFlow(TasksUi())
    val state: StateFlow<TasksUi> = _state

    private var page = 0
    private var loadRunning = false

    fun refresh() {
        page = 0
        _state.update { it.copy(loading = true) }
        load(reset = true)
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
                val result: TaskListPage = apis.tasks(next)
                page = next
                _state.update { s ->
                    val tasks = if (reset) result.tasks else s.tasks + result.tasks
                    s.copy(
                        loading = false,
                        busy = false,
                        tasks = tasks,
                        total = result.total,
                        hasMore = result.has_more,
                    )
                }
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, busy = false, error = e.message) }
            } finally {
                loadRunning = false
            }
        }
    }

    /** Opening a task loads its folder's assignee list (GET /assignees). */
    fun openTask(task: TaskRow) {
        _state.update { it.copy(openTaskId = task.id, assignees = emptyList()) }
        val folderId = task.folder_id
        if (folderId.isBlank()) return
        viewModelScope.launch {
            val list = runCatching { apis.assignees(folderId) }.getOrNull()
            if (list != null && _state.value.openTaskId == task.id) {
                _state.update { it.copy(assignees = list) }
            }
        }
    }

    fun closeTask() {
        _state.update { it.copy(openTaskId = null, assignees = emptyList()) }
    }

    fun create(folderId: String, title: String, description: String) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val ok = runCatching { apis.createTask(folderId, title, description.ifBlank { null }) }.isSuccess
            _state.update { it.copy(busy = false, error = if (ok) null else "Creating the task failed") }
            if (ok) refresh()
        }
    }

    fun save(taskId: String, changes: TaskChanges) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val body = buildJsonObject {
                put("title", changes.title)
                put("description", changes.description)
                put("status", changes.status)
                put("priority", changes.priority)
                put("assignee_id", changes.assigneeId)
                put("due_date", changes.dueDate)
            }
            val ok = runCatching { apis.updateTask(taskId, body) }.isSuccess
            _state.update { it.copy(busy = false, error = if (ok) null else "Saving the task failed") }
            if (ok) refresh()
        }
    }

    fun delete(taskId: String) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val ok = runCatching { apis.deleteTask(taskId) }.getOrDefault(false)
            _state.update { it.copy(busy = false, error = if (ok) null else "Deleting the task failed") }
            if (ok) {
                closeTask()
                refresh()
            }
        }
    }

    fun addTag(taskId: String, name: String) {
        mutateTags { apis.addTag(taskId, name) }
    }

    fun removeTag(taskId: String, name: String) {
        mutateTags { apis.removeTag(taskId, name) }
    }

    private fun mutateTags(call: suspend () -> List<TaskTagRow>) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val ok = runCatching { call() }.isSuccess
            _state.update { it.copy(busy = false, error = if (ok) null else "Updating the tag failed") }
            if (ok) refresh()
        }
    }
}

// ── Status/priority vocabulary (models/tasks.py:34-51) ─────────────────────

/**
 * The server's DEFAULT workflow — applied when a folder defines no statuses
 * (models/tasks.py:44-51; task_statuses falls back to it). The client mirrors
 * the fallback because folder.statuses ships the RAW meta list (may be empty).
 */
internal val DEFAULT_TASK_STATUSES: List<TaskStatusDef> = listOf(
    TaskStatusDef(id = "backlog", name = "Backlog", glyph = "backlog", color = "gray"),
    TaskStatusDef(id = "todo", name = "To do", glyph = "todo", color = "gray"),
    TaskStatusDef(id = "in_progress", name = "In progress", glyph = "in_progress", color = "amber"),
    TaskStatusDef(id = "done", name = "Done", glyph = "done", color = "violet"),
    TaskStatusDef(id = "canceled", name = "Canceled", glyph = "canceled", color = "gray"),
)

/** The status's CATEGORY glyph: the folder's mapping when known, else the id itself. */
internal fun taskStatusGlyph(task: TaskRow): String =
    task.folder?.statuses?.firstOrNull { it.id == task.status }?.glyph ?: task.status

/**
 * The glyph vocabulary's sentence-case labels (models/tasks.py:39-51 — the
 * server ships "To do"/"In progress" style names). Known glyphs map here;
 * anything else humanizes from its id.
 */
internal val GLYPH_LABELS: Map<String, String> = mapOf(
    "backlog" to "Backlog",
    "todo" to "To do",
    "in_progress" to "In progress",
    "waiting" to "Waiting",
    "done" to "Done",
    "canceled" to "Canceled",
)

/**
 * The label for a status: the folder's own name when defined, the glyph
 * vocabulary for known glyphs, else the id humanized (custom statuses keep
 * their names — never crash on schema velocity).
 */
internal fun taskStatusLabel(task: TaskRow): String {
    val def = task.folder?.statuses?.firstOrNull { it.id == task.status }
    if (def != null) {
        def.name?.takeIf { it.isNotBlank() }?.let { return it }
        val glyph = def.glyph ?: def.id
        return GLYPH_LABELS[glyph] ?: humanizeStatus(glyph)
    }
    return GLYPH_LABELS[task.status] ?: humanizeStatus(task.status)
}

internal fun humanizeStatus(id: String): String =
    id.replace('_', ' ')
        .replace('-', ' ')
        .trim()
        .split(' ')
        .filter { it.isNotEmpty() }
        .joinToString(" ") { word -> word.replaceFirstChar { it.uppercase() } }

/** Fixed category colors (models/tasks.py:40-51 glyph vocabulary). */
internal fun taskStatusColor(glyph: String): Color = when (glyph) {
    "done" -> Color(0xFF2E7D32)
    "canceled" -> Color(0xFF757575)
    "in_progress" -> Color(0xFFB26B00)
    "waiting" -> Color(0xFFEF6C00)
    "todo" -> Color(0xFF3565F2)
    "backlog" -> Color(0xFF757575)
    else -> Color(0xFF757575)
}

/** Priority tint (TASK_PRIORITIES models/tasks.py:34). */
internal fun taskPriorityColor(priority: String): Color = when (priority) {
    "urgent" -> Color(0xFFD32F2F)
    "high" -> Color(0xFFEF6C00)
    "medium" -> Color(0xFFB26B00)
    "low" -> Color(0xFF5C6BC0)
    else -> Color(0xFF757575)
}

internal val TASK_PRIORITIES = listOf("urgent", "high", "medium", "low")

// ── Screen ──────────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TasksScreen(
    ui: TasksUi,
    folders: List<FolderRow>,
    actions: TasksActions,
    modifier: Modifier = Modifier,
) {
    val openTask = ui.tasks.firstOrNull { it.id == ui.openTaskId }
    var createOpen by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize()) {
        Scaffold(
            modifier = modifier.semantics { testTag = "tasks_screen" },
            topBar = {
                TopAppBar(
                    title = { Text("Tasks", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = {
                        IconButton(onClick = actions.onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    },
                )
            },
            floatingActionButton = {
                FloatingActionButton(onClick = { createOpen = true }) {
                    Icon(Icons.Filled.Add, contentDescription = "New task")
                }
            },
        ) { padding ->
            Column(Modifier.padding(padding).fillMaxSize().fillMaxWidth()) {
                ui.error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp))
                }
                if (ui.loading && ui.tasks.isEmpty()) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
                val listState = androidx.compose.foundation.lazy.rememberLazyListState()
                // Scroll-end → the next page (50/page server-side, has_more gates).
                LaunchedEffect(listState, ui.tasks.size) {
                    val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: return@LaunchedEffect
                    if (ui.hasMore && ui.tasks.isNotEmpty() && last >= ui.tasks.size - 4) actions.onLoadMore()
                }
                LazyColumn(state = listState) {
                    items(ui.tasks, key = { it.id }) { task ->
                        TaskRowCard(
                            task = task,
                            onClick = { actions.onOpenTask(task) },
                            onRemoveTag = { name -> actions.onRemoveTag(task.id, name) },
                        )
                        HorizontalDivider()
                    }
                }
                if (ui.tasks.isEmpty() && !ui.loading && ui.error == null) {
                    Text(
                        "No tasks yet — create one with +.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        }

        // The editor overlay stacks ABOVE the scaffold (topBar/FAB draw after
        // the content slot, so an overlay inside it would sit UNDER the bar).
        if (openTask != null) {
            TaskDetailSheet(
                task = openTask,
                assignees = ui.assignees,
                busy = ui.busy,
                onClose = actions.onCloseTask,
                onSave = { changes -> actions.onSave(openTask.id, changes) },
                onDelete = { confirmDelete = true },
                onAddTag = { name -> actions.onAddTag(openTask.id, name) },
                onRemoveTag = { name -> actions.onRemoveTag(openTask.id, name) },
            )
        }
    }

    if (createOpen) {
        CreateTaskDialog(
            folders = folders,
            onDismiss = { createOpen = false },
            onCreate = { folderId, title, description ->
                createOpen = false
                actions.onCreate(folderId, title, description)
            },
        )
    }

    if (confirmDelete && openTask != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete task?", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = { Text("The task is deleted for everyone with access to its folder. This cannot be undone.") },
            confirmButton = {
                TextButton(onClick = { confirmDelete = false; actions.onDelete(openTask.id) }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

/** One list row: status dot · title (#number) · folder · assignee · due · tags. */
@Composable
private fun TaskRowCard(task: TaskRow, onClick: () -> Unit, onRemoveTag: (String) -> Unit) {
    val glyph = taskStatusGlyph(task)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp)
            .semantics { testTag = "task_row_" + task.id },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            androidx.compose.foundation.Canvas(
                Modifier
                    .size(10.dp)
                    .semantics { testTag = "task_status_" + task.id },
            ) {
                drawCircle(color = taskStatusColor(glyph))
            }
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        task.title.ifBlank { "Untitled" },
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    task.number?.let {
                        Text(
                            " #$it",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 6.dp),
                        )
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    task.folder?.name?.takeIf { it.isNotBlank() }?.let { MetaText(it) }
                    task.assignee?.name?.takeIf { it.isNotBlank() }?.let { MetaText(it) }
                    task.due_date?.takeIf { it.isNotBlank() }?.let { MetaText(it) }
                    task.priority?.takeIf { it.isNotBlank() }?.let { priority ->
                        Text(
                            priority.uppercase(),
                            style = MaterialTheme.typography.labelLarge,
                            color = taskPriorityColor(priority),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        if (task.tags.isNotEmpty()) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(top = 8.dp),
            ) {
                task.tags.forEach { tag ->
                    TagChip(tag = tag, onRemove = { onRemoveTag(tag.name) })
                }
            }
        }
    }
}

@Composable
private fun TagChip(tag: TaskTagRow, onRemove: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .semantics { testTag = "task_tag_" + tag.name }
            .background(MaterialTheme.colorScheme.surfaceContainerHighest, RoundedCornerShape(50))
            .padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        Text(tag.name, style = MaterialTheme.typography.labelMedium)
        Text(
            "×",
            fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .padding(start = 6.dp)
                .clickable(onClick = onRemove),
        )
    }
}

/**
 * The task editor: full-screen overlay (the OAuth-sheet pattern — material3
 * 1.4.0 has no Dialog, and a full-screen Surface is golden-deterministic
 * unlike ModalBottomSheet's enter animation). Drafts initialize from the task
 * per task id; Save sends the FULL field set (unchanged values are server-side
 * no-ops, models/tasks.py:496-498).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TaskDetailSheet(
    task: TaskRow,
    assignees: List<TaskUserRow>,
    busy: Boolean,
    onClose: () -> Unit,
    onSave: (TaskChanges) -> Unit,
    onDelete: () -> Unit,
    onAddTag: (String) -> Unit,
    onRemoveTag: (String) -> Unit,
) {
    var title by remember(task.id) { mutableStateOf(task.title) }
    var description by remember(task.id) { mutableStateOf(task.description.orEmpty()) }
    var status by remember(task.id) { mutableStateOf(task.status) }
    var priority by remember(task.id) { mutableStateOf(task.priority) }
    var assigneeId by remember(task.id) { mutableStateOf(task.assignee_id) }
    var dueDate by remember(task.id) { mutableStateOf(task.due_date.orEmpty()) }
    var tagDraft by remember(task.id) { mutableStateOf("") }

    val statuses = task.folder?.statuses?.takeIf { it.isNotEmpty() } ?: DEFAULT_TASK_STATUSES
    val statusLabel = statuses.firstOrNull { it.id == status }?.name
        ?: taskStatusLabel(task.copy(status = status))
    val assigneeName = if (assigneeId == null) "Unassigned"
    else assignees.firstOrNull { it.id == assigneeId }?.name ?: task.assignee?.name ?: "Unassigned"

    Surface(
        modifier = Modifier.fillMaxSize().semantics { testTag = "task_detail" },
    ) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            TopAppBar(
                title = {
                    Text(
                        (task.number?.let { "#$it · " }.orEmpty()) + task.title.ifBlank { "Task" },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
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
                                TaskChanges(
                                    title = title,
                                    description = description.ifBlank { null },
                                    status = status,
                                    priority = priority,
                                    assigneeId = assigneeId,
                                    dueDate = dueDate.ifBlank { null },
                                )
                            )
                            onClose()
                        },
                        enabled = !busy && title.isNotBlank(),
                    ) { Text("Save") }
                },
            )
            Column(Modifier.padding(horizontal = 16.dp)) {
                task.folder?.name?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Description") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                )
                LabelledDropdown(
                    label = "Status",
                    value = statusLabel,
                    options = statuses.map {
                        (it.name?.takeIf { n -> n.isNotBlank() } ?: humanizeStatus(it.id)) to it.id
                    },
                    onSelect = { status = it },
                )
                LabelledDropdown(
                    label = "Priority",
                    value = priority?.uppercase() ?: "None",
                    options = (listOf(null) + TASK_PRIORITIES).map { (it?.uppercase() ?: "None") to it.orEmpty() },
                    onSelect = { priority = it.ifBlank { null } },
                )
                LabelledDropdown(
                    label = "Assignee",
                    value = assigneeName,
                    options = (listOf<TaskUserRow?>(null) + assignees).map {
                        (it?.name?.takeIf { n -> n.isNotBlank() } ?: "Unassigned") to (it?.id.orEmpty())
                    },
                    onSelect = { assigneeId = it.ifBlank { null } },
                )
                OutlinedTextField(
                    value = dueDate,
                    onValueChange = { dueDate = it },
                    label = { Text("Due date (YYYY-MM-DD)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                )
                // ── tags ────────────────────────────────────────────────────
                Text("Tags", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 14.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(top = 6.dp),
                ) {
                    task.tags.forEach { tag -> TagChip(tag = tag, onRemove = { onRemoveTag(tag.name) }) }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 8.dp),
                ) {
                    OutlinedTextField(
                        value = tagDraft,
                        onValueChange = { tagDraft = it },
                        label = { Text("Add tag") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = {
                            val name = tagDraft.trim()
                            if (name.isNotBlank() && name != "None") { // server rejects "None" (routers/tasks.py:355-358)
                                tagDraft = ""
                                onAddTag(name)
                            }
                        },
                        enabled = tagDraft.isNotBlank(),
                    ) { Icon(Icons.Filled.Add, contentDescription = "Add tag") }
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

/** Label + dropdown-menu picker (no exposed-dropdown dependency). */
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
                    .semantics { testTag = "task_dropdown_$label" },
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

/** Create: folder picker + title + description. Status omitted → the server's default. */
@Composable
private fun CreateTaskDialog(
    folders: List<FolderRow>,
    onDismiss: () -> Unit,
    onCreate: (folderId: String, title: String, description: String) -> Unit,
) {
    var folderId by remember { mutableStateOf(folders.firstOrNull()?.id.orEmpty()) }
    var title by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var folderMenuOpen by remember { mutableStateOf(false) }
    val folderName = folders.firstOrNull { it.id == folderId }?.name.orEmpty()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New task", maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            Column {
                Box {
                    OutlinedTextField(
                        value = folderName,
                        onValueChange = {},
                        readOnly = true,
                        label = { Text("Folder") },
                        singleLine = true,
                        trailingIcon = { Text("▾", color = MaterialTheme.colorScheme.onSurfaceVariant) },
                        enabled = folders.isNotEmpty(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { folderMenuOpen = true }
                            .semantics { testTag = "task_create_folder" },
                    )
                    DropdownMenu(expanded = folderMenuOpen, onDismissRequest = { folderMenuOpen = false }) {
                        folders.forEach { folder ->
                            DropdownMenuItem(
                                text = { Text(folder.name) },
                                onClick = { folderMenuOpen = false; folderId = folder.id },
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Description") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                )
                if (folders.isEmpty()) {
                    Text(
                        "No folders yet — tasks live in folders.",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onCreate(folderId, title, description) },
                enabled = folderId.isNotBlank() && title.isNotBlank(),
            ) { Text("Create") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
