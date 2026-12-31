package dev.beacon.feature.chat

import android.annotation.SuppressLint
import android.content.Context
import android.os.Message
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.beacon.core.render.CardDocument
import dev.beacon.core.render.ChatPart
import dev.beacon.core.render.SandboxLevel
import dev.beacon.core.render.policy.EmbedPolicy
import dev.beacon.core.render.policy.NavigationDecision
import dev.beacon.ui.theme.LocalBeaconDark
import okhttp3.OkHttpClient
import timber.log.Timber

/**
 * The sandboxed inline WebView pane for [ChatPart.HtmlCard]  —
 * the mobile port of the web's Artifacts/FullHeightIframe pair (M2-2):
 *
 * - one WebView per card; the document is built by [CardDocument.build]
 *   (card's own HTML + beacon bootstrap; vendored mermaid/KaTeX/chart.js from
 *   assets for the Beacon-built/Beacon-detected cases — no CDN there);
 * - base = the vendor asset root so subresources flow through the app's OkHttp
 *   client — whose AuthInterceptor attaches Authorization for the instance
 *   origin ONLY (§11: the WebView shares the rule);
 * - [SandboxLevel] → WebView settings (§7.2: UI = JS+styles; MEDIA/TRUSTED
 *   = server-provenanced embeds also get DOM storage);
 * - bridge = full (height/copy/link) only for Beacon-built docs; model or
 *   server documents get the HEIGHT-ONLY bridge (shim) — no clipboard/link
 *   surface for arbitrary HTML;
 * - links: main-frame user navigations open external unless instance-origin;
 *   popups (window.open/target=_blank) route through [onCreateWindow] policy —
 *   external via the OS chooser, instance targets load back in the card;
 * - height = the shim's reports (MutationObserver + load/resize); dark mode =
 *   the app scheme injected as a body class for Beacon-built docs, with
 *   algorithmic darkening allowed for foreign docs;
 * - "Expand" affordance at the height cap → bottom-sheet full view.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HtmlCardPane(
    card: ChatPart.HtmlCard,
    client: OkHttpClient,
    instanceUrl: String?,
    iframeCsp: String? = null,
    /** Card chip → composer prefill (input:prompt:submit; prefill only). */
    onPrompt: (String) -> Unit = {},
    /**
     * v4 FoldAware §2.4: when set (book ≥840dp), the ⤢ affordance DOCKS the
     * card into the companion pane instead of the fullscreen bottom sheet.
     */
    onDock: (() -> Unit)? = null,
    /** v4 §2.3b: docked in the companion pane → fill the pane height, not the 60% cap. */
    fillHeight: Boolean = false,
    /** Phone-scale cap, per-surface opt-in: a surface that opts in renders
     *  cards at a phone layout viewport (412dp, centered). Only the DOCKED
     *  (companion pane) surface opts in — inline cards fill the chat width
     *  (a capped inline card reads too small), and the Expand sheet stays
     *  full width: it is the big view. */
    phoneWidthCap: Boolean = false,
    /** Docked-pane shrink-to-fit: content wider than the pane is scaled down
     *  (CSS zoom on the root, floor 0.4) instead of overflowing horizontally —
     *  the pane's width becomes the layout width, not a scroll suggestion. */
    shrinkToFit: Boolean = false,
    /** Structured MCP app host bridge; ordinary HTML cards leave this null. */
    mcpBridge: McpAppBridge? = null,
) {
    val dark = LocalBeaconDark.current
    var heightDp by remember(card.id) { mutableStateOf(card.minHeightDp.dp) }
    var expanded by remember(card.id) { mutableStateOf(false) }
    // §11.3b: the document overflows horizontally → edge-fade + hint row.
    var wide by remember(card.id) { mutableStateOf(false) }
    // Streaming repaints grow the html; rebuilding per delta keeps previews
    // honest (§7.1). The document remembers on the WHOLE card value.
    // Visualization cards inline the vendored Chart.js TEXT (the web fetches
    // /visualizations/chart.umd.min.js — frame.ts getVisualizationVendor — and
    // injects the source; a file: subresource script needs no CSP exception
    // because Beacon's docs carry no meta CSP: the pane IS the policy).
    val needsChartJs = card.kind == dev.beacon.core.render.CardKind.Visualization &&
        "chartjs" in card.libraries
    val paneContext = LocalContext.current
    val chartJsSource = if (needsChartJs) {
        remember(card.id) {
            runCatching {
                paneContext.assets.open("vendor/chartjs/4.6.1/chart.umd.min.js")
                    .bufferedReader().use { it.readText() }
            }.getOrNull()
        }
    } else {
        null
    }
    val document = remember(card, instanceUrl, iframeCsp, dark, chartJsSource) {
        CardDocument.build(card, instanceUrl, iframeCsp, dark, chartJsSource)
    }

    if (document != null) {
        // The centering wrapper is inert when uncapped (fillMaxWidth + top).
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        // Hoisted OUT of the draw lambda (MaterialTheme is @Composable).
        val fadeColor = MaterialTheme.colorScheme.surface
        Column(
            Modifier.then(
                if (phoneWidthCap) Modifier.widthIn(max = 412.dp) else Modifier,
            ),
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .then(if (fillHeight) Modifier.fillMaxHeight() else Modifier.height(heightDp.coerceAtLeast(card.minHeightDp.dp)))
                    // Web parity: the card sits as a rounded block in the flow
                    // (FullHeightIframe's rounded-2xl) — the clip shows the app
                    // background at the corners, no hard rectangle seam.
                    .clip(androidx.compose.foundation.shape.RoundedCornerShape(16.dp))
                    // Oversize edge-fade mask (mockup 02/12: the ↔ scroll fades
                    // at both edges instead of a hard clip).
                    .then(
                        if (wide) {
                            Modifier.drawWithContent {
                                drawContent()
                                val w = size.width
                                val fade = 20.dp.toPx()
                                val gradL = androidx.compose.ui.graphics.Brush.horizontalGradient(
                                    listOf(fadeColor.copy(alpha = 0.9f), fadeColor.copy(alpha = 0f)),
                                    0f,
                                    fade,
                                )
                                val gradR = androidx.compose.ui.graphics.Brush.horizontalGradient(
                                    listOf(fadeColor.copy(alpha = 0f), fadeColor.copy(alpha = 0.9f)),
                                    w - fade,
                                    w,
                                )
                                drawRect(gradL)
                                drawRect(gradR)
                            }
                        } else Modifier,
                    ),
            ) {
                // While the Expand sheet is open the inline pane sleeps: two
                // live WebViews rendering the same document doubled the work
                // and made card interactions feel dead (0.3.2 report).
                if (expanded) {
                    Box(Modifier.fillMaxWidth())
                } else {
                    CardWebView(
                        document = document,
                        client = client,
                        instanceUrl = instanceUrl,
                        sandboxLevel = card.sandboxLevel,
                        onHeight = { px ->
                            // The measure/bridge report CSS pixels; the WebView's
                            // CSS scale (devicePixelRatio) equals the app density,
                            // so a CSS px height IS the dp height — Float.toDp()
                            // would divide a second time (the 2026-11-05 clip:
                            // 1111css content → 456dp box, one viewport tall).
                            heightDp = px.dp.coerceIn(card.minHeightDp.dp, ExpandedCap)
                        },
                        onWide = { w -> wide = w == 1 },
                        // The prompt channel is for server-provenanced tool cards
                        // only (Embed) — never raw model HTML (ADR-0013).
                        onPrompt = if (card.kind == dev.beacon.core.render.CardKind.Embed ||
                            card.kind == dev.beacon.core.render.CardKind.Visualization
                        ) onPrompt else null,
                        shrinkToFit = shrinkToFit,
                        mcpBridge = mcpBridge,
                    )
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (wide) {
                    Text(
                        "↔ oversize: scrolls, never shrinks",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(Modifier.weight(1f))
                // §2.4 triggers: ⤢ on a tool card / inline synthetic docks into the
                // companion pane (book ≥840dp) instead of the fullscreen sheet.
                if (onDock != null) {
                    TextButton(onClick = { onDock() }) { Text("⤢ Dock") }
                } else if (heightDp >= ExpandedCap) {
                    TextButton(onClick = { expanded = true }) { Text("Expand ⤢") }
                }
            }
        }
        } // 412dp cap column

        if (expanded && onDock == null) {
            ModalBottomSheet(onDismissRequest = { expanded = false }) {
                // The sheet WebView reports its content height; the box grows
                // to it (up to 85% of the pane) and the document scrolls
                // INSIDE the box when taller (the touch policy in
                // [BeaconCardWebView]) — a fixed 640dp box + the old
                // always-pass gesture rule made the card's tail unreachable
                // (0.3.2 report).
                androidx.compose.foundation.layout.BoxWithConstraints(
                    Modifier.fillMaxWidth(),
                ) {
                    val sheetCap = maxHeight * 0.85f
                    var sheetHeight by remember(card.id) {
                        mutableStateOf(minOf(640.dp, sheetCap))
                    }
                    Box(Modifier.fillMaxWidth().height(sheetHeight)) {
                        CardWebView(
                            document = document,
                            client = client,
                            instanceUrl = instanceUrl,
                            sandboxLevel = card.sandboxLevel,
                            onHeight = { px -> sheetHeight = px.dp.coerceAtMost(sheetCap) },
                            onWide = { },
                            onPrompt = null,
                            mcpBridge = mcpBridge,
                        )
                    }
                }
            }
        }
    } else {
        HtmlCardPlaceholder(card)
    }
}

private val ExpandedCap = 4000.dp

/**
 * Pure decision for the card's VERTICAL touch branch: can the document still
 * follow the finger (the pane consumes), or has it hit the drag direction's
 * scroll edge (the gesture hands off to the chat list)? A finger moving DOWN
 * reveals EARLIER doc content (needs up-capacity); moving UP reveals LATER
 * content (needs down-capacity). A sub-pixel wiggle has no direction yet and
 * keeps consuming. THE 0.3.2 "can't scroll down to see more" report: the old
 * check demanded BOTH edges dead, so a document at its bottom kept eating
 * upward drags and the page never advanced past the card.
 */
internal fun cardScrollFollows(fingerDy: Float, canScrollUp: Boolean, canScrollDown: Boolean): Boolean =
    when {
        fingerDy > 0.5f -> canScrollUp
        fingerDy < -0.5f -> canScrollDown
        else -> true
    }

/**
 * The seamlessness rule (the web's iframe in the page), with the 0.3.2 fix:
 * a locked axis is claimed ONCE per gesture and the claim is only taken when
 * THIS pane actually consumes the gesture.
 *
 * - HORIZONTAL (oversize tables/maps/galleries): the pane consumes and takes
 *   the touch-disallow claim — the drawer can never open off a sideways card
 *   scroll, and no per-move axis flip-flop stutters the drag.
 * - VERTICAL: if the DOCUMENT can scroll (clamped box: the 4000dp cap or the
 *   Expand sheet — the "can't see the whole card" report), the pane consumes
 *   and the document scrolls natively (fling included) until its EDGE, then
 *   the next drag hands off to the chat list; a document that fits its box
 *   hands the drag straight to the chat list (the page-scroll seam).
 */
class BeaconCardWebView(context: Context) : WebView(context) {
    init {
        // §11/§7.2 seamlessness: the pre-paint surface = the app background, so
        // a chat switch never flashes the WebView's default white first paint.
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
    }

    private companion object {
        private const val AXIS_NONE = 0
        private const val AXIS_VERTICAL = 1
        private const val AXIS_HORIZONTAL = 2
        private const val AXIS_PASS_VERTICAL = 3
    }

    private var downX = 0f
    private var downY = 0f
    /** Per-move y sample for the direction-aware edge handoff. */
    private var lastFingerY = 0f
    private var axis = AXIS_NONE
    private val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop
    private var pinchStartSpan = 0f
    private var pinchStartZoom = settings.textZoom
    /** True after a pinch while one finger is still down: swallow its tail. */
    private var pinchTail = false

    /** Belt-and-braces: a card removed from the tree (or its WebView
     *  destroyed) mid-claim must not leave the disallow-intercept flag set on
     *  the ancestors — that is the app-wide dead-drawer symptom. */
    private fun releaseAllClaims() {
        var p = parent
        while (p != null) {
            p.requestDisallowInterceptTouchEvent(false)
            p = p.parent
        }
        pinchStartSpan = 0f
        pinchTail = false
        axis = AXIS_NONE
    }

    override fun onDetachedFromWindow() {
        releaseAllClaims()
        super.onDetachedFromWindow()
    }

    private fun spanOf(event: android.view.MotionEvent): Float {
        if (event.pointerCount < 2) return 0f
        val dx = event.getX(0) - event.getX(1)
        val dy = event.getY(0) - event.getY(1)
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        // PINCH = the card's zoom: two-plus pointers scale the DOCUMENT TEXT
        // (settings.textZoom, 50..250%) — reflowing, nothing is ever cropped.
        // The stream is fully consumed while pinching: no page pan, no chat
        // scroll, no drawer. Single-finger paths are untouched.
        if (event.pointerCount >= 2) {
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_POINTER_DOWN,
                android.view.MotionEvent.ACTION_DOWN,
                -> {
                    pinchStartSpan = spanOf(event)
                    pinchStartZoom = settings.textZoom
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (pinchStartSpan > 0f) {
                        val zoom = (pinchStartZoom * (spanOf(event) / pinchStartSpan)).toInt().coerceIn(50, 250)
                        if (zoom != settings.textZoom) settings.textZoom = zoom
                    }
                }
                else -> Unit
            }
            when (event.actionMasked) {
                // A finger lifted: if fewer than two remain the pinch is over —
                // swallow the leftover finger's tail (a stray swipe after the
                // pinch must not pan the chat) and RESTORE interception.
                android.view.MotionEvent.ACTION_POINTER_UP -> {
                    pinchStartSpan = 0f
                    pinchTail = true
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
                // THE dead-drawer bug (0.3.1 report: the sidebar never opened
                // again after closing an artifact): a gesture that ends in
                // CANCEL with two pointers down NEVER released the disallow-
                // intercept claim — the flag sits on every ancestor ViewGroup
                // up the chain, killing interception app-wide. Terminals
                // ALWAYS release, unconditionally.
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    pinchStartSpan = 0f
                    pinchTail = false
                    axis = AXIS_NONE
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
                else -> Unit
            }
            return true
        }
        if (pinchTail) {
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    pinchTail = false
                    axis = AXIS_NONE
                    downX = event.x
                    downY = event.y
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
                else -> Unit
            }
            return true
        }
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                lastFingerY = event.y
                axis = AXIS_NONE
                // let inner content (buttons, links) claim the stream first
                return super.onTouchEvent(event)
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                if (axis == AXIS_NONE) {
                    val dx = kotlin.math.abs(event.x - downX)
                    val dy = kotlin.math.abs(event.y - downY)
                    // Below the slop the stream stays untouched (taps/links).
                    if (dx <= slop && dy <= slop) {
                        return super.onTouchEvent(event)
                    }
                    // The first crossing LOCKS the axis for the whole gesture —
                    // no per-move flip-flop (the stutter) and no mid-drag handoff.
                    axis = if (dy > dx) AXIS_VERTICAL else AXIS_HORIZONTAL
                    if (axis == AXIS_VERTICAL) {
                        // DIRECTIONAL lock: the document has to be able to move
                        // in the drag's direction (finger down = reveal earlier
                        // doc content = scroll up). The drag is past the slop,
                        // so the direction is known; a doc that fits its box,
                        // or that sits exactly at that scroll edge, passes the
                        // gesture straight to the chat list.
                        val canFollow = cardScrollFollows(
                            event.y - downY,
                            canScrollUp = canScrollVertically(-1),
                            canScrollDown = canScrollVertically(1),
                        )
                        if (!canFollow) axis = AXIS_PASS_VERTICAL
                    }
                    if (axis == AXIS_HORIZONTAL || axis == AXIS_VERTICAL) {
                        // Only CONSUMED gestures take the claim (a claimed-but-
                        // declined gesture freezes the whole page). The request
                        // crosses the Compose interop and cancels in-progress
                        // Compose gestures — the sidebar's left-edge swipe can
                        // never open off a card drag.
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                return when (axis) {
                    AXIS_PASS_VERTICAL -> false // locked page-vertical -> the chat list
                    AXIS_VERTICAL -> {
                        val moveDy = event.y - lastFingerY
                        lastFingerY = event.y
                        val canFollow = cardScrollFollows(
                            moveDy,
                            canScrollUp = canScrollVertically(-1),
                            canScrollDown = canScrollVertically(1),
                        )
                        if (canFollow) {
                            super.onTouchEvent(event)
                        } else {
                            // The document has nothing in the drag's direction:
                            // hand the REST of the gesture to the chat list
                            // (release the claim first - a claimed-and-declined
                            // drag freezes the page).
                            parent?.requestDisallowInterceptTouchEvent(false)
                            axis = AXIS_PASS_VERTICAL
                            false
                        }
                    }
                    else -> super.onTouchEvent(event)
                }
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                axis = AXIS_NONE
                // Release the claim so the next gesture (drawer swipe, chat
                // scroll) works normally again.
                parent?.requestDisallowInterceptTouchEvent(false)
                return super.onTouchEvent(event)
            }
            else -> return super.onTouchEvent(event)
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun CardWebView(
    document: CardDocument.Document,
    client: OkHttpClient,
    instanceUrl: String?,
    sandboxLevel: SandboxLevel,
    onHeight: (Float) -> Unit,
    onWide: (Int) -> Unit = {},
    onPrompt: ((String) -> Unit)? = null,
    shrinkToFit: Boolean = false,
    mcpBridge: McpAppBridge? = null,
) {
    // Display-density key: a WebView bakes the density of the display it was
    // created on (its scale never hot-swaps) — an unfold from cover to the
    // inner display would keep the baked, WRONG scale and blow the card up.
    // Keying the whole pane body on the density rebuilds the WebView (and its
    // bridge + rendered key) whenever the metrics change.
    key(LocalDensity.current.density) {
        CardWebViewImpl(
            document = document,
            client = client,
            instanceUrl = instanceUrl,
            sandboxLevel = sandboxLevel,
            onHeight = onHeight,
            onWide = onWide,
            onPrompt = onPrompt,
            shrinkToFit = shrinkToFit,
            mcpBridge = mcpBridge,
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun CardWebViewImpl(
    document: CardDocument.Document,
    client: OkHttpClient,
    instanceUrl: String?,
    sandboxLevel: SandboxLevel,
    onHeight: (Float) -> Unit,
    onWide: (Int) -> Unit,
    onPrompt: ((String) -> Unit)?,
    shrinkToFit: Boolean = false,
    mcpBridge: McpAppBridge? = null,
) {
    val context = LocalContext.current
    val webView = remember {
        BeaconCardWebView(context).apply {
            settings.javaScriptEnabled = true
            // §7.2 levels: UI = JS + styles; MEDIA/TRUSTED (server-provenanced
            // embeds) also get DOM storage (app code that keeps state).
            settings.domStorageEnabled = sandboxLevel != SandboxLevel.UI
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.setAllowFileAccessFromFileURLs(false)
            settings.setAllowUniversalAccessFromFileURLs(false)
            settings.mediaPlaybackRequiresUserGesture = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            // Force Dark OFF: the card carries its OWN theme (the seed +
            // baked data-theme). System-dark + light app made the WebView's
            // algorithmic darkening INVERT light content at paint — DOM
            // computed light, raster dark (the 2026-11-05 mismatch).
            settings.isAlgorithmicDarkeningAllowed = false
            // Popups reach PopupChromeClient (policy-gated: external for user
            // gestures, instance-origin reloads in-frame, else dead).
            settings.setSupportMultipleWindows(true)
            settings.javaScriptCanOpenWindowsAutomatically = true
            // Web parity: the card = a full-height rectangle in the flow; the
            // CHAT list scrolls, the card doesn't (vertical bar off; the
            // subclass hands vertical drags to the Compose scroll).
            isVerticalScrollBarEnabled = false
            // NO LAYER_TYPE_HARDWARE here: WebView is already hardware-composited
            // and an extra view HardwareLayer can freeze its surface against
            // attribute-driven restyles (the 2026-11-05 dark-raster stale frame).
        }
    }
    // Debug builds only: inspectable card WebViews (chrome://inspect).
    if (dev.beacon.BuildConfig.DEBUG) {
        runCatching { WebView.setWebContentsDebuggingEnabled(true) }
    }

    DisposableEffect(document.fullBridge, sandboxLevel, mcpBridge) {
        val hostSink: (String) -> Unit = { raw ->
            webView.post {
                runCatching {
                    // JsonPrimitive(String).toString() is a safely quoted JS string
                    // literal; the resource HTML is never interpolated here.
                    val quoted = kotlinx.serialization.json.JsonPrimitive(raw).toString()
                    webView.evaluateJavascript(
                        "window.__beaconMcpHostReceive&&window.__beaconMcpHostReceive($quoted)",
                    ) {}
                }
            }
        }
        val heightSink = onHeight
        mcpBridge?.hostMessageSink = hostSink
        mcpBridge?.heightSink = heightSink
        // §7.2: ONE bridge NAME, methods by document class — full (height/copy/
        // link) for Beacon-built docs; height-only for model/server documents.
        // Named public classes: the JS bridge requires public methods.
        if (mcpBridge != null) {
            webView.addJavascriptInterface(mcpBridge, "BeaconMcpApp")
        }
        webView.addJavascriptInterface(
            if (document.fullBridge) {
                FullCardBridge(
                    onHeight = onHeight,
                    onCopy = { text ->
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("beacon", text))
                    },
                    onLink = { url -> mainViewNavigation(url, webView, instanceUrl, context) },
                    onWide = onWide,
                    onPrompt = onPrompt,
                )
            } else {
                HeightOnlyBridge(onHeight = onHeight, onWide = onWide, onPrompt = onPrompt)
            },
            "Beacon",
        )
        webView.webChromeClient = PopupChromeClient(instanceUrl) { url ->
            mainViewNavigation(url, webView, instanceUrl, context)
        }
        webView.webViewClient = EmbedWebViewClient(client, instanceUrl, onHeight, onWide, shrinkToFit)
        onDispose {
            // Bridge lifetime belongs to McpAppCard, outside the density key.
            // A density change may replace this WebView without closing the app.
            // The close-crash fix (0.3.2 report): destroy() on a WebView still
            // attached to a window (mid sheet-exit animation / interop declaim)
            // crashes in WebViewChromium on the next frame. Detach FIRST, then
            // tear down; every call guarded — a destroyed-WebView callback race
            // must never take the app down. MCP apps get a short grace period
            // for their ui/resource-teardown acknowledgement.
            val destroy = {
                runCatching {
                    var claimParent: android.view.ViewParent? = webView.parent
                    while (claimParent != null) {
                        claimParent.requestDisallowInterceptTouchEvent(false)
                        claimParent = claimParent.parent
                    }
                    (webView.parent as? android.view.ViewGroup)?.removeView(webView)
                    webView.webChromeClient = android.webkit.WebChromeClient()
                    webView.webViewClient = android.webkit.WebViewClient()
                    webView.stopLoading()
                    webView.destroy()
                    // Identity checks prevent an old density-keyed WebView from
                    // clearing the replacement WebView's sinks.
                    if (mcpBridge?.hostMessageSink === hostSink) mcpBridge.hostMessageSink = null
                    if (mcpBridge?.heightSink === heightSink) mcpBridge.heightSink = null
                }
                Unit
            }
            if (mcpBridge != null) {
                if (!webView.postDelayed({ destroy() }, 1100L)) destroy()
            } else {
                destroy()
            }
        }
    }

    // Height events (and plain recompositions) must NOT reload the page —
    // the shim would re-report after every reload, looping forever.
    var renderedKey by remember { mutableStateOf<Any?>(null) }
    AndroidView(
        factory = { webView },
        modifier = Modifier.fillMaxWidth(),
        update = { view ->
            val key: Any = document.url ?: document.html
            if (renderedKey != key) {
                renderedKey = key
                val url = document.url
                if (url != null) {
                    view.loadUrl(url)
                } else {
                    view.loadDataWithBaseURL(document.baseUrl, document.html, "text/html", "utf-8", null)
                }
            }
        },
    )
}

/** Named public classes so the JS bridge sees visible `@JavascriptInterface` methods. */
class HeightOnlyBridge(
    private val onHeight: (Float) -> Unit,
    private val onWide: ((Int) -> Unit)? = null,
    private val onPrompt: ((String) -> Unit)? = null,
) {
    @JavascriptInterface
    fun height(px: Float) {
        onHeight(px)
    }

    /** §11.3b: 1 when the document overflows horizontally (oversize scroll). */
    @JavascriptInterface
    fun wide(w: Int) {
        onWide?.invoke(w)
    }

    /** input:prompt:submit from a tool card → composer PREFILL (never sends). */
    @JavascriptInterface
    fun prompt(text: String) {
        onPrompt?.invoke(text)
    }
}

class FullCardBridge(
    private val onHeight: (Float) -> Unit,
    private val onCopy: (String) -> Unit,
    private val onLink: (String) -> Unit,
    private val onWide: ((Int) -> Unit)? = null,
    private val onPrompt: ((String) -> Unit)? = null,
) {
    @JavascriptInterface
    fun height(px: Float) {
        onHeight(px)
    }

    @JavascriptInterface
    fun copy(text: String) {
        onCopy(text)
    }

    @JavascriptInterface
    fun link(rawUrl: String) {
        onLink(rawUrl)
    }

    @JavascriptInterface
    fun wide(w: Int) {
        onWide?.invoke(w)
    }

    @JavascriptInterface
    fun prompt(text: String) {
        onPrompt?.invoke(text)
    }
}

/** The single §11 origin rule for card navigations (client + bridge + popups). */
private fun openByPolicy(
    rawUrl: String,
    instanceUrl: String?,
    context: Context,
    mainFrameNavigation: ((String) -> Unit)?,
) {
    when (EmbedPolicy.navigationDecision(rawUrl, isUserGesture = true, isPopup = mainFrameNavigation != null, instanceUrl = instanceUrl)) {
        NavigationDecision.OpenExternal -> runCatching {
            context.startActivity(
                android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(rawUrl)),
            )
        }
        NavigationDecision.LoadInFrame -> mainFrameNavigation?.invoke(rawUrl)
        NavigationDecision.Block -> Unit
    }
}

private fun mainViewNavigation(url: String, webView: WebView, instanceUrl: String?, context: Context) {
    openByPolicy(url, instanceUrl, context, mainFrameNavigation = { target -> webView.loadUrl(target) })
}

/**
 * `window.open`/`target=_blank` from a card (web: allow-popups → external).
 * A throwaway WebView receives the popup URL; its first navigation decides
 * external-open vs instance-reload, then the throwaway dies. Automatic
 * (gesture-less) popups never leave the card — the §7.2 rule is explicitly
 * for user-activated popups.
 */
private class PopupChromeClient(
    private val instanceUrl: String?,
    private val decide: (String) -> Unit,
) : WebChromeClient() {
    override fun onCreateWindow(
        view: WebView,
        isDialog: Boolean,
        isUserGesture: Boolean,
        resultMsg: Message,
    ): Boolean = runCatching {
        val popup = WebView(view.context)
        popup.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(p: WebView, request: WebResourceRequest): Boolean {
                if (isUserGesture) {
                    decide(request.url.toString())
                }
                return true // popups are never adopted into the pane
            }
        }
        (resultMsg.obj as WebView.WebViewTransport).setWebView(popup)
        resultMsg.sendToTarget()
        view.postDelayed({ popup.destroy() }, 1500)
        true
    }.getOrDefault(false)
}

/** Subresource serving through the ONE app client (auth = same-origin only). */
private class EmbedWebViewClient(
    private val client: OkHttpClient,
    private val instanceUrl: String?,
    /** Kotlin-side height measurement (the shim's CSP-proof fallback). */
    private val onMeasuredHeight: ((Float) -> Unit)? = null,
    /** CSP-proof fallback for the shim's Beacon.wide report (oversize scroll). */
    private val onMeasuredWide: ((Int) -> Unit)? = null,
    /** Scale shrunken content: zoom the root down when the document overflows
     *  its width so it fits the pane instead of scrolling (docked pane). */
    private val shrinkToFit: Boolean = false,
) : WebViewClient() {
    private val measureJs =
        "(function(){var d=document.scrollingElement||document.documentElement;" +
            "var b=document.body;" +
            "var h=Math.max(d?d.scrollHeight:0, b?b.scrollHeight:0);" +
            "var r=b?b.firstElementChild:null;" +
            "if(r){h=Math.max(h, r.scrollHeight, Math.ceil(r.getBoundingClientRect().height));}" +
            "return h;})()"
    private val wideJs =
        "(function(){var d=document.documentElement;return (d && d.scrollWidth > d.clientWidth) ? 1 : 0;})()"
    /**
     * Shrink-to-fit pass (docked pane): when the document overflows its width,
     * scale the root down (CSS zoom) by the overflow ratio — the host-side
     * evaluateJavascript runs regardless of the document's CSP, so nonce-CSP'd
     * cards get the same fit rule. Converges over the measure rounds (each pass
     * multiplies by clientWidth/scrollWidth, re-read after the previous pass
     * reflowed); the 0.4 floor gives up on absurdly wide content and leaves it
     * to the oversize-scroll fallback (fade + hint row).
     */
    private val fitJs =
        "(function(){try{var de=document.documentElement;" +
            "var cw=de.clientWidth,sw=de.scrollWidth;" +
            "if(sw>cw+1){var cur=parseFloat(de.style.zoom)||1;" +
            "de.style.zoom=Math.max(0.4,cur*(cw/sw));}}catch(e){}return 0;})()"

    // Stability loop state: nonce-CSP'd cards (Frontier) can't run the injected
    // height shim, and their content lands LATE (staggered block animations +
    // live-data re-renders) — a fixed 400/900/1600ms ladder measured too early
    // and the WebView kept the stale (short) height, clipping the card. Keep
    // measuring past load until the height holds across two rounds (~10s cap).
    private var round = 0
    private var prevHeight = 0f
    private var stableRounds = 0

    /**
     * nonce/hash-CSP'd cards (Frontier UI builds its own `script-src 'nonce-…'`
     * policy) block ANY injected inline script — the shim can't run. The host
     * measuring via evaluateJavascript is immune to document CSP.
     */
    override fun onPageFinished(view: WebView, url: String?) {
        super.onPageFinished(view, url)
        // Debug probe: the card's live theme state (storage + forced palette)
        // — one line per card page, enough to diagnose theme-bake mismatches.
        // Release builds skip it: an extra full-page evaluation round trip on
        // every load (input-latency report, 0.3.2).
        if (dev.beacon.BuildConfig.DEBUG) {
            runCatching {
                view.evaluateJavascript(
                    "(function(){try{return localStorage.getItem('theme')+' | '+document.documentElement.className" +
                        "+' | '+document.documentElement.getAttribute('data-theme');}catch(e){return 'ERR '+String(e);}})()",
                ) { v -> Timber.i("card theme state: %s", v) }
            }
        }
        if (onMeasuredHeight == null) return
        round = 0
        prevHeight = 0f
        stableRounds = 0
        measureLoop(view)
    }

    private fun measureLoop(view: WebView) {
        if (round++ > MEASURE_MAX_ROUNDS) return
        runCatching {
            val measure: () -> Unit = {
                view.evaluateJavascript(measureJs) { value ->
                    val px = value?.trim()?.removeSurrounding("\"")?.toFloatOrNull()
                    if (px != null && px > 0f) onMeasuredHeight?.invoke(px)
                    if (px == prevHeight) stableRounds += 1 else stableRounds = 0
                    prevHeight = px ?: -1f
                    if (px != null && stableRounds < 2) {
                        runCatching { view.postDelayed({ measureLoop(view) }, MEASURE_INTERVAL_MS) }
                    }
                }
                onMeasuredWide?.let { cb ->
                    view.evaluateJavascript(wideJs) { v ->
                        v?.trim()?.removeSurrounding("\"")?.toIntOrNull()?.let(cb)
                    }
                }
            }
            if (shrinkToFit) {
                // Fit pass FIRST: the height/wide reads below must see the
                // zoomed layout, not the overflow this pass is correcting.
                view.evaluateJavascript(fitJs) { measure() }
            } else {
                measure()
            }
        }
    }

    private companion object {
        const val MEASURE_MAX_ROUNDS = 24
        const val MEASURE_INTERVAL_MS = 350L
    }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
        val mainFrame = request.isForMainFrame
        val url = request.url.toString()
        // Main-frame = a user navigation inside the card; subframe (iframe/img)
        // requests are programmatic — the §7.2 rule keys off both.
        val decision = EmbedPolicy.navigationDecision(
            url,
            isUserGesture = mainFrame,
            isPopup = false,
            instanceUrl = instanceUrl,
        )
        return when (decision) {
            NavigationDecision.OpenExternal -> {
                runCatching {
                    view.context.startActivity(
                        android.content.Intent(android.content.Intent.ACTION_VIEW, request.url),
                    )
                }
                true
            }
            NavigationDecision.LoadInFrame, NavigationDecision.Block -> false // frame handles it (blocked ones 404)
        }
    }

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        val url = request.url.toString()
        if (EmbedPolicy.blocked(url)) {
            return emptyResponse()
        }
        if (!url.startsWith("http")) return null // asset subresources flow through

        return runCatching {
            val call = client.newCall(
                okhttp3.Request.Builder().url(url).apply {
                    request.requestHeaders.forEach { (name, value) ->
                        if (name.equals("user-agent", true) || name.equals("accept", true)) {
                            header(name, value)
                        }
                    }
                }.build(),
            )
            val response = call.execute()
            val body = response.body?.byteStream()
            if (!response.isSuccessful || body == null) {
                response.close()
                emptyResponse()
            } else {
                WebResourceResponse(
                    response.header("Content-Type") ?: "application/octet-stream",
                    response.header("Content-Encoding"),
                    body,
                )
            }
        }.getOrNull()
    }

    private fun emptyResponse() =
        WebResourceResponse("text/plain", "utf-8", java.io.ByteArrayInputStream(ByteArray(0)))
}
