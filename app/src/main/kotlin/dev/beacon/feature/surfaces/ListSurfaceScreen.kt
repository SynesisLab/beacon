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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.unit.dp

// ── M4 fix: Workspace as REAL sections (prompts/tools/knowledge rows), not a
// prompts-only list with bullet header.

/**
 * C4 · the Workspace surface's callbacks (state-driven like the other surfaces,
 * so a golden can render it). [createPrompt]/[updatePrompt]/[deletePrompt] ride
 * POST /create, POST /id/{id}/update, DELETE /id/{id}/delete. The models writes
 * ride POST /models/create, POST /models/model/update, POST /models/model/toggle
 * (id in the QUERY), POST /models/model/delete (id in the body).
 */
data class WorkspaceActions(
    val onPrompt: (dev.beacon.core.api.PromptRow) -> Unit = {},
    val onSkills: () -> Unit = {},
    val createPrompt: (String, String, String) -> Unit = { _, _, _ -> },
    val updatePrompt: (String, String, String, String) -> Unit = { _, _, _, _ -> },
    val deletePrompt: (String) -> Unit = {},
    val createModel: (String, String?, String, String) -> Unit = { _, _, _, _ -> },
    val updateModel: (String, String?, String, String) -> Unit = { _, _, _, _ -> },
    val toggleModel: (String) -> Unit = {},
    val deleteModel: (String) -> Unit = {},
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceScreen(
    state: LoaderState,
    actions: WorkspaceActions,
    onBack: () -> Unit,
) {
    // C4 · the prompt editor (create/edit). null = closed. The write
    // affordances are gated by promptsWriteGate (workspace.prompts permission).
    var promptEditor by remember { mutableStateOf<PromptEditor?>(null) }
    // C4 · the model preset editor (create/edit). null = closed. Gated by
    // modelsGate (workspace.models permission); per-row writes additionally
    // require the row's write_access (models.py:296-308).
    var modelEditor by remember { mutableStateOf<ModelEditor?>(null) }

    androidx.compose.material3.Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Workspace", maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(Modifier.padding(padding).fillMaxSize()) {
            if (state.loading && state.prompts.isEmpty()) {
                item { SectionHeader("Loading…") }
            }
            // C4 · Models section (web parity: Workspace.svelte:161-176 — the
            // section shows for `role === 'admin' || permissions.workspace.
            // models`). Rows come from GET /api/v1/models/list; the per-row
            // ⋯ menu requires the row's write_access (models.py:296-308).
            if (state.modelsGate) {
                item { SectionHeader("Models") }
                item {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { modelEditor = ModelEditor(null, "", null, "", "") }
                            .padding(horizontal = 20.dp, vertical = 12.dp)
                            .semantics { testTag = "workspace_new_model_row" },
                    ) {
                        Text(
                            "＋ New model",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    HorizontalDivider()
                }
                items(state.models, key = { it.id }) { model ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(model.name, style = MaterialTheme.typography.titleMedium)
                            Text(
                                model.id + if (model.is_active == false) " · inactive" else "",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (model.write_access == true) {
                            var menuOpen by remember { mutableStateOf(false) }
                            Box {
                                TextButton(onClick = { menuOpen = true }) {
                                    Text("⋯", style = MaterialTheme.typography.titleMedium)
                                }
                                DropdownMenu(
                                    expanded = menuOpen,
                                    onDismissRequest = { menuOpen = false },
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("Edit") },
                                        onClick = {
                                            menuOpen = false
                                            modelEditor = ModelEditor(
                                                model.id, model.id, model.base_model_id,
                                                model.name, model.description.orEmpty(),
                                            )
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text(if (model.is_active == false) "Enable" else "Disable") },
                                        onClick = {
                                            menuOpen = false
                                            actions.toggleModel(model.id)
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Delete") },
                                        onClick = {
                                            menuOpen = false
                                            actions.deleteModel(model.id)
                                        },
                                    )
                                }
                            }
                        }
                    }
                    HorizontalDivider()
                }
            }
            if (state.prompts.isNotEmpty() || state.promptsWriteGate) {
                item { SectionHeader("Prompts") }
                // C4 · ＋ New prompt (gated by workspace.prompts).
                if (state.promptsWriteGate) {
                    item {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { promptEditor = PromptEditor(null, "", "", "") }
                                .padding(horizontal = 20.dp, vertical = 12.dp)
                                .semantics { testTag = "workspace_new_prompt_row" },
                        ) {
                            Text(
                                "＋ New prompt",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        HorizontalDivider()
                    }
                }
                items(state.prompts, key = { it.command }) { prompt ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { actions.onPrompt(prompt) }
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(prompt.name, style = MaterialTheme.typography.titleMedium)
                            Text(
                                "/${prompt.command}",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        // C4 · edit / delete (gated by workspace.prompts).
                        if (state.promptsWriteGate) {
                            var menuOpen by remember { mutableStateOf(false) }
                            Box {
                                TextButton(onClick = { menuOpen = true }) {
                                    Text("⋯", style = MaterialTheme.typography.titleMedium)
                                }
                                DropdownMenu(
                                    expanded = menuOpen,
                                    onDismissRequest = { menuOpen = false },
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("Edit") },
                                        onClick = {
                                            menuOpen = false
                                            promptEditor = PromptEditor(
                                                prompt.id, prompt.command, prompt.name, prompt.content.orEmpty(),
                                            )
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Delete") },
                                        onClick = {
                                            menuOpen = false
                                            prompt.id?.let { actions.deletePrompt(it) }
                                        },
                                    )
                                }
                            }
                        }
                    }
                    HorizontalDivider()
                }
            }
            if (state.tools.isNotEmpty()) {
                item { SectionHeader("Tools") }
                items(state.tools, key = { it.id }) { tool ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                    ) {
                        Text(tool.name, style = MaterialTheme.typography.titleMedium)
                    }
                    HorizontalDivider()
                }
            }
            if (state.knowledge.isNotEmpty()) {
                item { SectionHeader("Knowledge") }
                items(state.knowledge, key = { it.id }) { knowledge ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                    ) {
                        Column {
                            Text(knowledge.name, style = MaterialTheme.typography.titleMedium)
                            knowledge.description?.let {
                                Text(
                                    it,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    HorizontalDivider()
                }
            }
            // B7 skills section: gated by the PER-USER workspace permission
            // `skills` (NOT a config flag — the session payload carries it,
            // auths.py:256; same rule as the web's Workspace tab, Workspace.
            // svelte:56). Tapping the section opens the Skills surface.
            if (state.skillsGate) {
                item {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { actions.onSkills() }
                            .padding(horizontal = 20.dp, vertical = 12.dp)
                            .semantics { testTag = "workspace_skills_row" },
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Skills", style = MaterialTheme.typography.titleMedium)
                            Text(
                                "Manage the skills available to chats",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    HorizontalDivider()
                }
            }
            if (state.prompts.isEmpty() && state.tools.isEmpty() && state.knowledge.isEmpty() &&
                state.models.isEmpty() && !state.modelsGate && !state.skillsGate && !state.loading
            ) {
                item {
                    Text(
                        "No workspace items on this server yet.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
            }
        }
    }
    // C4 · the prompt editor sheet (create/edit). Save rides POST /create or
    // POST /id/{id}/update; the sheet closes on save or dismiss.
    promptEditor?.let { editor ->
        PromptEditorSheet(
            editor = editor,
            onDismiss = { promptEditor = null },
            onSave = { command, name, content ->
                val id = editor.promptId
                if (id == null) actions.createPrompt(command, name, content)
                else actions.updatePrompt(id, command, name, content)
                promptEditor = null
            },
        )
    }
    // C4 · the model preset editor sheet (create/edit). Save rides POST
    // /models/create or POST /models/model/update; the base-model picker lists
    // the chat registry minus machines (state.baseModels).
    modelEditor?.let { editor ->
        ModelEditorSheet(
            editor = editor,
            baseModels = state.baseModels,
            onDismiss = { modelEditor = null },
            onSave = { id, baseModelId, name, description ->
                if (editor.modelId == null) actions.createModel(id, baseModelId, name, description)
                else actions.updateModel(editor.modelId, baseModelId, name, description)
                modelEditor = null
            },
        )
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp),
    )
}

/** C4 · the prompt editor's draft state. [promptId] null = create mode. */
private data class PromptEditor(
    val promptId: String?,
    val command: String,
    val name: String,
    val content: String,
)

/**
 * C4 · the prompt editor sheet (create/edit). Three fields — the /slash
 * command, the display name, the content — riding POST /create or
 * POST /id/{id}/update {command, name, content} (prompts.py:139/:241).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PromptEditorSheet(
    editor: PromptEditor,
    onDismiss: () -> Unit,
    onSave: (command: String, name: String, content: String) -> Unit,
) {
    var command by remember { mutableStateOf(editor.command) }
    var name by remember { mutableStateOf(editor.name) }
    var content by remember { mutableStateOf(editor.content) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Text(
                if (editor.promptId == null) "New prompt" else "Edit prompt",
                style = MaterialTheme.typography.titleMedium,
            )
            OutlinedTextField(
                value = command,
                onValueChange = { command = it },
                singleLine = true,
                label = { Text("Command (the /slash name)") },
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            )
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                label = { Text("Name") },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
            OutlinedTextField(
                value = content,
                onValueChange = { content = it },
                label = { Text("Content") },
                minLines = 3,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
            Row(
                horizontalArrangement = Arrangement.End,
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            ) {
                TextButton(onClick = onDismiss) { Text("Cancel") }
                TextButton(
                    onClick = {
                        if (command.isNotBlank() && name.isNotBlank()) onSave(command, name, content)
                    },
                ) { Text("Save") }
            }
        }
    }
}

/** C4 · the model preset editor's draft state. [modelId] null = create mode. */
private data class ModelEditor(
    val modelId: String?,
    val id: String,
    val baseModelId: String?,
    val name: String,
    val description: String,
)

/**
 * C4 · the model preset editor sheet (create/edit). Fields: the model id
 * (create only — edit keeps it), the base-model picker (the chat registry
 * minus machines, [baseModels]), the display name, the description. Save rides
 * POST /models/create or POST /models/model/update {id, base_model_id?, name,
 * meta: {description}, params: {}} (models.py:252-266). base_model_id stays
 * optional — the server requires it for non-admins (models.py:390-394) and a
 * refused write answers null, never a crash.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelEditorSheet(
    editor: ModelEditor,
    baseModels: List<dev.beacon.core.api.dto.OwuiModel>,
    onDismiss: () -> Unit,
    onSave: (id: String, baseModelId: String?, name: String, description: String) -> Unit,
) {
    var id by remember { mutableStateOf(editor.id) }
    var baseModelId by remember { mutableStateOf(editor.baseModelId) }
    var name by remember { mutableStateOf(editor.name) }
    var description by remember { mutableStateOf(editor.description) }
    var pickerOpen by remember { mutableStateOf(false) }
    val selectedBase = baseModels.firstOrNull { it.id == baseModelId }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = 20.dp).padding(bottom = 24.dp)) {
            Text(
                if (editor.modelId == null) "New model" else "Edit model",
                style = MaterialTheme.typography.titleMedium,
            )
            if (editor.modelId == null) {
                OutlinedTextField(
                    value = id,
                    onValueChange = { id = it },
                    singleLine = true,
                    label = { Text("Model ID") },
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                )
            } else {
                Text(
                    id,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
            // Base-model picker (web parity: ModelEditor.svelte's base-model
            // selector; the list is the chat registry minus machine rows).
            Box {
                OutlinedTextField(
                    value = selectedBase?.name ?: "",
                    onValueChange = {},
                    readOnly = true,
                    singleLine = true,
                    label = { Text("Base model") },
                    trailingIcon = {
                        IconButton(onClick = { pickerOpen = true }) {
                            Icon(Icons.Default.ArrowDropDown, contentDescription = "Pick a base model")
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
                DropdownMenu(expanded = pickerOpen, onDismissRequest = { pickerOpen = false }) {
                    baseModels.forEach { base ->
                        DropdownMenuItem(
                            text = { Text("${base.name} (${base.id})") },
                            onClick = {
                                pickerOpen = false
                                baseModelId = base.id
                            },
                        )
                    }
                }
            }
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                singleLine = true,
                label = { Text("Name") },
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
            OutlinedTextField(
                value = description,
                onValueChange = { description = it },
                label = { Text("Description") },
                minLines = 2,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            )
            Row(
                horizontalArrangement = Arrangement.End,
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
            ) {
                TextButton(onClick = onDismiss) { Text("Cancel") }
                TextButton(
                    onClick = {
                        if (id.isNotBlank() && name.isNotBlank()) onSave(id, baseModelId, name, description)
                    },
                ) { Text("Save") }
            }
        }
    }
}

/**
 * Shared read-only listing screen for the drawer surfaces (M4-d1). Tap
 * callbacks are per-surface; content stays server-owned (no local writes yet).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun <T> ListSurfaceScreen(
    title: String,
    items: List<T>,
    loading: Boolean,
    error: String?,
    rowKey: (T) -> String,
    onBack: () -> Unit,
    onItem: (T) -> Unit,
    /** Optional create-action FAB (M4-d2: notes/folders). */
    fab: (@Composable () -> Unit)? = null,
    header: (@Composable () -> Unit)? = null,
    row: @Composable (T) -> Unit,
) {
    Scaffold(
        floatingActionButton = { fab?.invoke() },
        topBar = {
            TopAppBar(
                title = {
                    Text(title, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            header?.let { it() }
            when {
                loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                error != null -> Text(
                    error,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(16.dp),
                )
                items.isEmpty() -> Text(
                    "Nothing here yet.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
                else -> LazyColumn {
                    items(items, key = rowKey) { item ->
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .clickable { onItem(item) },
                        ) { row(item) }
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}