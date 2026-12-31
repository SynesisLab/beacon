package dev.beacon.feature.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Interactive Open Terminal shell surface. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TerminalShellScreen(
    vm: TerminalShellViewModel,
    machineId: String,
    onBack: () -> Unit,
    header: (@Composable () -> Unit)? = null,
) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val density = LocalDensity.current
    val inputDraft = remember(machineId) { TerminalShellDraftController() }
    var draft by remember(machineId) { mutableStateOf(inputDraft.value) }

    LaunchedEffect(machineId) { vm.bind(machineId) }
    LaunchedEffect(ui.phase) {
        if (ui.phase == TerminalShellViewModel.Phase.Live) {
            runCatching { focusRequester.requestFocus() }
        }
    }

    val leave: () -> Unit = {
        vm.close()
        onBack()
    }

    Scaffold(
        topBar = {
            header?.invoke() ?: TopAppBar(
                title = {
                    Text(
                        ui.processName,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = leave) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                    }
                },
                actions = {
                    if (ui.phase == TerminalShellViewModel.Phase.Live) {
                        IconButton(onClick = { keyboard?.show() }) {
                            Icon(Icons.Filled.Keyboard, "Keyboard")
                        }
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
                .focusable()
                .onPreviewKeyEvent { event ->
                    handleTerminalKey(vm, event, inputDraft) { draft = inputDraft.value }
                },
        ) {
            ui.status?.let { status ->
                Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
                    Text(
                        status,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .onSizeChanged { size ->
                        val charWidth = with(density) { 8.dp.toPx() }
                        val lineHeight = with(density) { 18.dp.toPx() }
                        vm.resize(
                            (size.width / charWidth).toInt().coerceAtLeast(1),
                            (size.height / lineHeight).toInt().coerceAtLeast(1),
                        )
                    },
            ) {
                TerminalOutput(output = ui.output)
                when (ui.phase) {
                    TerminalShellViewModel.Phase.Loading,
                    TerminalShellViewModel.Phase.Connecting,
                    -> TerminalProgress(
                        connecting = ui.phase == TerminalShellViewModel.Phase.Connecting,
                    )
                    TerminalShellViewModel.Phase.Error -> TerminalError(
                        message = ui.error ?: "Terminal connection failed.",
                        onRetry = vm::retry,
                    )
                    else -> Unit
                }
            }
            if (ui.phase == TerminalShellViewModel.Phase.Live) {
                TouchKeys(
                    ui = ui,
                    vm = vm,
                    onKey = { key ->
                        inputDraft.directKey(key)
                        draft = inputDraft.value
                        vm.sendKey(key)
                    },
                    onBackspace = {
                        inputDraft.directBackspace()
                        draft = inputDraft.value
                        vm.backspace()
                    },
                    onText = { text ->
                        if (ui.ctrlHeld) inputDraft.reset() else inputDraft.directText(text)
                        draft = inputDraft.value
                        vm.sendText(text)
                    },
                )
                ShellKeyboardInput(
                    draft = draft,
                    onDraftChange = { next ->
                        val edit = inputDraft.ime(next)
                        draft = inputDraft.value
                        if (edit.deletedCodePoints > 0) vm.backspace(edit.deletedCodePoints)
                        if (edit.inserted.isNotEmpty()) vm.sendText(edit.inserted)
                    },
                    focusRequester = focusRequester,
                )
            }
        }
    }
}

@Composable
private fun TerminalOutput(output: String) {
    val scroll = rememberScrollState()
    LaunchedEffect(output) { scroll.scrollTo(scroll.maxValue) }
    Text(
        text = output.ifBlank { " " },
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .verticalScroll(scroll)
            .padding(12.dp),
        fontFamily = FontFamily.Monospace,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = MaterialTheme.colorScheme.onSurface,
    )
}

@Composable
private fun TerminalProgress(connecting: Boolean) {
    Box(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.92f)),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            Text(
                if (connecting) "Connecting to shell…" else "Creating terminal session…",
                modifier = Modifier.padding(top = 12.dp),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun TerminalError(message: String, onRetry: () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.94f)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(24.dp),
        ) {
            Text(message, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onRetry) { Text("New shell") }
        }
    }
}

@Composable
private fun TouchKeys(
    ui: TerminalShellViewModel.TerminalShellUi,
    vm: TerminalShellViewModel,
    onKey: (TerminalShellKey) -> Unit,
    onBackspace: () -> Unit,
    onText: (String) -> Unit,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        FilterChip(
            selected = ui.ctrlHeld,
            onClick = vm::toggleCtrl,
            label = { Text("Ctrl") },
        )
        TouchKey("Tab") { onKey(TerminalShellKey.TAB) }
        TouchKey("Esc") { onKey(TerminalShellKey.ESCAPE) }
        TouchKey("↵") { onKey(TerminalShellKey.ENTER) }
        TouchKey("⌫") { onBackspace() }
        TouchKey("↑") { onKey(TerminalShellKey.ARROW_UP) }
        TouchKey("↓") { onKey(TerminalShellKey.ARROW_DOWN) }
        TouchKey("←") { onKey(TerminalShellKey.ARROW_LEFT) }
        TouchKey("→") { onKey(TerminalShellKey.ARROW_RIGHT) }
        listOf("|", "~", "/", "-", "_").forEach { value ->
            TouchKey(value) { onText(value) }
        }
    }
}

@Composable
private fun TouchKey(label: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            fontFamily = FontFamily.Monospace,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@Composable
private fun ShellKeyboardInput(
    draft: String,
    onDraftChange: (String) -> Unit,
    focusRequester: FocusRequester,
) {
    BasicTextField(
        value = draft,
        onValueChange = onDraftChange,
        singleLine = true,
        modifier = Modifier
            .fillMaxWidth()
            .height(40.dp)
            .focusRequester(focusRequester)
            .focusable(),
        textStyle = MaterialTheme.typography.bodyMedium.copy(color = Color.Transparent),
        decorationBox = { inner ->
            Box(modifier = Modifier.padding(horizontal = 12.dp), contentAlignment = Alignment.CenterStart) {
                if (draft.isEmpty()) {
                    Text(
                        "Type to send…",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                inner()
            }
        },
    )
}

/** Hardware keys go straight to the shell; printable IME input uses the draft diff. */
private fun handleTerminalKey(
    vm: TerminalShellViewModel,
    event: KeyEvent,
    inputDraft: TerminalShellDraftController,
    onDraftChange: (String) -> Unit,
): Boolean {
    val native = event.nativeKeyEvent
    if (native.action != android.view.KeyEvent.ACTION_DOWN) return false
    val key = TerminalShellKeys.fromAndroidKeyCode(native.keyCode)
    if (key != null) {
        inputDraft.directKey(key)
        onDraftChange(inputDraft.value)
        vm.sendKey(key, ctrl = native.isCtrlPressed)
        return true
    }
    if (native.isCtrlPressed) {
        val char = when {
            native.keyCode in android.view.KeyEvent.KEYCODE_A..android.view.KeyEvent.KEYCODE_Z ->
                ('A' + (native.keyCode - android.view.KeyEvent.KEYCODE_A)).toString()
            native.unicodeChar != 0 -> native.unicodeChar.toChar().toString()
            else -> null
        }
        if (char != null) {
            inputDraft.reset()
            onDraftChange(inputDraft.value)
            vm.sendText(char, ctrl = true)
            return true
        }
    }
    return false
}
