package dev.beacon.feature.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.beacon.core.network.await
import okhttp3.OkHttpClient

/**
 * Renders the engine's part list inside a bubble .
 * Reasoning = collapsible card; ToolCall = chip w/ args/result; citations;
 * follow-ups; HtmlCard = the sandboxed WebView pane (M2-2).
 */
@Composable
fun PartsView(
    parts: List<dev.beacon.core.render.ChatPart>,
    modifier: Modifier = Modifier,
    onFollowUp: (String) -> Unit = {},
    onOpenFile: (fileId: String, name: String, mime: String, terminalServerId: String?, terminalPath: String?) -> Unit =
        { _, _, _, _, _ -> },
    httpClient: OkHttpClient? = null,
    instanceUrl: String? = null,
    iframeCsp: String? = null,
    onPrompt: (String) -> Unit = {},
    /** MCP app ui/message: confirmation → send immediately. */
    onSendPrompt: (String) -> Unit = {},
    /** v4 FoldAware §2.4: non-null in book ≥840dp — ⤢ docks the card into the companion pane. */
    onDockCard: ((dev.beacon.core.render.ChatPart.HtmlCard) -> Unit)? = null,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val host = PartHost(
            httpClient = httpClient,
            onPrompt = onPrompt,
            onSendPrompt = onSendPrompt,
            instanceUrl = instanceUrl,
            iframeCsp = iframeCsp,
            onFollowUp = onFollowUp,
            onOpenFile = onOpenFile,
            onDockCard = onDockCard,
        )
        dev.beacon.core.render.detailRuns(parts).forEach { chunk ->
            when (chunk) {
                is dev.beacon.core.render.DetailRun -> DetailGroupRow(chunk.parts, host)
                else -> RenderPart(chunk as dev.beacon.core.render.ChatPart, host)
            }
        }
    }
}

/** The render-time environment for one bubble's parts. */
private data class PartHost(
    val httpClient: OkHttpClient? = null,
    val instanceUrl: String? = null,
    val iframeCsp: String? = null,
    val onFollowUp: (String) -> Unit = {},
    val onOpenFile: (fileId: String, name: String, mime: String, terminalServerId: String?, terminalPath: String?) -> Unit =
        { _, _, _, _, _ -> },
    /** Tool-card chip → composer prefill (input:prompt:submit). */
    val onPrompt: (String) -> Unit = {},
    val onSendPrompt: (String) -> Unit = {},
    /** v4 §2.4: ⤢ on a card → companion pane (null on phone / narrow book). */
    val onDockCard: ((dev.beacon.core.render.ChatPart.HtmlCard) -> Unit)? = null,
)

/** One part, as before the grouping (the group's expanded view reuses this). */
@Composable
private fun RenderPart(
    part: dev.beacon.core.render.ChatPart,
    host: PartHost,
) {
    when (part) {
        is dev.beacon.core.render.ChatPart.Status -> StatusPill(part)
        is dev.beacon.core.render.ChatPart.Reasoning -> ReasoningCard(part)
        is dev.beacon.core.render.ChatPart.Markdown ->
            MiniMarkdown(
                markdown = part.md,
                streaming = part.streaming,
                httpClient = host.httpClient,
                instanceUrl = host.instanceUrl,
            )
        is dev.beacon.core.render.ChatPart.ToolCall -> ToolCallCard(part)
        is dev.beacon.core.render.ChatPart.AgentCall -> AgentCallCard(part)
        is dev.beacon.core.render.ChatPart.Citations -> CitationsPill(part)
        is dev.beacon.core.render.ChatPart.FollowUps -> FollowUpRow(part, host.onFollowUp)
        is dev.beacon.core.render.ChatPart.McpApp ->
            McpAppCard(
                part = part,
                client = host.httpClient,
                instanceUrl = host.instanceUrl,
                iframeCsp = host.iframeCsp,
                onSendPrompt = host.onSendPrompt,
            )
        is dev.beacon.core.render.ChatPart.HtmlCard ->
            when {
                host.httpClient != null && (part.html != null || part.srcUrl != null) ->
                    HtmlCardPane(
                        part,
                        host.httpClient!!,
                        host.instanceUrl,
                        host.iframeCsp,
                        onPrompt = host.onPrompt,
                        onDock = host.onDockCard?.let { cb -> ({ cb(part) }) },
                    )
                else -> HtmlCardPlaceholder(part)
            }
        is dev.beacon.core.render.ChatPart.File -> FileChip(part, host.onOpenFile)
        is dev.beacon.core.render.ChatPart.GeneratedImage -> GeneratedImagePane(part, host)
        is dev.beacon.core.render.ChatPart.GeneratedVideo -> GeneratedVideoPane(part, host)
        is dev.beacon.core.render.ChatPart.Compaction -> CompactionRow(part)
    }
}

/**
 * OWUI native context compaction (utils/context_compaction.py) — web parity
 * with ContextCompactionLabel.svelte: a muted "Context compacted" row that
 * expands to the checkpoint summary (pre-wrap, capped scroll height).
 */
@Composable
fun CompactionRow(part: dev.beacon.core.render.ChatPart.Compaction) {
    var open by rememberSaveable { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clickable { open = !open },
        ) {
            Text(
                "Context compacted",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Icon(
                if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (open && part.summary.isNotBlank()) {
            Text(
                text = part.summary,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(top = 4.dp)
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState()),
            )
        }
    }
}

/**
 * Web parity (ConsecutiveDetailsGroup): consecutive thinking/tool tokens =
 * ONE status row — "Exploring <names>" (spinner) while anything runs,
 * "✓ Explored <names>" after; the chevron expands to the chips/thinking.
 */
@Composable
private fun DetailGroupRow(
    group: List<dev.beacon.core.render.ChatPart>,
    host: PartHost,
) {
    val calls = group.filterIsInstance<dev.beacon.core.render.ChatPart.ToolCall>()
    val active = calls.any { it.status == dev.beacon.core.render.ToolStatus.Running || it.status == dev.beacon.core.render.ToolStatus.Pending } ||
        group.any { it is dev.beacon.core.render.ChatPart.Reasoning && it.streaming }
    var open by rememberSaveable { mutableStateOf(false) }

    val summary = remember(group) {
        val parts = mutableListOf<String>()
        // B1: agent views read as what they did ("Ran 2 commands, Edited 1
        // file", ConsecutiveDetailsGroup.svelte:157-267); views resolve only
        // when the output attached, so none count as running here.
        val views = group.filterIsInstance<dev.beacon.core.render.ChatPart.AgentCall>().map { it.view }
        if (views.isNotEmpty()) {
            val commands = views.count { it is dev.beacon.core.render.AgentView.Command }
            val edited = views.filterIsInstance<dev.beacon.core.render.AgentView.Edit>()
                .flatMap { it.files.map { file -> file.path } }.distinct().size
            val read = views.filterIsInstance<dev.beacon.core.render.AgentView.Read>()
                .flatMap { it.paths }.distinct().size
            val searches = views.count { it is dev.beacon.core.render.AgentView.Search }
            val listed = views.count { it is dev.beacon.core.render.AgentView.ListDir }
            val webSearches = views.count { it is dev.beacon.core.render.AgentView.Web }
            val fetched = views.count { it is dev.beacon.core.render.AgentView.Fetch }
            val programs = views.count { it is dev.beacon.core.render.AgentView.Program }
            if (commands > 0) parts.add(if (commands == 1) "Ran 1 command" else "Ran $commands commands")
            if (edited > 0) parts.add(if (edited == 1) "Edited 1 file" else "Edited $edited files")
            if (read > 0) parts.add(if (read == 1) "Read 1 file" else "Read $read files")
            if (searches > 0) parts.add(if (searches == 1) "Searched code" else "Searched code $searches times")
            if (listed > 0) parts.add(if (listed == 1) "Listed 1 directory" else "Listed $listed directories")
            if (webSearches > 0) parts.add(if (webSearches == 1) "Searched the web" else "Searched the web $webSearches times")
            if (fetched > 0) parts.add(if (fetched == 1) "Fetched 1 page" else "Fetched $fetched pages")
            if (programs > 0) parts.add(if (programs == 1) "Ran 1 program" else "Ran $programs programs")
        }
        // Other tools are counted by name.
        val counts = LinkedHashMap<String, Int>()
        calls.forEach { counts[it.name] = (counts[it.name] ?: 0) + 1 }
        counts.entries.forEach { (name, n) -> parts.add(if (n > 1) "$n× $name" else name) }
        parts.joinToString(", ")
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { open = !open },
    ) {
        if (active) {
            CircularProgressIndicator(Modifier.size(14.dp))
        } else {
            Icon(
                Icons.Outlined.CheckCircle,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(15.dp),
            )
        }
        Text(
            if (active) "Exploring" else "Explored",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
        )
        if (summary.isNotEmpty()) {
            Text(
                summary,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        } else {
            Box(Modifier.weight(1f))
        }
        Icon(
            if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    AnimatedVisibility(open) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            group.forEach { inner -> RenderPart(inner, host) }
        }
    }
}

/** display_file inline chip (matches the web UI's file card affordance, not a JSON dump). */
@Composable
private fun FileChip(
    part: dev.beacon.core.render.ChatPart.File,
    onOpenFile: (fileId: String, name: String, mime: String, terminalServerId: String?, terminalPath: String?) -> Unit,
) {
    val isTerminal = part.fileId.isEmpty()
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                onOpenFile(
                    part.fileId,
                    part.name,
                    part.mime,
                    part.terminalServerId,
                    part.terminalPath,
                )
            },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(12.dp),
        ) {
            Text(
                text = when (part.viewer) {
                    dev.beacon.core.render.FileViewer.Image -> "🖼️"
                    dev.beacon.core.render.FileViewer.Pdf -> "📄"
                    dev.beacon.core.render.FileViewer.Text -> "📝"
                    dev.beacon.core.render.FileViewer.Html -> "🌐"
                    dev.beacon.core.render.FileViewer.AudioVideo -> "▶️"
                    dev.beacon.core.render.FileViewer.Download -> "📦"
                },
                style = MaterialTheme.typography.titleMedium,
            )
            Column(Modifier.weight(1f)) {
                Text(part.name, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                Text(
                    if (isTerminal) {
                        "Terminal file"
                    } else {
                        part.mime
                    },
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            Text(
                "Open",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
            )
        }
    }
}

/**
 * B14 · authenticated fetch → cache file for a generated media part. The wire
 * `url` is the relative /api/v1/files/{id}/content path (needs the Bearer via
 * get_verified_user, files.py:836); [httpClient] attaches it same-origin. The
 * cached file survives recomposition + app restarts (cache-dir keyed by id).
 */
@Composable
private fun rememberCachedMedia(
    fileId: String,
    url: String,
    httpClient: OkHttpClient?,
    instanceUrl: String?,
): java.io.File? {
    val context = LocalContext.current
    var file by remember(fileId, url) { mutableStateOf<java.io.File?>(null) }
    LaunchedEffect(fileId, url, httpClient, instanceUrl) {
        val cached = java.io.File(context.cacheDir, "files/gen-$fileId")
        if (cached.exists() && cached.length() > 0) {
            file = cached
            return@LaunchedEffect
        }
        val client = httpClient ?: return@LaunchedEffect
        val resolved = when {
            url.startsWith("http") -> url
            instanceUrl != null -> instanceUrl.trimEnd('/') + url
            else -> return@LaunchedEffect
        }
        runCatching {
            val request = okhttp3.Request.Builder().url(resolved).get().build()
            client.newCall(request).await().use { response ->
                if (response.isSuccessful) {
                    cached.parentFile?.mkdirs()
                    response.body?.byteStream()?.use { input ->
                        cached.outputStream().use { output -> input.copyTo(output) }
                    }
                    file = cached.takeIf { it.length() > 0 }
                }
            }
        }
    }
    return file
}

/** B14 · generated image inline (web parity `<Image src>`, ResponseMessage
 *  .svelte:812). Fetches the authenticated url → cache → bitmap; a chip
 *  placeholder (tap → file viewer) stands in while fetching / on failure. */
@Composable
private fun GeneratedImagePane(part: dev.beacon.core.render.ChatPart.GeneratedImage, host: PartHost) {
    val file = rememberCachedMedia(part.fileId, part.url, host.httpClient, host.instanceUrl)
    val bitmap = remember(file) {
        file?.let { runCatching { android.graphics.BitmapFactory.decodeFile(it.absolutePath)?.asImageBitmap() }.getOrNull() }
    }
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = part.name ?: "Generated image",
            contentScale = ContentScale.FillWidth,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 320.dp)
                .clip(RoundedCornerShape(12.dp)),
        )
    } else {
        MediaChipPlaceholder("🖼️", part.name ?: "Generated image", part.mime, host.onOpenFile, part.fileId)
    }
}

/** B14 · generated video inline (web parity `<video controls>`, ResponseMessage
 *  .svelte:815-822). Fetches the authenticated url → cache → Media3 player
 *  card; a chip placeholder stands in while fetching / on failure. */
@Composable
private fun GeneratedVideoPane(part: dev.beacon.core.render.ChatPart.GeneratedVideo, host: PartHost) {
    val file = rememberCachedMedia(part.fileId, part.url, host.httpClient, host.instanceUrl)
    if (file != null) {
        dev.beacon.core.speech.Media3Card(
            localFile = file,
            mime = part.mime,
            modifier = Modifier.fillMaxWidth(),
        )
    } else {
        MediaChipPlaceholder("▶️", part.name ?: "Generated video", part.mime, host.onOpenFile, part.fileId)
    }
}

/** The fetch-pending / fetch-failed fallback: a tappable chip that opens the
 *  file viewer (the same affordance as a display_file chip). */
@Composable
private fun MediaChipPlaceholder(
    emoji: String,
    name: String,
    mime: String,
    onOpenFile: (fileId: String, name: String, mime: String, terminalServerId: String?, terminalPath: String?) -> Unit,
    fileId: String,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onOpenFile(fileId, name, mime, null, null) },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(12.dp),
        ) {
            Text(emoji, style = MaterialTheme.typography.titleMedium)
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                Text(
                    mime,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            Text(
                "Open",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
            )
        }
    }
}

@Composable
private fun StatusPill(part: dev.beacon.core.render.ChatPart.Status) {
    if (part.done) return
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        CircularProgressIndicator(Modifier.size(14.dp))
        Text(
            part.text,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** `<think>` styled collapsible  with elapsed-time placeholder. */
@Composable
private fun ReasoningCard(part: dev.beacon.core.render.ChatPart.Reasoning) {
    var open by rememberSaveable { mutableStateOf(!part.collapsedByDefault) }

    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { open = !open },
            ) {
                Text(
                    "Thinking",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                if (part.streaming) {
                    CircularProgressIndicator(Modifier.size(12.dp))
                    Box(Modifier.height(4.dp))
                }
                Icon(
                    if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            AnimatedVisibility(open) {
                MiniMarkdown(
                    markdown = part.md,
                    streaming = part.streaming,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun ToolCallCard(part: dev.beacon.core.render.ChatPart.ToolCall) {
    var open by rememberSaveable { mutableStateOf(false) }

    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { open = !open },
            ) {
                Text(
                    "🔧 ${part.name}",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                    modifier = Modifier.weight(1f),
                )
                StatusChip(part.status)
                Icon(
                    if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            AnimatedVisibility(open) {
                Column(
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(top = 6.dp),
                ) {
                    if (part.args.isNotBlank()) {
                        MiniMarkdown("```\n${part.args}\n```")
                    }
                    part.result?.let { result ->
                        MiniMarkdown("```\n${result.toString()}\n```")
                    }
                }
            }
        }
    }
}

/** RESULT_PREVIEW_LIMIT (ToolCallDisplay.svelte:53): outputs beyond this fold
 *  behind a "Show all" button. */
private const val RESULT_PREVIEW_LIMIT = 10000

/**
 * B1 agent call card — the view half of ToolCallDisplay.svelte. The header
 * reads what the tool did ("Ran npm test", "Edited main.kt" with the +N/−M
 * line counts); the body draws the terminal block / diff / output per kind.
 * AgentCall parts only exist once the output attached, so they always read
 * done. A program keeps its builtin label (covers a failed run too).
 */
@Composable
private fun AgentCallCard(part: dev.beacon.core.render.ChatPart.AgentCall) {
    var open by rememberSaveable { mutableStateOf(false) }
    var expandedResult by rememberSaveable { mutableStateOf(false) }
    val view = part.view
    val toolName = dev.beacon.core.render.agentViewName(view)
    val dark = isSystemInDarkTheme()
    val additionsColor = if (dark) Color(0xFF4ADE80) else Color(0xFF16A34A) // green-400/600
    val deletionsColor = if (dark) Color(0xFFF87171) else Color(0xFFEF4444) // red-400/500

    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(10.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        open = !open
                        // The web collapses the result expansion with the card.
                        if (!open) expandedResult = false
                    },
            ) {
                Icon(
                    Icons.Outlined.CheckCircle,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    agentCallLabel(view, toolName, part.name),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                // An edit's line counts right after the label (editStats,
                // ToolCallDisplay.svelte:220-227).
                if (view is dev.beacon.core.render.AgentView.Edit) {
                    val stats = view.files.map { dev.beacon.core.render.diffStats(it.diff) }
                    val additions = stats.sumOf { it.additions }
                    val deletions = stats.sumOf { it.deletions }
                    if (additions > 0) {
                        Text(
                            "+$additions",
                            style = MaterialTheme.typography.labelSmall,
                            color = additionsColor,
                        )
                    }
                    if (deletions > 0) {
                        Text(
                            "−$deletions",
                            style = MaterialTheme.typography.labelSmall,
                            color = deletionsColor,
                        )
                    }
                }
                Icon(
                    if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            AnimatedVisibility(open) {
                AgentCallBody(view, expandedResult) { expandedResult = true }
            }
        }
    }
}

/** viewText parity (ToolCallDisplay.svelte:160-200): the verb + the view's
 *  own name (agentViewName). Program keeps its builtin label. */
private fun agentCallLabel(
    view: dev.beacon.core.render.AgentView,
    toolName: String,
    name: String,
): String = when (view) {
    is dev.beacon.core.render.AgentView.Command -> "Ran $toolName"
    is dev.beacon.core.render.AgentView.Edit -> "Edited $toolName"
    is dev.beacon.core.render.AgentView.Read -> "Read $toolName"
    is dev.beacon.core.render.AgentView.Search -> "Searched for $toolName"
    is dev.beacon.core.render.AgentView.ListDir -> "Listed $toolName"
    is dev.beacon.core.render.AgentView.Web -> "Searched the web for $toolName"
    is dev.beacon.core.render.AgentView.Fetch -> "Fetched $toolName"
    is dev.beacon.core.render.AgentView.Program -> if (name == "run_program") "Ran program" else name
}

/** The expanded body: diffs for edits, terminal blocks / outputs otherwise. */
@Composable
private fun AgentCallBody(
    view: dev.beacon.core.render.AgentView,
    expandedResult: Boolean,
    onExpand: () -> Unit,
) {
    val dark = isSystemInDarkTheme()
    val additionsColor = if (dark) Color(0xFF4ADE80) else Color(0xFF16A34A)
    val deletionsColor = if (dark) Color(0xFFF87171) else Color(0xFFEF4444)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.padding(top = 6.dp),
    ) {
        when (view) {
            is dev.beacon.core.render.AgentView.Edit -> {
                view.files.forEach { file ->
                    val stats = dev.beacon.core.render.diffStats(file.diff)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            file.path,
                            style = MaterialTheme.typography.labelSmall,
                            color = muted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (stats.additions > 0) {
                            Text("+${stats.additions}", style = MaterialTheme.typography.labelSmall, color = additionsColor)
                        }
                        if (stats.deletions > 0) {
                            Text("−${stats.deletions}", style = MaterialTheme.typography.labelSmall, color = deletionsColor)
                        }
                    }
                    if (file.diff.isNotEmpty()) {
                        DiffBlock(
                            diff = file.diff,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 320.dp)
                                .verticalScroll(rememberScrollState()),
                        )
                    }
                }
            }

            is dev.beacon.core.render.AgentView.Program -> {
                // The code, then what it printed/returned, then the error.
                Surface(
                    color = MaterialTheme.colorScheme.surface,
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        view.code,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .padding(8.dp)
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                    )
                }
                OutputText(
                    text = dev.beacon.core.render.agentViewOutput(view),
                    expanded = expandedResult,
                    onExpand = onExpand,
                )
                if (view.error.isNotEmpty()) {
                    Text(
                        view.error,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        ),
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            else -> {
                // A command reads as a terminal line: muted "$ " + the command,
                // then the output (ToolCallDisplay.svelte:404-412).
                if (view is dev.beacon.core.render.AgentView.Command) {
                    Text(
                        buildAnnotatedStringCommand(view.command),
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        ),
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutputText(
                    text = dev.beacon.core.render.agentViewOutput(view),
                    expanded = expandedResult,
                    onExpand = onExpand,
                )
                if (view is dev.beacon.core.render.AgentView.Command &&
                    view.exitCode != null && view.exitCode != 0
                ) {
                    Text(
                        "Exit code ${view.exitCode}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }
    }
}

/** "$ command" — the prompt glyph stays muted, the command reads as typed. */
private fun buildAnnotatedStringCommand(command: String): AnnotatedString = buildAnnotatedString {
    withStyle(SpanStyle(color = Color.Gray)) { append("$ ") }
    append(command)
}

/** The output pre: monospace, capped at 320dp, past RESULT_PREVIEW_LIMIT it
 *  folds behind a "Show all (N characters)" button (ToolCallDisplay parity). */
@Composable
private fun OutputText(text: String, expanded: Boolean, onExpand: () -> Unit) {
    if (text.isEmpty()) return
    val truncated = text.length > RESULT_PREVIEW_LIMIT && !expanded
    val shown = if (truncated) text.substring(0, RESULT_PREVIEW_LIMIT) else text
    Column(Modifier.fillMaxWidth()) {
        Text(
            shown,
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
            ),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 320.dp)
                .verticalScroll(rememberScrollState()),
        )
        if (truncated) {
            Text(
                "Show all (${String.format(java.util.Locale.US, "%,d", text.length)} characters)",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(top = 4.dp)
                    .clickable(onClick = onExpand),
            )
        }
    }
}

@Composable
private fun StatusChip(status: dev.beacon.core.render.ToolStatus) {
    Text(
        when (status) {
            dev.beacon.core.render.ToolStatus.Pending -> "queued"
            dev.beacon.core.render.ToolStatus.Running -> "running"
            dev.beacon.core.render.ToolStatus.Done -> "done"
            dev.beacon.core.render.ToolStatus.Failed -> "failed"
            dev.beacon.core.render.ToolStatus.Cancelled -> "stopped"
        },
        style = androidx.compose.material3.MaterialTheme.typography.labelLarge,
    )
}

@Composable
private fun CitationsPill(part: dev.beacon.core.render.ChatPart.Citations) {
    val count = part.reportedCount ?: part.items.size
    Text(
        "🔗 $count ${if (count == 1) "source" else "sources"}",
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 2.dp),
    )
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun FollowUpRow(
    part: dev.beacon.core.render.ChatPart.FollowUps,
    onFollowUp: (String) -> Unit,
) {
    // Mockup 02/12: wrapped row of outlined chips (hairline border, surface
    // bg, 14dp radius, muted ink) with a "→" prefix; tap sends.
    androidx.compose.foundation.layout.FlowRow(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        part.items.take(3).forEach { followUp ->
            androidx.compose.material3.Surface(
                onClick = { onFollowUp(followUp) },
                shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surface,
                border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                Text(
                    "→ $followUp",
                    maxLines = 1,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                )
            }
        }
    }
}

/** M2-2 fallback (only for callers without the shared client — legacy rows/tests). */
@Composable
internal fun HtmlCardPlaceholder(part: dev.beacon.core.render.ChatPart.HtmlCard) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Box(Modifier.padding(16.dp)) {
            Text(
                part.title ?: "Interactive card (WebView pane lands in M2-2)",
                style = MaterialTheme.typography.labelLarge,
            )
        }
    }
}