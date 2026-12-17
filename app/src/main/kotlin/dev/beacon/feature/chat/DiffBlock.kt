package dev.beacon.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.ui.unit.dp

/**
 * B1 diff rendering — a port of the web's DiffBlock.svelte COMPACT variant
 * (src/lib/components/chat/Messages/DiffBlock.svelte) over diff.ts
 * parseDiffRows/emphasizePair (src/lib/components/chat/Messages/diff.ts:11-109).
 *
 * Mobile adaptation: the compact web variant shows old/new line-number
 * gutters; on a phone card the gutter is dropped (the path + +N/−M stats sit
 * above the block) and rows keep only the prefix char + content. Colors keep
 * the compact palette (green-500/8 + green-700 light, green-500/10 +
 * green-300 dark; red likewise), and paired deletion/addition lines still get
 * the emphasized changed-middle segment.
 */

internal enum class DiffRowType { FILE, HUNK, ADDITION, DELETION, META, CONTEXT }

internal data class DiffSegment(val text: String, val changed: Boolean)

internal data class DiffRow(
    val type: DiffRowType,
    val prefix: String,
    val content: String,
    val oldNumber: Int?,
    val newNumber: Int?,
    var segments: List<DiffSegment>,
)

private val HUNK_HEADER = Regex("^@@ -(\\d+)(?:,(\\d+))? \\+(\\d+)(?:,(\\d+))? @@")
private val FILE_HEADER =
    Regex("^(index |---(?:\\s|$)|\\+\\+\\+(?:\\s|$)|(?:old|new|deleted file|new file) mode |(?:dis)?similarity index |(?:rename|copy) (?:from|to) )")

/**
 * diff.ts:11-82 — one pass classifies every line (hunk headers reset the
 * counters; `diff `/index/---/+++ lines outside a hunk are file headers), then
 * a pairing pass emphasizes equal-length deletion/addition runs.
 */
internal fun parseDiffRows(code: String): List<DiffRow> {
    val rows = ArrayList<DiffRow>(code.length / 32 + 1)
    var oldNumber = 0
    var newNumber = 0
    var oldRemaining = 0
    var newRemaining = 0
    for (text in code.split("\n")) {
        var type = DiffRowType.CONTEXT
        var prefix = ""
        var content = text
        var oldNum: Int? = null
        var newNum: Int? = null
        val inHunk = oldRemaining > 0 || newRemaining > 0
        val hunk = HUNK_HEADER.find(text)
        when {
            hunk != null -> {
                type = DiffRowType.HUNK
                oldNumber = hunk.groupValues[1].toIntOrNull() ?: 0
                newNumber = hunk.groupValues[3].toIntOrNull() ?: 0
                // (?:,(\d+))? absent → 1 (the web's `Number(h[2] ?? 1)`).
                oldRemaining = hunk.groupValues[2].toIntOrNull() ?: 1
                newRemaining = hunk.groupValues[4].toIntOrNull() ?: 1
            }
            text.startsWith("diff ") || (!inHunk && FILE_HEADER.containsMatchIn(text)) -> {
                type = DiffRowType.FILE
                oldRemaining = 0
                newRemaining = 0
            }
            text.startsWith("@@") -> {
                // Incomplete streaming headers must not inherit the numbers.
                type = DiffRowType.HUNK
                oldRemaining = 0
                newRemaining = 0
            }
            text.startsWith("\\") -> type = DiffRowType.META
            else -> {
                if (text.startsWith("+")) type = DiffRowType.ADDITION
                if (text.startsWith("-")) type = DiffRowType.DELETION
                if (text.isNotEmpty() && (text[0] == '+' || text[0] == '-' || text[0] == ' ')) {
                    prefix = text[0].toString()
                    content = text.substring(1)
                }
                if (inHunk && (prefix.isNotEmpty() || text.isEmpty())) {
                    if (type != DiffRowType.ADDITION && oldRemaining > 0) {
                        oldNum = oldNumber
                        oldNumber++
                        oldRemaining--
                    }
                    if (type != DiffRowType.DELETION && newRemaining > 0) {
                        newNum = newNumber
                        newNumber++
                        newRemaining--
                    }
                }
            }
        }
        rows.add(DiffRow(type, prefix, content, oldNum, newNum, listOf(DiffSegment(content, false))))
    }

    // Pairing pass (diff.ts:73-81): consecutive deletion/addition runs of the
    // SAME length get their middle changed segments emphasized.
    var i = 0
    while (i < rows.size) {
        val removed = ArrayList<DiffRow>()
        val added = ArrayList<DiffRow>()
        while (i < rows.size &&
            (rows[i].type == DiffRowType.DELETION || rows[i].type == DiffRowType.ADDITION)
        ) {
            val row = rows[i]
            i++
            if (row.type == DiffRowType.DELETION) removed.add(row) else added.add(row)
        }
        if (removed.isNotEmpty() && removed.size == added.size) {
            removed.forEachIndexed { index, oldRow -> emphasizePair(oldRow, added[index]) }
        }
        i++
    }
    return rows
}

/**
 * emphasizePair (diff.ts:84-109): trim the shared prefix/suffix of a paired
 * deletion/addition line; the changed middle becomes a highlighted segment.
 * Identical lines and long lines (≥1024 chars) are skipped.
 */
private fun emphasizePair(oldRow: DiffRow, newRow: DiffRow) {
    if (oldRow.content == newRow.content ||
        maxOf(oldRow.content.length, newRow.content.length) >= 1024
    ) {
        return
    }
    val oldText = oldRow.content.toList()
    val newText = newRow.content.toList()
    var start = 0
    while (start < minOf(oldText.size, newText.size) && oldText[start] == newText[start]) start++
    var oldEnd = oldText.size
    var newEnd = newText.size
    while (oldEnd > start && newEnd > start && oldText[oldEnd - 1] == newText[newEnd - 1]) {
        oldEnd--
        newEnd--
    }
    for (pair in listOf(Triple(oldRow, oldText, oldEnd), Triple(newRow, newText, newEnd))) {
        val (row, text, end) = pair
        row.segments = listOf(
            DiffSegment(text.subList(0, start).joinToString(""), false),
            DiffSegment(text.subList(start, end).joinToString(""), true),
            DiffSegment(text.subList(end, text.size).joinToString(""), false),
        ).filter { it.text.isNotEmpty() }
    }
}

// Compact palette (DiffBlock.svelte COMPACT_ROW / COMPACT_CHANGED).
private val GREEN = Color(0xFF22C55E) // green-500
private val RED = Color(0xFFEF4444) // red-500

/**
 * The compact diff block: prefix char + content, GitHub-style tints, changed
 * segments bolded on a stronger tint. Callers bound the height (the web card
 * caps at max-h-80 ≈ 320dp with overflow).
 */
@Composable
internal fun DiffBlock(diff: String, modifier: Modifier = Modifier) {
    val rows = remember(diff) { parseDiffRows(diff) }
    val dark = isSystemInDarkTheme()
    val additionBg = if (dark) GREEN.copy(alpha = 0.10f) else GREEN.copy(alpha = 0.08f)
    val deletionBg = if (dark) RED.copy(alpha = 0.10f) else RED.copy(alpha = 0.07f)
    val additionChangedBg = if (dark) GREEN.copy(alpha = 0.20f) else GREEN.copy(alpha = 0.18f)
    val deletionChangedBg = if (dark) RED.copy(alpha = 0.18f) else RED.copy(alpha = 0.16f)
    val additionText = if (dark) Color(0xFF86EFAC) else Color(0xFF15803D) // green-300/700
    val deletionText = if (dark) Color(0xFFFCA5A5) else Color(0xFFB91C1C) // red-300/700
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(modifier) {
        rows.forEach { row ->
            val rowBg = when (row.type) {
                DiffRowType.ADDITION -> additionBg
                DiffRowType.DELETION -> deletionBg
                else -> Color.Transparent
            }
            val textColor = when (row.type) {
                DiffRowType.ADDITION -> additionText
                DiffRowType.DELETION -> deletionText
                DiffRowType.HUNK, DiffRowType.META -> muted
                else -> MaterialTheme.colorScheme.onSurface
            }
            Row(Modifier.fillMaxWidth().background(rowBg)) {
                if (row.prefix.isNotEmpty()) {
                    Text(
                        row.prefix,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = textColor,
                    )
                }
                val annotated = buildAnnotatedString {
                    for (segment in row.segments) {
                        val style = if (segment.changed) {
                            SpanStyle(
                                background = when (row.type) {
                                    DiffRowType.ADDITION -> additionChangedBg
                                    DiffRowType.DELETION -> deletionChangedBg
                                    else -> Color.Transparent
                                },
                                fontWeight = FontWeight.Bold,
                                color = textColor,
                            )
                        } else {
                            SpanStyle(color = textColor)
                        }
                        withStyle(style) { append(segment.text) }
                    }
                }
                Text(
                    annotated,
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontStyle = if (row.type == DiffRowType.META) FontStyle.Italic else FontStyle.Normal,
                    ),
                )
            }
        }
    }
}