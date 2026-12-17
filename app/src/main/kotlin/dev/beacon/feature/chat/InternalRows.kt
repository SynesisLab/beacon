package dev.beacon.feature.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.beacon.core.chat.ChatEngine

/**
 * B1 internal message rows — ports of the web's internal-message rows. The
 * wire marks them with `meta.internal` + `meta.type` (subagents.py:534
 * insert_internal_message); the web dispatches on the type
 * (UserMessage.svelte:379-385, gate isInternalMessage utils/index.ts:1496):
 *
 * - "subagent" → SubagentResultRow.svelte → [SubagentReportsRow]
 * - "process"  → ProcessResultRow.svelte  → [ProcessReportsRow]
 * - "timer" / "message" → TimerRow.svelte / ChatMessageRow.svelte — the
 *   compact [InternalTextRow] stands in for both (same chrome: a collapsed
 *   one-line row that expands to the raw text).
 *
 * Several reports that finished together share ONE message (the reports are
 * split on their `[... COMPLETE - id]` markers), so every row parses a list.
 */

// ── subagent reports (SubagentResultRow.svelte:17-36) ───────────────────────

/** One `[ASYNC SUBAGENT COMPLETE - id]` report (subagents.py:988-1024). */
internal data class SubagentReport(
    val title: String,
    val chatId: String,
    val status: String,
    val duration: String,
    val result: String,
)

private val SUBAGENT_MARKER = Regex("(?m)^\\[ASYNC SUBAGENT COMPLETE - .*\\]$")
private val TITLE_BEFORE_TASK = Regex("^Title: (.*)\nOriginal task: ", RegexOption.MULTILINE)
private val ORIGINAL_TASK = Regex("^Original task: (.*)$", RegexOption.MULTILINE)
private val SUBAGENT_CHAT = Regex("^Subagent chat: (.*)$", RegexOption.MULTILINE)
private val STATUS_FIELD = Regex("^Status: (\\S+)", RegexOption.MULTILINE)
private val DURATION_FIELD = Regex("Duration: (\\S+)")

private fun String.firstGroup(regex: Regex): String =
    regex.find(this)?.groupValues?.getOrNull(1)?.trim().orEmpty()

/**
 * Port of the SubagentResultRow reactive parse: split on the completion
 * markers, drop blank segments, then pull the head fields. The title prefers
 * the `Title:` line ONLY when an `Original task:` line follows it (the web's
 * two-pattern `||` chain — an empty capture is falsy).
 */
internal fun parseSubagentReports(content: String): List<SubagentReport> =
    content.split(SUBAGENT_MARKER)
        .filter { it.isNotBlank() }
        .map { report ->
            val parts = report.split("--- RESULT ---")
            val head = parts[0]
            val result = if (parts.size > 1) parts.drop(1).joinToString("--- RESULT ---") else head
            SubagentReport(
                title = head.firstGroup(TITLE_BEFORE_TASK).ifEmpty { head.firstGroup(ORIGINAL_TASK) },
                chatId = head.firstGroup(SUBAGENT_CHAT),
                status = head.firstGroup(STATUS_FIELD),
                duration = head.firstGroup(DURATION_FIELD),
                result = result.trim(),
            )
        }

// ── background process reports (ProcessResultRow.svelte:14-31) ──────────────

/** One `[BACKGROUND PROCESS COMPLETE - id]` report (subagents.py:610-627). */
internal data class ProcessReport(
    val command: String,
    val status: String,
    val exitCode: String,
    val output: String,
)

private val PROCESS_MARKER = Regex("(?m)^\\[BACKGROUND PROCESS COMPLETE - .*\\]$")
private val COMMAND_FIELD = Regex("^Command: (.*)$", RegexOption.MULTILINE)
private val EXIT_CODE_FIELD = Regex("Exit code: (\\S+)")

internal fun parseProcessReports(content: String): List<ProcessReport> =
    content.split(PROCESS_MARKER)
        .filter { it.isNotBlank() }
        .map { report ->
            val parts = report.split("--- OUTPUT ---")
            val head = parts[0]
            ProcessReport(
                command = head.firstGroup(COMMAND_FIELD),
                status = head.firstGroup(STATUS_FIELD),
                exitCode = head.firstGroup(EXIT_CODE_FIELD),
                output = (if (parts.size > 1) parts.drop(1).joinToString("--- OUTPUT ---") else "")
                    .trim(),
            )
        }

// ── rows ────────────────────────────────────────────────────────────────────

/** Dispatch on the internal type (the web's UserMessage.svelte chain). */
@Composable
internal fun InternalMessageRow(
    message: ChatEngine.RenderMessage,
    onOpenChat: (String) -> Unit,
) {
    when (message.internalType) {
        "subagent" -> SubagentReportsRow(message.markdown, onOpenChat)
        "process" -> ProcessReportsRow(message.markdown)
        else -> InternalTextRow(message.markdown, message.internalType.orEmpty())
    }
}

/** SubagentResultRow.svelte parity: collapsed "Sub-agent finished · title"
 *  row + duration; expanded shows the report markdown + "Open thread". */
@Composable
private fun SubagentReportsRow(content: String, onOpenChat: (String) -> Unit) {
    val reports = remember(content) { parseSubagentReports(content) }
    val expanded = remember { mutableStateMapOf<Int, Boolean>() }
    Column(Modifier.fillMaxWidth()) {
        reports.forEachIndexed { index, report ->
            InternalRow(
                expanded = expanded[index] == true,
                onToggle = { expanded[index] = !(expanded[index] == true) },
                header = {
                    Text(
                        "${subagentLabel(report.status)} · ${report.title}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (report.duration.isNotEmpty()) {
                        Text(
                            report.duration,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                detail = {
                    MiniMarkdown(markdown = report.result)
                    if (report.chatId.isNotEmpty()) {
                        Text(
                            "Open thread",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .padding(top = 6.dp)
                                .clickable { onOpenChat(report.chatId) },
                        )
                    }
                },
            )
        }
    }
}

/** ProcessResultRow.svelte parity: collapsed "Command finished · cmd" + the
 *  exit code when it is not 0; expanded shows the raw output. */
@Composable
private fun ProcessReportsRow(content: String) {
    val reports = remember(content) { parseProcessReports(content) }
    val expanded = remember { mutableStateMapOf<Int, Boolean>() }
    Column(Modifier.fillMaxWidth()) {
        reports.forEachIndexed { index, report ->
            InternalRow(
                expanded = expanded[index] == true,
                onToggle = { expanded[index] = !(expanded[index] == true) },
                header = {
                    Text(
                        "${processLabel(report.status, report.exitCode)} · ${report.command}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (report.status != "unknown" && report.exitCode != "0") {
                        Text(
                            report.exitCode,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                },
                detail = {
                    Text(
                        report.output.ifEmpty { "No output" },
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth(),
                    )
                },
            )
        }
    }
}

/** TimerRow/ChatMessageRow stand-in: one collapsed line, expanded = raw text. */
@Composable
private fun InternalTextRow(content: String, type: String) {
    var open by remember { mutableStateOf(false) }
    val label = when (type) {
        "timer" -> "Timer"
        "message" -> "Message"
        else -> "Internal"
    }
    Column(Modifier.fillMaxWidth()) {
        InternalRow(
            expanded = open,
            onToggle = { open = !open },
            header = {
                Text(
                    if (type == "timer") "Timer · $content" else "$label",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            },
            detail = {
                Text(
                    content,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
        )
    }
}

/** The shared collapsed row: label + optional trailing chip + chevron, then
 *  the indented detail block (border-s parity via a 2dp rule). */
@Composable
private fun InternalRow(
    expanded: Boolean,
    onToggle: () -> Unit,
    header: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
    detail: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onToggle)
                .padding(vertical = 2.dp),
        ) {
            header()
            Icon(
                if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(14.dp),
            )
        }
        AnimatedVisibility(expanded) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 4.dp),
            ) {
                Box(
                    Modifier
                        .width(2.dp)
                        .fillMaxHeight()
                        .background(
                            MaterialTheme.colorScheme.outlineVariant,
                            RoundedCornerShape(1.dp),
                        ),
                )
                Column(Modifier.padding(start = 10.dp)) { detail() }
            }
        }
    }
}

/** SubagentResultRow label(): completed/interrupted/else. */
internal fun subagentLabel(status: String): String = when (status) {
    "completed" -> "Sub-agent finished"
    "interrupted" -> "Sub-agent stopped"
    else -> "Sub-agent failed"
}

/** ProcessResultRow label(): unknown → lost; exit 0 → finished; else failed. */
internal fun processLabel(status: String, exitCode: String): String = when {
    status == "unknown" -> "Command lost"
    exitCode == "0" -> "Command finished"
    else -> "Command failed"
}