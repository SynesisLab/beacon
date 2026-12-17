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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.beacon.core.api.SkillDetailRow
import dev.beacon.core.api.SkillFilesResponse
import dev.beacon.core.api.SkillFileSummary
import dev.beacon.core.api.SkillListPage
import dev.beacon.core.api.SkillRow
import dev.beacon.core.api.SkillsApis
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject

/**
 * B7 skills surface (gap-analysis Phase 5): list + toggle + create/edit/delete
 * behind the per-user workspace permission `skills` (NOT a config flag — the
 * session payload carries it, auths.py:256; the web gates its Workspace tab
 * with `role === 'admin' || permissions.workspace.skills`, Workspace.
 * svelte:56). Wire proofs: docs/protocol-notes.md §Skills.
 *
 * The list row rides GET /skills/list (the WRAPPED {items,total} with
 * `write_access`); content is NOT on the row — the detail overlay fetches
 * GET /id/{id} + /id/{id}/files. Timestamps are epoch SECONDS (models/skills.
 * py:198-199) — epochToMillis normalizes by magnitude.
 */
data class SkillsUi(
    val loading: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null,
    val skills: List<SkillRow> = emptyList(),
    val openSkillId: String? = null,
    /** The list row behind the OPEN overlay (actions carry rows). */
    val openRow: SkillRow? = null,
    /** Detail row of the OPEN skill (content body; null while loading). */
    val detail: SkillDetailRow? = null,
    /** Files of the OPEN skill (null while loading). */
    val files: SkillFilesResponse? = null,
    /** Non-null while the editor overlay is open for the OPEN skill. */
    val editing: Boolean = false,
)

data class SkillsActions(
    val onBack: () -> Unit = {},
    val onOpen: (SkillRow) -> Unit = {},
    val onClose: () -> Unit = {},
    val onCreate: (name: String, description: String, content: String) -> Unit =
        { _, _, _ -> },
    val onToggle: (SkillRow) -> Unit = {},
    val onDelete: (SkillRow) -> Unit = {},
    val onStartEdit: () -> Unit = {},
    val onCancelEdit: () -> Unit = {},
    val onSaveEdit: (name: String, description: String, content: String) -> Unit =
        { _, _, _ -> },
)

@HiltViewModel
class SkillsViewModel @Inject constructor(
    private val apis: SkillsApis,
) : ViewModel() {
    private val _state = MutableStateFlow(SkillsUi())
    val state: StateFlow<SkillsUi> = _state

    fun refresh() {
        _state.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            val result = runCatching { apis.list() }
            _state.update {
                it.copy(
                    skills = result.getOrDefault(SkillListPage()).items,
                    loading = false,
                    error = if (result.isSuccess) null else result.exceptionOrNull()?.message,
                )
            }
        }
    }

    fun open(skill: SkillRow) {
        _state.update {
            it.copy(openSkillId = skill.id, openRow = skill, detail = null, files = null, editing = false)
        }
        loadDetail(skill.id)
    }

    fun close() {
        _state.update { it.copy(openSkillId = null, openRow = null, detail = null, files = null, editing = false) }
    }

    private fun loadDetail(skillId: String) {
        viewModelScope.launch {
            val detail = runCatching { apis.detail(skillId) }
            val files = runCatching { apis.files(skillId) }
            _state.update {
                it.copy(
                    detail = detail.getOrNull(),
                    files = files.getOrDefault(SkillFilesResponse()),
                    error = if (detail.isSuccess) null else detail.exceptionOrNull()?.message,
                )
            }
        }
    }

    /** Create: the server slugs the id (routers/skills.py:230-236); we send the
     *  slug of the name so the stored id is predictable. */
    fun create(name: String, description: String, content: String) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val result = runCatching {
                apis.create(
                    buildJsonObject {
                        put("id", skillsSlugId(name))
                        put("name", name.trim())
                        if (description.isNotBlank()) put("description", description.trim())
                        put("content", content)
                    },
                )
            }
            _state.update { it.copy(busy = false, error = if (result.isSuccess) null else "Creating the skill failed") }
            if (result.isSuccess) refresh()
        }
    }

    fun toggle(skill: SkillRow) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val ok = runCatching { apis.toggle(skill.id) }.isSuccess
            _state.update { it.copy(busy = false, error = if (ok) null else "Toggling the skill failed") }
            if (ok) {
                refresh()
                if (_state.value.openSkillId == skill.id) loadDetail(skill.id)
            }
        }
    }

    fun delete(skill: SkillRow) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            // DELETE answers a bare bool — decode it, never trust the 200
            // (routers/skills.py:508-549).
            val ok = runCatching { apis.delete(skill.id) }.getOrDefault(false)
            _state.update { it.copy(busy = false, error = if (ok) null else "Deleting the skill failed") }
            if (ok) {
                if (_state.value.openSkillId == skill.id) close()
                refresh()
            }
        }
    }

    /** Edit: full SkillForm (id + name required, models/skills.py:103-105);
     *  only set fields apply server-side (:365). */
    fun saveEdit(name: String, description: String, content: String) {
        val skillId = _state.value.openSkillId ?: return
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val result = runCatching {
                apis.update(
                    skillId,
                    buildJsonObject {
                        put("id", skillId)
                        put("name", name.trim())
                        if (description.isNotBlank()) put("description", description.trim())
                        put("content", content)
                    },
                )
            }
            _state.update { it.copy(busy = false, editing = false, error = if (result.isSuccess) null else "Saving failed") }
            if (result.isSuccess) {
                refresh()
                loadDetail(skillId)
            }
        }
    }

    fun startEdit() {
        _state.update { it.copy(editing = true) }
    }

    fun cancelEdit() {
        _state.update { it.copy(editing = false) }
    }
}

// ── Rules (proofs: docs/protocol-notes.md §Skills) ───────────────────────────

/**
 * Slug an id the way the server does on create (routers/skills.py:230-236):
 * lowercase, spaces→'-', then anything outside `[a-z0-9_-]+` is dropped. The
 * server rejects a bad slug with 400 — sending one up front keeps the create
 * round-trip from failing on a name with symbols.
 */
internal fun skillsSlugId(name: String): String =
    name.trim().lowercase().replace(' ', '-').filter { it.isLetterOrDigit() || it == '_' || it == '-' }

/** Active/inactive label; `is_active` defaults true (models/skills.py:82). */
internal fun skillsActiveLabel(isActive: Boolean): String = if (isActive) "Active" else "Inactive"

/** The write-access gate on the row: `write_access` is the server's own verdict
 *  (SkillAccessResponse, models/skills.py:90-92) — hide edit/toggle/delete
 *  when it is absent or false. */
internal fun skillsCanWrite(row: SkillRow): Boolean = row.write_access == true

/** File summary label: "path · size" (size null hides the chip, skill_files.
 *  py:345-346). */
internal fun skillsFileLabel(file: SkillFileSummary): String {
    val size = file.size?.let { " · ${it} B" }.orEmpty()
    return file.path + size
}

// ── Screen ──────────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SkillsScreen(
    ui: SkillsUi,
    actions: SkillsActions,
    modifier: Modifier = Modifier,
) {
    var createOpen by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize()) {
        Scaffold(
            modifier = modifier.semantics { testTag = "skills_screen" },
            topBar = {
                TopAppBar(
                    title = { Text("Skills", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = {
                        IconButton(onClick = actions.onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    },
                )
            },
            floatingActionButton = {
                FloatingActionButton(onClick = { createOpen = true }) {
                    Icon(Icons.Filled.Add, contentDescription = "New skill")
                }
            },
        ) { padding ->
            Column(Modifier.padding(padding).fillMaxSize().fillMaxWidth()) {
                ui.error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp))
                }
                if (ui.loading && ui.skills.isEmpty()) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(ui.skills, key = { it.id }) { skill ->
                        SkillListRow(skill = skill, onClick = { actions.onOpen(skill) })
                        HorizontalDivider()
                    }
                    if (ui.skills.isEmpty() && !ui.loading && ui.error == null) {
                        item {
                            Text(
                                "No skills yet.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    }
                }
            }
        }

        // The detail overlay stacks ABOVE the scaffold (the teams/calendar
        // pattern — material3 1.4.0 has no Dialog).
        val openRow = ui.openRow
        if (openRow != null) {
            SkillDetailOverlay(
                row = openRow,
                skill = ui.detail,
                files = ui.files,
                busy = ui.busy,
                editing = ui.editing,
                onClose = actions.onClose,
                onToggle = { actions.onToggle(openRow) },
                onDelete = { actions.onDelete(openRow) },
                onStartEdit = actions.onStartEdit,
                onCancelEdit = actions.onCancelEdit,
                onSaveEdit = actions.onSaveEdit,
            )
        }
    }

    if (createOpen) {
        SkillEditDialog(
            title = "New skill",
            initialName = "",
            initialDescription = "",
            initialContent = "",
            confirmLabel = "Create",
            busy = ui.busy,
            onDismiss = { createOpen = false },
            onConfirm = { name, description, content ->
                createOpen = false
                actions.onCreate(name, description, content)
            },
        )
    }
}

/** List row: name + description + active/inactive label. */
@Composable
private fun SkillListRow(skill: SkillRow, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp)
            .semantics { testTag = "skill_row_" + skill.id },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(skill.name.ifBlank { "Untitled" }, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                skill.description?.takeIf { it.isNotBlank() } ?: "—",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            skillsActiveLabel(skill.is_active),
            style = MaterialTheme.typography.labelMedium,
            color = if (skill.is_active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { testTag = "skill_active_${skill.id}" },
        )
    }
}

/**
 * Full-screen skill detail (the teams overlay pattern): description + content
 * body, file list, and write-gated Toggle / Edit / Delete controls. The editor
 * reuses the create dialog (same SkillForm fields).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SkillDetailOverlay(
    row: SkillRow,
    skill: SkillDetailRow?,
    files: SkillFilesResponse?,
    busy: Boolean,
    editing: Boolean,
    onClose: () -> Unit,
    onToggle: () -> Unit,
    onDelete: () -> Unit,
    onStartEdit: () -> Unit,
    onCancelEdit: () -> Unit,
    onSaveEdit: (String, String, String) -> Unit,
) {
    val canWrite = skillsCanWrite(row)

    Surface(modifier = Modifier.fillMaxSize().semantics { testTag = "skill_detail_overlay" }) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            TopAppBar(
                title = { Text(skill?.name?.ifBlank { "Skill" } ?: "Skill", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
            if (skill == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                return@Column
            }
            Column(Modifier.padding(horizontal = 16.dp)) {
                skill.description?.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 10.dp)) {
                    Text(
                        skillsActiveLabel(skill.is_active),
                        style = MaterialTheme.typography.labelLarge,
                        color = if (skill.is_active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    if (canWrite) {
                        OutlinedButton(onClick = onToggle, enabled = !busy) {
                            Text(if (skill.is_active) "Disable" else "Enable")
                        }
                        TextButton(onClick = onStartEdit, enabled = !busy) { Text("Edit") }
                        OutlinedButton(onClick = onDelete, enabled = !busy) { Text("Delete") }
                    }
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                if (editing) {
                    SkillEditDialog(
                        title = "Edit skill",
                        initialName = skill.name,
                        initialDescription = skill.description.orEmpty(),
                        initialContent = skill.content,
                        confirmLabel = "Save",
                        busy = busy,
                        onDismiss = onCancelEdit,
                        onConfirm = onSaveEdit,
                    )
                } else {
                    Text("Content", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        skill.content.ifBlank { "—" },
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                    Text(
                        "Files",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 14.dp),
                    )
                    files?.files?.forEach { file ->
                        Text(
                            skillsFileLabel(file),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 3.dp)
                                .semantics { testTag = "skill_file_" + file.path },
                        )
                    }
                    if (files == null || files.files.isEmpty()) {
                        Text(
                            "No files.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * Name + description + content form. Used for BOTH create (id slugged from the
 * name client-side, matching routers/skills.py:230-236) and edit (the id is
 * already stored; the server applies only set fields, :365).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SkillEditDialog(
    title: String,
    initialName: String,
    initialDescription: String,
    initialContent: String,
    confirmLabel: String,
    busy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (name: String, description: String, content: String) -> Unit,
) {
    var name by remember { mutableStateOf(initialName) }
    var description by remember { mutableStateOf(initialDescription) }
    var content by remember { mutableStateOf(initialContent) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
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
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Description") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                )
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    label = { Text("Content") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(name, description, content) },
                enabled = !busy && name.isNotBlank(),
            ) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}