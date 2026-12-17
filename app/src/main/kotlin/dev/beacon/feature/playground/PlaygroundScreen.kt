package dev.beacon.feature.playground

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * B15 playground (gap-analysis): the standalone Chat / Completions / Images
 * tabs (web parity Playground.svelte:60-90). Rendered from PlaygroundUi
 * alone — state-driven like every other surface screen. The admin gate
 * (Sidebar.svelte:486-487) hides the sidebar row; the route itself is only
 * reachable from there.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaygroundScreen(
    ui: PlaygroundUi,
    onBack: () -> Unit,
    onSelectModel: (String) -> Unit,
    onSetSystemPrompt: (String) -> Unit,
    onSendChat: (String) -> Unit,
    onSendCompletion: (String) -> Unit,
    onGenerateImages: (String) -> Unit,
    onStop: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var tab by remember { mutableStateOf(PlaygroundTab.Chat) }

    Scaffold(
        modifier = modifier.semantics { testTag = "playground_screen" },
        topBar = {
            TopAppBar(
                title = { Text("Playground", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            // The tab strip (web parity Playground.svelte:60-90 — Chat /
            // Completions / Images).
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp)
                    .semantics { testTag = "playground_tabs" },
            ) {
                PlaygroundTab.entries.forEach { t ->
                    TextButton(
                        onClick = { tab = t },
                        modifier = Modifier.semantics { testTag = "playground_tab_${t.name.lowercase()}" },
                    ) {
                        Text(
                            t.label,
                            fontWeight = if (tab == t) FontWeight.Medium else FontWeight.Normal,
                            color = if (tab == t) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                }
            }
            HorizontalDivider()
            when (tab) {
                PlaygroundTab.Chat -> ChatTab(
                    ui = ui,
                    onSelectModel = onSelectModel,
                    onSetSystemPrompt = onSetSystemPrompt,
                    onSend = onSendChat,
                    onStop = onStop,
                )
                PlaygroundTab.Completions -> CompletionsTab(
                    ui = ui,
                    onSelectModel = onSelectModel,
                    onSend = onSendCompletion,
                    onStop = onStop,
                )
                PlaygroundTab.Images -> ImagesTab(
                    ui = ui,
                    onGenerate = onGenerateImages,
                )
            }
        }
    }
}

enum class PlaygroundTab(val label: String) {
    Chat("Chat"),
    Completions("Completions"),
    Images("Images"),
}

// ── Chat tab ────────────────────────────────────────────────────────────────

@Composable
private fun ChatTab(
    ui: PlaygroundUi,
    onSelectModel: (String) -> Unit,
    onSetSystemPrompt: (String) -> Unit,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
) {
    var draft by remember { mutableStateOf("") }
    var showSystem by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize()) {
        ModelPickerRow(ui = ui, onSelectModel = onSelectModel)
        // The system-prompt disclosure (web parity Chat.svelte: showSystem).
        TextButton(onClick = { showSystem = !showSystem }) {
            Text(if (showSystem) "Hide system prompt" else "System prompt")
        }
        if (showSystem) {
            OutlinedTextField(
                value = ui.systemPrompt,
                onValueChange = onSetSystemPrompt,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                placeholder = { Text("System prompt…") },
                minLines = 2,
            )
        }
        HorizontalDivider()
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .semantics { testTag = "playground_chat_messages" },
        ) {
            items(ui.chatMessages, key = { it.id }) { message ->
                PlaygroundMessageView(message)
                HorizontalDivider()
            }
        }
        ui.error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 12.dp))
        }
        ComposerRow(
            draft = draft,
            onDraftChange = { draft = it },
            streaming = ui.chatStreaming,
            onSend = { onSend(draft); draft = "" },
            onStop = onStop,
            placeholder = "Message…",
        )
    }
}

@Composable
private fun PlaygroundMessageView(message: PlaygroundMessage) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
            .semantics { testTag = "playground_msg_" + message.id },
    ) {
        Text(
            if (message.role == "user") "You" else "Assistant",
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.primary,
        )
        Text(message.text, style = MaterialTheme.typography.bodyMedium)
    }
}

// ── Completions tab ─────────────────────────────────────────────────────────

@Composable
private fun CompletionsTab(
    ui: PlaygroundUi,
    onSelectModel: (String) -> Unit,
    onSend: (String) -> Unit,
    onStop: () -> Unit,
) {
    var draft by remember { mutableStateOf("") }

    Column(Modifier.fillMaxSize()) {
        ModelPickerRow(ui = ui, onSelectModel = onSelectModel)
        HorizontalDivider()
        // The streaming completion area (web parity Completions.svelte).
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .semantics { testTag = "playground_completion_output" },
        ) {
            if (ui.completionText.isEmpty() && !ui.completionStreaming) {
                Text(
                    "The completion appears here.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp),
                )
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    item {
                        Text(
                            ui.completionText,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                }
            }
        }
        ui.error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 12.dp))
        }
        ComposerRow(
            draft = draft,
            onDraftChange = { draft = it },
            streaming = ui.completionStreaming,
            onSend = { onSend(draft); draft = "" },
            onStop = onStop,
            placeholder = "Text to complete…",
        )
    }
}

// ── Images tab ──────────────────────────────────────────────────────────────

@Composable
private fun ImagesTab(
    ui: PlaygroundUi,
    onGenerate: (String) -> Unit,
) {
    var prompt by remember { mutableStateOf("") }

    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = prompt,
                onValueChange = { prompt = it },
                modifier = Modifier.weight(1f),
                placeholder = { Text("Image prompt…") },
                singleLine = true,
            )
            IconButton(
                onClick = { onGenerate(prompt); prompt = "" },
                modifier = Modifier.semantics { testTag = "playground_images_generate" },
            ) {
                if (ui.imagesLoading) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Generate")
                }
            }
        }
        ui.error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 12.dp))
        }
        // The generated-image rows (web parity Images.svelte:136-145 renders
        // <img src={image.url}>; Beacon lists the rows — the url is a relative
        // /api/v1/files/{id}/content path needing the Bearer header, so inline
        // preview is a follow-up, same as the GeneratedImage ChatPart).
        LazyColumn(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .semantics { testTag = "playground_images_list" },
        ) {
            items(ui.generatedImages) { url ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                        .semantics { testTag = "playground_image_row" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Generated image",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        url,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                HorizontalDivider()
            }
        }
    }
}

// ── Shared chrome ───────────────────────────────────────────────────────────

@Composable
private fun ModelPickerRow(ui: PlaygroundUi, onSelectModel: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val selected = ui.models.firstOrNull { it.id == ui.selectedModelId }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 4.dp)
            .semantics { testTag = "playground_model_picker" },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box {
            TextButton(onClick = { expanded = true }) {
                Text(
                    selected?.name ?: selected?.id ?: "Select model",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                ui.models.forEach { model ->
                    DropdownMenuItem(
                        text = { Text(model.name.ifBlank { model.id }) },
                        onClick = {
                            onSelectModel(model.id)
                            expanded = false
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun ComposerRow(
    draft: String,
    onDraftChange: (String) -> Unit,
    streaming: Boolean,
    onSend: () -> Unit,
    onStop: () -> Unit,
    placeholder: String,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = draft,
            onValueChange = onDraftChange,
            modifier = Modifier.weight(1f),
            placeholder = { Text(placeholder) },
            singleLine = true,
        )
        IconButton(
            onClick = if (streaming) onStop else onSend,
            modifier = Modifier.semantics { testTag = "playground_send" },
        ) {
            if (streaming) {
                // The stop square (web parity Chat.svelte stopResponse).
                Box(
                    Modifier
                        .size(14.dp)
                        .background(MaterialTheme.colorScheme.onSurface, RoundedCornerShape(2.dp))
                        .semantics { testTag = "playground_stop" },
                )
            } else {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send")
            }
        }
    }
}