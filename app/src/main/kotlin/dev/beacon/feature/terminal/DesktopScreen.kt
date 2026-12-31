package dev.beacon.feature.terminal

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.min

/**
 * B17 · the machine desktop surface (Desktop.svelte parity): a live VNC or
 * frames picture with touch→mouse and keyboard input, a status/error overlay
 * with Retry, and the VNCAuth password dialog.
 *
 * The picture is drawn scaled-to-fit (novnc `scaleViewport = true`,
 * Desktop.svelte:119); touch coordinates map back through the same scale.
 * Keyboard: hardware keys go through [DesktopKeys.map]; soft-keyboard input
 * falls back to [DesktopKeys.domCodeForChar] / the character's keysym.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DesktopScreen(
    vm: DesktopViewModel,
    machineId: String,
    onBack: () -> Unit,
    /** Hosted-in-tab header chrome; null = the default back bar. */
    header: (@Composable () -> Unit)? = null,
) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(machineId) { vm.bind(machineId) }
    LaunchedEffect(Unit) { runCatching { focusRequester.requestFocus() } }

    Scaffold(
        topBar = {
            header?.invoke() ?: TopAppBar(
                title = {
                    Text(
                        ui.desktopName?.ifBlank { null } ?: "Desktop",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    IconButton(onClick = { keyboard?.show() }) {
                        Icon(Icons.Filled.Keyboard, "Keyboard")
                    }
                },
            )
        },
    ) { padding ->
        Box(
            Modifier
                .padding(padding)
                .fillMaxSize()
                .focusRequester(focusRequester)
                .focusable()
                .onPreviewKeyEvent { event -> handleKey(vm, event) },
        ) {
            DesktopCanvasView(
                canvas = vm.canvas,
                onPointer = { x, y, buttons -> vm.sendPointer(x, y, buttons) },
                modifier = Modifier.fillMaxSize(),
            )
            if (ui.status != null || ui.error != null) {
                DesktopOverlay(error = ui.error, status = ui.status, onRetry = vm::retry)
            }
        }
    }

    if (ui.credentialsRequired) {
        PasswordDialog(onSubmit = vm::resumeAuthentication)
    }
}

/** Hardware + soft keyboard → transport key events. Returns true when the key
 *  was consumed. */
private fun handleKey(vm: DesktopViewModel, event: KeyEvent): Boolean {
    val native = event.nativeKeyEvent
    if (native.action != android.view.KeyEvent.ACTION_DOWN &&
        native.action != android.view.KeyEvent.ACTION_UP
    ) return false
    val down = native.action == android.view.KeyEvent.ACTION_DOWN
    val key = DesktopKeys.map(native.keyCode)
    if (key != null) {
        vm.sendKey(key.domCode, key.keysym, native.unicodeChar, down)
        return true
    }
    // Soft-keyboard fallback: the IME may deliver a character without a
    // mappable keyCode.
    if (native.unicodeChar != 0) {
        val c = native.unicodeChar.toChar()
        vm.sendKey(DesktopKeys.domCodeForChar(c), native.unicodeChar, native.unicodeChar, down)
        return true
    }
    return false
}

/** The scaled desktop picture + touch→mouse input. */
@Composable
private fun DesktopCanvasView(
    canvas: DesktopCanvas,
    onPointer: (Int, Int, Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val version by canvas.version.collectAsStateWithLifecycle()
    var containerWidth by remember { mutableStateOf(0) }
    var containerHeight by remember { mutableStateOf(0) }
    val bw = canvas.width
    val bh = canvas.height

    // Scale-to-fit geometry (novnc scaleViewport). Recomputed whenever the
    // picture or container changes — [version] is the redraw trigger.
    val scale = if (bw > 0 && bh > 0 && containerWidth > 0 && containerHeight > 0) {
        min(containerWidth.toFloat() / bw, containerHeight.toFloat() / bh)
    } else 0f
    val left = (containerWidth - bw * scale) / 2f
    val top = (containerHeight - bh * scale) / 2f

    Canvas(
        modifier
            .onSizeChanged { size -> containerWidth = size.width; containerHeight = size.height }
            .pointerInput(scale, left, top) {
                awaitPointerEventScope {
                    val tracker = PointerTracker()
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull() ?: continue
                        if (scale <= 0f || bw == 0 || bh == 0) continue
                        val dx = (((change.position.x - left) / scale).toInt()).coerceIn(0, bw - 1)
                        val dy = (((change.position.y - top) / scale).toInt()).coerceIn(0, bh - 1)
                        val touch = change.type == PointerType.Touch
                        val buttons = domButtonMask(
                            primary = event.buttons.isPressed(0),
                            secondary = event.buttons.isPressed(1),
                            tertiary = event.buttons.isPressed(2),
                            back = event.buttons.isPressed(3),
                            forward = event.buttons.isPressed(4),
                            pressed = change.pressed,
                            touch = touch,
                        )
                        // NativeDesktop.svelte forwards event.buttons for
                        // frames; DesktopViewModel converts that DOM mask to
                        // RFB's different bit order for the VNC transport.
                        tracker.accept(
                            PointerSample(dx, dy, change.pressed, buttons, touch),
                        ).forEach { pointer -> onPointer(pointer.x, pointer.y, pointer.buttons) }
                    }
                }
            },
    ) {
        val v = version // redraw dependency
        val bitmap = canvas.currentBitmap ?: return@Canvas
        if (scale <= 0f) return@Canvas
        translate(left, top) {
            scale(scale) {
                drawImage(bitmap.asImageBitmap())
            }
        }
    }
}

/** Semi-transparent status/error overlay with Retry (Desktop.svelte:212-222). */
@Composable
private fun DesktopOverlay(error: String?, status: String?, onRetry: () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.9f)),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                error ?: status.orEmpty(),
                color = if (error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            if (error != null) {
                Button(onClick = onRetry) { Text("Retry") }
            }
        }
    }
}

/** VNCAuth password (novnc sendCredentials). */
@Composable
private fun PasswordDialog(onSubmit: (String) -> Unit) {
    var password by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { onSubmit("") },
        title = { Text("Desktop password") },
        text = {
            OutlinedTextField(
                value = password,
                onValueChange = { password = it },
                label = { Text("Password") },
                singleLine = true,
            )
        },
        confirmButton = {
            TextButton(onClick = { onSubmit(password) }) { Text("Connect") }
        },
        dismissButton = {
            TextButton(onClick = { onSubmit("") }) { Text("Cancel") }
        },
    )
}