package dev.beacon.feature.terminal

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.min

/**
 * B17 · the machine browser surface (ChromeBrowser.svelte parity): a URL bar
 * with history controls, the live Chrome picture (frames or VNC transport)
 * with touch→mouse input, and the VNCAuth password dialog.
 *
 * The picture is drawn scaled-to-fit; touch coordinates map back through the
 * same scale. The viewport command rides the container size in dp (CSS px —
 * the web's `bounds.width`, ChromeBrowser.svelte:124-125).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BrowserScreen(
    vm: BrowserViewModel,
    machineId: String,
    onBack: () -> Unit,
    /** Hosted-in-tab header chrome; null = the default back bar. */
    header: (@Composable () -> Unit)? = null,
) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val canvasFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val density = LocalDensity.current
    var urlInput by remember { mutableStateOf("") }
    LaunchedEffect(machineId) { vm.bind(machineId) }
    LaunchedEffect(Unit) { runCatching { canvasFocus.requestFocus() } }
    // Sync the address bar with the page URL unless the user is editing it
    // (Browser.svelte:431 `document.activeElement !== addressInput`).
    LaunchedEffect(ui.url) { if (urlInput != ui.url) urlInput = ui.url }

    Scaffold(
        topBar = {
            header?.invoke() ?: TopAppBar(
                title = {
                    Text(
                        ui.title.ifBlank { "Browser" },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
                actions = {
                    IconButton(onClick = {
                        runCatching { canvasFocus.requestFocus() }
                        keyboard?.show()
                    }) {
                        Icon(Icons.Filled.Keyboard, "Keyboard")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize(),
        ) {
            // URL bar row (Browser.svelte:292-337): history back/forward,
            // reload, address field.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
            ) {
                IconButton(
                    onClick = vm::goBack,
                    enabled = ui.canGoBack,
                    modifier = Modifier.size(32.dp),
                ) { Icon(Icons.Filled.ChevronLeft, "Back", modifier = Modifier.size(18.dp)) }
                IconButton(
                    onClick = vm::goForward,
                    enabled = ui.canGoForward,
                    modifier = Modifier.size(32.dp),
                ) { Icon(Icons.Filled.ChevronRight, "Forward", modifier = Modifier.size(18.dp)) }
                IconButton(onClick = vm::reload, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Filled.Refresh, "Reload", modifier = Modifier.size(18.dp))
                }
                OutlinedTextField(
                    value = urlInput,
                    onValueChange = { urlInput = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("https://example.com", maxLines = 1) },
                    singleLine = true,
                    textStyle = TextStyle(fontSize = MaterialTheme.typography.bodyMedium.fontSize),
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        imeAction = ImeAction.Go,
                        keyboardType = KeyboardType.Uri,
                    ),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                        onGo = {
                            vm.navigate(urlInput)
                            keyboard?.hide()
                            runCatching { canvasFocus.requestFocus() }
                        },
                    ),
                )
            }
            // Error / status line (Browser.svelte:409-415).
            if (ui.error != null) {
                Text(
                    ui.error.orEmpty(),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                )
            } else if (ui.status != null) {
                Text(
                    ui.status.orEmpty(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                )
            }
            // The picture + touch→mouse input.
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .focusRequester(canvasFocus)
                    .focusable()
                    .onPreviewKeyEvent { event -> handleKey(vm, event) },
            ) {
                BrowserCanvasView(
                    canvas = vm.canvas,
                    onPointerEvent = vm::sendMouse,
                    onSize = { wPx, hPx ->
                        // dp = CSS px (the web's viewport units).
                        val wDp = with(density) { wPx.toDp() }.value.toInt()
                        val hDp = with(density) { hPx.toDp() }.value.toInt()
                        vm.setViewport(wDp, hDp)
                    },
                    modifier = Modifier.fillMaxSize(),
                )
                if (ui.phase == BrowserViewModel.Phase.Loading ||
                    ui.phase == BrowserViewModel.Phase.Connecting
                ) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.9f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "Type a URL above to start browsing.",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        }
    }

    if (ui.credentialsRequired) {
        PasswordDialog(onSubmit = vm::resumeAuthentication)
    }
}

/** Hardware + soft keyboard → chrome key events. Returns true when the key
 *  was consumed. */
private fun handleKey(vm: BrowserViewModel, event: KeyEvent): Boolean {
    val native = event.nativeKeyEvent
    if (native.action != android.view.KeyEvent.ACTION_DOWN &&
        native.action != android.view.KeyEvent.ACTION_UP
    ) return false
    val down = native.action == android.view.KeyEvent.ACTION_DOWN
    val modifiers = modifiersOf(native.metaState)
    val key = DesktopKeys.map(native.keyCode)
    if (key != null) {
        vm.sendKey(
            BrowserViewModel.KeyInput(
                domCode = key.domCode,
                keysym = key.keysym,
                unicodeChar = native.unicodeChar,
                windowsVK = native.keyCode,
                modifiers = modifiers,
                down = down,
            ),
        )
        return true
    }
    // Soft-keyboard fallback: the IME may deliver a character without a
    // mappable keyCode.
    if (native.unicodeChar != 0) {
        val c = native.unicodeChar.toChar()
        vm.sendKey(
            BrowserViewModel.KeyInput(
                domCode = DesktopKeys.domCodeForChar(c),
                keysym = 0,
                unicodeChar = native.unicodeChar,
                windowsVK = native.keyCode,
                modifiers = modifiers,
                down = down,
            ),
        )
        return true
    }
    return false
}

/** DOM modifier bitmask (ChromeBrowser.svelte:138-139): 1 alt, 2 ctrl,
 *  4 meta, 8 shift. */
private fun modifiersOf(metaState: Int): Int =
    (if (metaState and android.view.KeyEvent.META_ALT_ON != 0) 1 else 0) or
        (if (metaState and android.view.KeyEvent.META_CTRL_ON != 0) 2 else 0) or
        (if (metaState and android.view.KeyEvent.META_META_ON != 0) 4 else 0) or
        (if (metaState and android.view.KeyEvent.META_SHIFT_ON != 0) 8 else 0)

/** The scaled browser picture + touch→mouse input. Press/release transitions
 *  become DOM mouse events (mousePressed / mouseReleased). */
@Composable
private fun BrowserCanvasView(
    canvas: DesktopCanvas,
    onPointerEvent: (String, Int, Int) -> Unit,
    onSize: (Int, Int) -> Unit,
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
            .onSizeChanged { size ->
                containerWidth = size.width
                containerHeight = size.height
                onSize(size.width, size.height)
            }
            .pointerInput(scale, left, top) {
                awaitPointerEventScope {
                    var wasPressed = false
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.first()
                        if (scale <= 0f || bw == 0 || bh == 0) continue
                        val dx = (((change.position.x - left) / scale).toInt()).coerceIn(0, bw - 1)
                        val dy = (((change.position.y - top) / scale).toInt()).coerceIn(0, bh - 1)
                        // Touch = left button; press/release transitions become
                        // DOM mouse events (ChromeBrowser.svelte:323-326).
                        if (change.pressed && !wasPressed) onPointerEvent("mousePressed", dx, dy)
                        else if (!change.pressed && wasPressed) onPointerEvent("mouseReleased", dx, dy)
                        wasPressed = change.pressed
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

/** VNCAuth password (novnc sendCredentials). */
@Composable
private fun PasswordDialog(onSubmit: (String) -> Unit) {
    var password by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = { onSubmit("") },
        title = { Text("Browser password") },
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