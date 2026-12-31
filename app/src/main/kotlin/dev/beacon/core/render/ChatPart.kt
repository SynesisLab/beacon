package dev.beacon.core.render

import kotlinx.serialization.json.JsonElement

/**
 * The render-part model — the contract between the chat engine and the UI
 * . The engine resolves the
 * active branch into a flat part list; every part renders as a composable and
 * persists as normalized JSON in Room (M2 adds the partsJson column).
 */
sealed interface ChatPart {
    data class Markdown(val md: String, val streaming: Boolean = false) : ChatPart

    /** Collapsible reasoning (server fold item or `<think>` blocks, §7.1). */
    data class Reasoning(
        val md: String,
        val collapsedByDefault: Boolean = true,
        val streaming: Boolean = false,
    ) : ChatPart

    /** Tool/function call; result may carry nested parts later (M2 full depth). */
    data class ToolCall(
        val callId: String? = null,
        val name: String,
        val args: String,
        val status: ToolStatus,
        val result: JsonElement? = null,
    ) : ChatPart

    /**
     * A tool call whose structured agent view resolved (B1): the terminal
     * agent's own event (provider_data — Claude Code / Codex / ACP / Pi) or
     * OWUI's Open Terminal tool result shape (agentViews.ts port,
     * AgentViews.kt). Replaces the generic ToolCall card when a view exists;
     * rendered as command+exit / edit diffs / read-search-list-web-fetch /
     * program views.
     */
    data class AgentCall(
        val callId: String? = null,
        val name: String,
        val view: AgentView,
    ) : ChatPart

    /** Frontier-UI cards / artifacts / chart embeds (§7.2) — WebView pane. */
    data class HtmlCard(
        val id: String,
        val html: String? = null,
        val srcUrl: String? = null,
        val title: String? = null,
        /** What built the card — drives the WebView document + bridge level (§7.2). */
        val kind: CardKind = CardKind.Artifact,
        val sandboxLevel: SandboxLevel = SandboxLevel.UI,
        val minHeightDp: Int = 120,
        val interactive: Boolean = true,
        /** Visualization built-in tool only: "chartjs" → the vendored Chart.js
         *  text is inlined before the fragment scripts (the tool's `libraries`
         *  argument; backend/open_webui/tools/visualizations.py — [] or ["chartjs"]). */
        val libraries: List<String> = emptyList(),
    ) : ChatPart

    /**
     * Structured MCP app embed. The wire object is
     * `{type:'mcp_app',server_id,tool_name,binding,arguments,result}`.
     * `arguments` and `result` stay as JSON elements so nested tool payloads and
     * widget-only metadata are not flattened or discarded.
     */
    data class McpApp(
        val id: String,
        val serverId: String,
        val toolName: String,
        val binding: String,
        val arguments: JsonElement,
        val result: JsonElement,
    ) : ChatPart {
        val type: String get() = "mcp_app"
    }

    /** display_file / uploads / generated images (§7.3); terminal-file fields promoted to M2. */
    data class File(
        val fileId: String,
        val name: String,
        val mime: String,
        val viewer: FileViewer,
        /** Terminal ("Open Terminal") file — read via the OWUI proxy, not /files. */
        val terminalServerId: String? = null,
        val terminalPath: String? = null,
    ) : ChatPart

    /** Full source list when known; count-only pill otherwise (M2-1 envelope shape). */
    data class Citations(val items: List<Source>, val reportedCount: Int? = null) : ChatPart
    data class Status(val text: String, val done: Boolean) : ChatPart

    /**
     * A generated image / video on the message's `files` array (B14). The wire
     * entry is `{type:'image'|'video', id, url, name, content_type}` where `url`
     * is the relative `/api/v1/files/{id}/content` path (needs the Bearer via
     * get_verified_user, files.py:836) — the UI fetches it authenticated and
     * renders inline (web parity: ResponseMessage.svelte:810-824 renders
     * `<Image src>` / `<video src controls>`).
     */
    data class GeneratedImage(val fileId: String, val url: String, val name: String?, val mime: String) : ChatPart
    data class GeneratedVideo(val fileId: String, val url: String, val name: String?, val mime: String) : ChatPart
    data class FollowUps(val items: List<String>) : ChatPart

    /**
     * OWUI native context compaction (utils/context_compaction.py; web parity
     * ContextCompactionLabel.svelte): the summary row on the checkpoint
     * message (`message.contextSummary`) and/or the
     * `open_webui:context_compaction` output item. Renders as a muted
     * "Context compacted" row that expands to the summary.
     */
    data class Compaction(val summary: String) : ChatPart
}

/** UI-only grouping: consecutive [ChatPart.Reasoning]/[ChatPart.ToolCall]/
 *  [ChatPart.AgentCall] = one status row (the web's ConsecutiveDetailsGroup:
 *  "Explored <names>"). */
data class DetailRun(val parts: List<ChatPart>)

internal fun detailRuns(parts: List<ChatPart>): List<Any> {
    val out = ArrayList<Any>(parts.size)
    var run = ArrayList<ChatPart>(2)
    var runHasTool = false

    fun flush() {
        if (run.isNotEmpty()) {
            if (runHasTool) out.add(DetailRun(run.toList())) else out.addAll(run)
            run = ArrayList(2)
            runHasTool = false
        }
    }

    parts.forEach { part ->
        when (part) {
            is ChatPart.Reasoning -> run.add(part)
            is ChatPart.ToolCall, is ChatPart.AgentCall -> { run.add(part); runHasTool = true }
            else -> { flush(); out.add(part) }
        }
    }
    flush()
    return out
}

enum class ToolStatus { Pending, Running, Done, Failed, Cancelled }

/** display_file routing . */
enum class FileViewer { Image, Pdf, Text, Html, AudioVideo, Download }

/** Source payload for citations (source/citation envelopes + meta sources). */
data class Source(val title: String?, val url: String?)

enum class SandboxLevel { UI, MEDIA, TRUSTED }

/**
 * Which builder produced an [ChatPart.HtmlCard] — the WebView-document switch:
 * Artifact/Embed = the model's or server's own HTML (isolated doc, height-only
 * bridge); Mermaid/Chart = Beacon-built vendor docs (full bridge), §7.2;
 * Visualization = the OWUI built-in `render_visualization` tool output
 * (tools/visualizations.py; web VisualizationToolCall.svelte) — a Beacon-built
 * doc around the tool's HTML fragment (styles + optional Chart.js inline).
 */
enum class CardKind { Artifact, Mermaid, Chart, Embed, Visualization }