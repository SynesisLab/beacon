package dev.beacon.core.render

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * B1 agent tool views — a port of the web's agentViews.ts (open-webui
 * src/lib/components/chat/Messages/agentViews.ts) + the jsdiff v9 line-diff
 * engine it builds on (package.json:113 pins "diff": "^9.0.0"; algorithm
 * ported from dist/diff.js structuredPatch/diffLines/LineDiff).
 *
 * Wire contract (docs/protocol-notes.md §Agent views): terminal-agent
 * runners (Claude Code, Codex, ACP, Pi) keep each tool's own event in the
 * function_call item's `provider_data` (utils/agents/output.py:159-182 sets
 * it; codex.py:172, claude_code.py:139/150, acp.py:144/153). OWUI's own
 * Open Terminal tools match by name + result shape (terminalView below).
 * A null view means the generic [ChatPart.ToolCall] card stands — hide,
 * don't crash.
 */

/** The structured view kinds (agentViews.ts:6-14). */
sealed interface AgentView {
    data class Command(val command: String, val output: String, val exitCode: Int?) : AgentView
    data class Edit(val files: List<DiffFile>) : AgentView
    data class Read(val paths: List<String>, val output: String) : AgentView
    data class Search(val query: String, val output: String) : AgentView
    data class ListDir(val path: String, val output: String) : AgentView
    data class Web(val query: String, val output: String) : AgentView
    data class Fetch(val url: String, val output: String) : AgentView
    data class Program(val code: String, val output: String, val error: String) : AgentView
}

data class DiffFile(val path: String, val diff: String)

// ── tiny readers (agentViews.ts:17-22) ──────────────────────────────────────

/** obj(): object-or-empty. JsonNull reads as absent (JS ?? semantics). */
private fun obj(v: JsonElement?): JsonObject =
    (v as? JsonObject)?.takeUnless { v == JsonNull } ?: JsonObject(emptyMap())

/** list(): array-of-objects (agentViews.ts:20). */
private fun list(v: JsonElement?): List<JsonObject> =
    ((v as? JsonArray)?.takeUnless { v == JsonNull }?.toList())
        ?.map { it as? JsonObject ?: JsonObject(emptyMap()) }
        .orEmpty()

/** str(): null → "", primitives → their content (agentViews.ts:21). */
internal fun str(v: JsonElement?): String = when (v) {
    null -> ""
    is JsonNull -> ""
    is JsonPrimitive -> v.content
    is JsonArray -> v.joinToString(",") { str(it) }
    is JsonObject -> "[object Object]"
}

/** ?? chain: first non-nullish element (JsonNull counts as nullish). */
private fun coalesce(vararg vs: JsonElement?): JsonElement? = vs.firstOrNull { it != null && it != JsonNull }

/** JS truthiness for JSON values: null/""/false/0 are falsy; objects/arrays always truthy. */
internal fun jsTruthy(v: JsonElement?): Boolean = when (v) {
    null -> false
    is JsonNull -> false
    is JsonPrimitive -> when {
        v.isString -> v.content.isNotEmpty()
        v.content == "false" -> false
        else -> v.content.toDoubleOrNull()?.let { it != 0.0 } ?: true
    }
    else -> true
}

private fun isNull(v: JsonElement?): Boolean = v == null || v == JsonNull

/** exitCode(): number-or-null (agentViews.ts:22). */
private fun exitCodeOf(v: JsonElement?): Int? =
    (v as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()

/** Bounds the diff work on large files (agentViews.ts:25); past it the edit
 *  shows without a preview, like T3. */
internal const val MAX_EDIT_LENGTH = 2000

private val RESULT_KEYS = listOf("output", "stdout", "content", "formatted_output")

/**
 * Tool results arrive as text, content blocks or result objects, depending
 * on the agent. Only those wrappers are unwrapped, so a command that prints
 * JSON keeps its output as printed (agentViews.ts:69-106 `plain`).
 *
 * The web calls plain() on the RESULT TEXT (a string); this string entry is
 * that path. [plainJson] handles the non-string values (ACP rawOutput).
 */
internal fun plain(value: String?): String = plainJson(value?.let { JsonPrimitive(it) })

/** plain() over a parsed JSON value (agentViews.ts:69-106). */
internal fun plainJson(value: JsonElement?): String {
    if (value == null || value == JsonNull) return ""
    if (value is JsonPrimitive) {
        if (!value.isString) return value.content
        val text = value.content
        // /^\s*[[{"]/ — only JSON-looking text is re-parsed.
        if (!text.startsWith("[") && !text.startsWith("{") && !text.startsWith("\"") &&
            !text.trimStart().let { it.startsWith("[") || it.startsWith("{") || it.startsWith("\"") }
        ) {
            return text
        }
        val parsed = runCatching { Json.parseToJsonElement(text) }.getOrNull() ?: return text
        val wrapped = (parsed is JsonPrimitive && parsed.isString) ||
            (parsed is JsonArray && parsed.all { block -> block is JsonObject && "type" in block }) ||
            (parsed is JsonObject && RESULT_KEYS.any { it in parsed })
        return if (wrapped) plainJson(parsed) else text
    }
    if (value is JsonArray) {
        return value.joinToString("\n") { block ->
            if (block is JsonPrimitive && block.isString) return@joinToString block.content
            val part = block as? JsonObject ?: JsonObject(emptyMap())
            val text = (part["text"] as? JsonPrimitive)?.content
            if (text != null) return@joinToString text
            val content = part["content"] as? JsonObject
            (content?.get("text") as? JsonPrimitive)?.content.orEmpty()
        }
    }
    if (value is JsonObject) {
        val key = RESULT_KEYS.firstOrNull { value[it] != null }
        return if (key != null) plainJson(value[key]) else prettyJson(value)
    }
    return value.toString()
}

/** JSON.stringify(value, null, 2) parity. */
internal fun prettyJson(value: JsonElement): String {
    val sb = StringBuilder()
    writePretty(value, sb, 0)
    return sb.toString()
}

private fun writePretty(value: JsonElement, sb: StringBuilder, depth: Int) {
    val pad = "  ".repeat(depth)
    val padInner = "  ".repeat(depth + 1)
    when (value) {
        is JsonObject -> {
            sb.append("{")
            if (value.isEmpty()) {
                sb.append("}")
                return
            }
            value.entries.forEachIndexed { index, (key, child) ->
                if (index > 0) sb.append(",")
                sb.append("\n").append(padInner).append(quoteJson(key)).append(": ")
                writePretty(child, sb, depth + 1)
            }
            sb.append("\n").append(pad).append("}")
        }
        is JsonArray -> {
            sb.append("[")
            if (value.isEmpty()) {
                sb.append("]")
                return
            }
            value.forEachIndexed { index, child ->
                if (index > 0) sb.append(",")
                sb.append("\n").append(padInner)
                writePretty(child, sb, depth + 1)
            }
            sb.append("\n").append(pad).append("]")
        }
        is JsonPrimitive -> sb.append(if (value.isString) quoteJson(value.content) else value.content)
        else -> sb.append(value.toString())
    }
}

private fun quoteJson(s: String): String {
    val sb = StringBuilder("\"")
    for (c in s) {
        when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (c < ' ') sb.append("\\u").append(c.code.toString(16).padStart(4, '0')) else sb.append(c)
        }
    }
    sb.append("\"")
    return sb.toString()
}

// ── the jsdiff v9 port (structuredPatch over LineDiff) ─────────────────────

private class DiffComponent(var count: Int, val added: Boolean, val removed: Boolean) {
    var prev: DiffComponent? = null
    var value: String = ""
}

private class DiffPath(var oldPos: Int, var lastComponent: DiffComponent?)

private fun addToPath(path: DiffPath, added: Boolean, removed: Boolean, oldPosInc: Int): DiffPath {
    val last = path.lastComponent
    return if (last != null && last.added == added && last.removed == removed) {
        // Continuation: replace the tail component with a longer one chained
        // past it (dist/diff.js addToPath: `previousComponent: last.previousComponent`).
        DiffPath(path.oldPos + oldPosInc, DiffComponent(last.count + 1, added, removed).also { it.prev = last.prev })
    } else {
        DiffPath(path.oldPos + oldPosInc, DiffComponent(1, added, removed).also { it.prev = last })
    }
}

private fun extractCommon(
    basePath: DiffPath,
    newTokens: List<String>,
    oldTokens: List<String>,
    diagonalPath: Int,
): Int {
    val newLen = newTokens.size
    val oldLen = oldTokens.size
    var oldPos = basePath.oldPos
    var newPos = oldPos - diagonalPath
    var commonCount = 0
    while (newPos + 1 < newLen && oldPos + 1 < oldLen && oldTokens[oldPos + 1] == newTokens[newPos + 1]) {
        newPos++
        oldPos++
        commonCount++
    }
    if (commonCount > 0) {
        basePath.lastComponent = DiffComponent(commonCount, added = false, removed = false).also { it.prev = basePath.lastComponent }
    }
    basePath.oldPos = oldPos
    return newPos
}

private fun buildValues(
    lastComponent: DiffComponent?,
    newTokens: List<String>,
    oldTokens: List<String>,
): List<DiffComponent> {
    val components = ArrayList<DiffComponent>()
    var next = lastComponent
    while (next != null) {
        components.add(next)
        next = next.prev
    }
    components.reverse()
    var newPos = 0
    var oldPos = 0
    for (component in components) {
        if (!component.removed) {
            component.value = newTokens.subList(newPos, minOf(newPos + component.count, newTokens.size)).joinToString("")
            newPos += component.count
            if (!component.added) oldPos += component.count
        } else {
            component.value = oldTokens.subList(oldPos, minOf(oldPos + component.count, oldTokens.size)).joinToString("")
            oldPos += component.count
        }
    }
    return components
}

/**
 * LineDiff.tokenize (dist/diff.js:789-817): split on /(\n|\r\n)/ keeping the
 * separators as their own pieces, drop the final empty token (a trailing
 * newline), then merge content + separator into single tokens; removeEmpty
 * strips any empty token. The last line keeps NO trailing newline when the
 * text does not end with one.
 */
private fun tokenizeLines(value: String): List<String> {
    if (value.isEmpty()) return emptyList()
    val pieces = ArrayList<String>()
    val buf = StringBuilder()
    var i = 0
    while (i < value.length) {
        val c = value[i]
        if (c == '\n') {
            pieces.add(buf.toString()); buf.setLength(0); pieces.add("\n"); i++
        } else if (c == '\r' && i + 1 < value.length && value[i + 1] == '\n') {
            pieces.add(buf.toString()); buf.setLength(0); pieces.add("\r\n"); i += 2
        } else {
            buf.append(c); i++
        }
    }
    if (buf.isNotEmpty()) pieces.add(buf.toString())
    // Ignore the final empty token (the string ended with a newline).
    if (pieces.isNotEmpty() && pieces.last().isEmpty()) pieces.removeAt(pieces.lastIndex)
    // Merge the content and line separators into single tokens.
    val tokens = ArrayList<String>(pieces.size / 2 + 1)
    for (index in pieces.indices) {
        if (index % 2 == 1) {
            tokens[tokens.lastIndex] += pieces[index]
        } else {
            tokens.add(pieces[index])
        }
    }
    return tokens.filter { it.isNotEmpty() }
}

/** diffLines + the Myers walk (dist/diff.js diffWithOptionsObj). Null past
 *  maxEditLength — structuredPatch then yields no diff (agentViews.patch ''). */
private fun diffLinesTokens(
    oldTokens: List<String>,
    newTokens: List<String>,
    maxEditLength: Int?,
): List<DiffComponent>? {
    val oldLen = oldTokens.size
    val newLen = newTokens.size
    var editLength = 1
    var maxEdit = newLen + oldLen
    if (maxEditLength != null) maxEdit = minOf(maxEdit, maxEditLength)
    val bestPath = HashMap<Int, DiffPath?>()
    bestPath[0] = DiffPath(oldPos = -1, lastComponent = null)
    var newPos = extractCommon(bestPath[0]!!, newTokens, oldTokens, 0)
    if (bestPath[0]!!.oldPos + 1 >= oldLen && newPos + 1 >= newLen) {
        return buildValues(bestPath[0]!!.lastComponent, newTokens, oldTokens)
    }
    var minDiagonalToConsider = Int.MIN_VALUE // -Infinity
    var maxDiagonalToConsider = Int.MAX_VALUE // +Infinity
    while (editLength <= maxEdit) {
        var diagonalPath = maxOf(minDiagonalToConsider, -editLength)
        val endDiagonal = minOf(maxDiagonalToConsider, editLength)
        while (diagonalPath <= endDiagonal) {
            val removePath = bestPath[diagonalPath - 1]
            val addPath = bestPath[diagonalPath + 1]
            if (removePath != null) bestPath[diagonalPath - 1] = null
            var canAdd = false
            if (addPath != null) {
                // What newPos will be after an insertion.
                val addPathNewPos = addPath.oldPos - diagonalPath
                canAdd = addPathNewPos in 0 until newLen
            }
            val canRemove = removePath != null && removePath.oldPos + 1 < oldLen
            if (!canAdd && !canRemove) {
                // Terminal → prune.
                bestPath[diagonalPath] = null
                diagonalPath += 2
                continue
            }
            // Select the prior path whose old-string position is farthest from
            // the origin and does not pass the bounds of the diff graph.
            val basePath = if (!canRemove || (canAdd && removePath!!.oldPos < addPath!!.oldPos)) {
                addToPath(addPath!!, added = true, removed = false, oldPosInc = 0)
            } else {
                addToPath(removePath!!, added = false, removed = true, oldPosInc = 1)
            }
            newPos = extractCommon(basePath, newTokens, oldTokens, diagonalPath)
            if (basePath.oldPos + 1 >= oldLen && newPos + 1 >= newLen) {
                return buildValues(basePath.lastComponent, newTokens, oldTokens)
            } else {
                bestPath[diagonalPath] = basePath
                if (basePath.oldPos + 1 >= oldLen) {
                    maxDiagonalToConsider = minOf(maxDiagonalToConsider, diagonalPath - 1)
                }
                if (newPos + 1 >= newLen) {
                    minDiagonalToConsider = maxOf(minDiagonalToConsider, diagonalPath + 1)
                }
            }
            diagonalPath += 2
        }
        editLength++
    }
    return null
}

data class PatchHunk(
    val oldStart: Int,
    val oldLines: Int,
    val newStart: Int,
    val newLines: Int,
    val lines: MutableList<String>,
)

/** splitLines (dist/diff.js:2214): lines with trailing '\n' restored; the
 *  unterminated last line loses its phantom newline. */
private fun splitLines(text: String): List<String> {
    val hasTrailingNl = text.endsWith("\n")
    val result = text.split("\n").map { it + "\n" }.toMutableList()
    if (hasTrailingNl) {
        result.removeAt(result.lastIndex)
    } else {
        val last = result.removeAt(result.lastIndex)
        result.add(last.substring(0, maxOf(last.length - 1, 0)))
    }
    return result
}

/** structuredPatch(oldStr, newStr, {context:3, maxEditLength:2000}) — the
 *  diffLinesResultToPatch walk (dist/diff.js:1993-2085). Null past the edit
 *  cap, exactly like the js library. */
internal fun structuredPatch(oldStr: String, newStr: String): List<PatchHunk>? {
    val context = 3
    val oldTokens = tokenizeLines(oldStr)
    val newTokens = tokenizeLines(newStr)
    val diff = diffLinesTokens(oldTokens, newTokens, MAX_EDIT_LENGTH) ?: return null
    // diff.push({value:'', lines:[]}) — the cleanup sentinel (dist/diff.js:2000).
    val parts: List<DiffComponent?> = diff + null

    fun contextLines(lines: List<String>) = lines.map { " $it" }

    val hunks = ArrayList<PatchHunk>()
    var oldRangeStart = 0
    var newRangeStart = 0
    var curRange = ArrayList<String>()
    var oldLine = 1
    var newLine = 1
    for (i in parts.indices) {
        val current = parts[i]
        val lines = current?.value?.let { splitLines(it) } ?: emptyList()
        val added = current?.added == true
        val removed = current != null && current.removed
        if (added || removed) {
            if (oldRangeStart == 0) {
                // Start with the previous component's trailing context.
                val prev = if (i > 0) parts[i - 1] else null
                oldRangeStart = oldLine
                newRangeStart = newLine
                if (prev != null) {
                    val prevLines = prev.value?.let { splitLines(it) } ?: emptyList()
                    curRange = ArrayList(
                        if (context > 0) contextLines(prevLines.takeLast(context)) else emptyList(),
                    )
                    oldRangeStart -= curRange.size
                    newRangeStart -= curRange.size
                }
            }
            for (line in lines) curRange.add((if (added) "+" else "-") + line)
            if (added) newLine += lines.size else oldLine += lines.size
        } else {
            if (oldRangeStart != 0) {
                if (lines.size <= context * 2 && i < parts.size - 2) {
                    // Overlapping: fold the context into the open range.
                    for (line in contextLines(lines)) curRange.add(line)
                } else {
                    val contextSize = minOf(lines.size, context)
                    for (line in contextLines(lines.take(contextSize))) curRange.add(line)
                    hunks.add(
                        PatchHunk(
                            oldStart = oldRangeStart,
                            oldLines = oldLine - oldRangeStart + contextSize,
                            newStart = newRangeStart,
                            newLines = newLine - newRangeStart + contextSize,
                            lines = curRange.toMutableList(),
                        ),
                    )
                    oldRangeStart = 0
                    newRangeStart = 0
                    curRange = ArrayList()
                }
            }
            oldLine += lines.size
            newLine += lines.size
        }
    }

    // Step 2 (dist/diff.js:2071-2080): strip trailing '\n' from each line;
    // an unterminated line would get a "\ No newline at end of file" marker —
    // formatHunks filters those markers anyway, so the line simply keeps no
    // trailing newline here.
    for (hunk in hunks) {
        for (index in hunk.lines.indices) {
            val line = hunk.lines[index]
            if (line.endsWith("\n")) {
                hunk.lines[index] = line.substring(0, line.length - 1)
            }
        }
    }
    return hunks
}

// ── agentViews.ts ports ─────────────────────────────────────────────────────

private val headerRegex = Regex("(?m)^(diff |--- |@@ )")

internal fun isPatch(text: String): Boolean = headerRegex.containsMatchIn(text)

/** formatHunks (agentViews.ts:31-46): `@@ -a,b +c,d @@` headers give a diff
 *  its line numbers; unnumbered hunks keep a bare `@@` between them. */
internal fun formatHunks(path: String, hunks: List<PatchHunk>, numbered: Boolean = true): String {
    val out = StringBuilder("--- a/").append(path).append('\n').append("+++ b/").append(path)
    hunks.forEachIndexed { index, hunk ->
        if (numbered) {
            out.append("\n@@ -").append(hunk.oldStart).append(',').append(hunk.oldLines)
                .append(" +").append(hunk.newStart).append(',').append(hunk.newLines).append(" @@")
        } else if (index > 0) {
            out.append("\n@@")
        }
        // '\\' markers (no-newline) are filtered — they carry no display value.
        hunk.lines.filter { !it.startsWith("\\") }.forEach { out.append('\n').append(it) }
    }
    return out.toString()
}

/** patch() (agentViews.ts:50-56): diff two texts into hunks with 3 lines of
 *  context; null past the edit cap → empty string (no preview). */
internal fun patch(path: String, oldText: String, newText: String, numbered: Boolean): String {
    val result = structuredPatch(oldText, newText) ?: return ""
    return formatHunks(path, result, numbered)
}

/** parseObject (agentViews.ts:276-281): JSON.parse the result TEXT. */
private fun parseObjectText(text: String): JsonObject =
    if (text.isBlank()) JsonObject(emptyMap())
    else runCatching { Json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: JsonObject(emptyMap())

private fun parseArguments(argsRaw: String?): JsonObject {
    if (argsRaw.isNullOrBlank()) return JsonObject(emptyMap())
    return runCatching { Json.parseToJsonElement(argsRaw) }.getOrNull() as? JsonObject ?: JsonObject(emptyMap())
}

/** structuredPatch hunk objects from the wire (Claude tool_use_result). */
private fun patchHunkOf(o: JsonObject): PatchHunk = PatchHunk(
    oldStart = str(o["oldStart"]).toIntOrNull() ?: 0,
    oldLines = str(o["oldLines"]).toIntOrNull() ?: 0,
    newStart = str(o["newStart"]).toIntOrNull() ?: 0,
    newLines = str(o["newLines"]).toIntOrNull() ?: 0,
    lines = (o["lines"] as? JsonArray)?.map { str(it) }?.toMutableList() ?: mutableListOf(),
)

/** Antigravity replaces bare snippets (agentViews.ts:62-65). */
private fun isSnippetEdit(rawInput: JsonObject): Boolean =
    listOf("TargetContent", "target_content", "ReplacementChunks", "replacement_chunks").any { it in rawInput }

/** codexFile (agentViews.ts:108-117). */
private fun codexFile(change: JsonObject): DiffFile {
    val path = str(change["path"])
    val diff = str(change["diff"])
    if (isPatch(diff)) return DiffFile(path, diff)
    val kindType = str(obj(change["kind"])["type"])
    return if (kindType == "delete") {
        DiffFile(path, patch(path, diff, "", true))
    } else {
        DiffFile(path, patch(path, "", diff, true))
    }
}

/** editFile (agentViews.ts:119-128): snippets → numbered only when oldText
 *  is absent (`!oldText` — a pure insertion reads as a whole-file add). */
private fun editFile(path: String, edits: List<JsonObject>): String =
    edits.map { edit ->
        val oldText = str(coalesce(edit["old_string"], edit["oldText"]))
        patch(path, oldText, str(coalesce(edit["new_string"], edit["newText"])), oldText.isEmpty())
    }.filter { it.isNotEmpty() }.joinToString("\n")

/**
 * agentView (agentViews.ts:130-273): the terminal-agent port. Only fires for
 * function_call items whose provider_data (or native) is a non-empty object.
 * `result` is the tool's result TEXT (getToolResultText parity).
 */
internal fun agentView(item: JsonObject, result: String): AgentView? {
    val data = obj(coalesce(item["provider_data"], item["native"]))
    if (data.isEmpty()) return null
    val name = str(item["name"])
    if (name == "ask_user") return null
    val args = parseArguments((item["arguments"] as? JsonPrimitive)?.content)

    // Codex app-server items (codex.py:164-172 rows item/started, item/completed).
    if (str(data["type"]) == "commandExecution") {
        // Codex parses what a command does; a command that only reads, lists
        // or searches reads as that (no exit code yet → commandActions decide).
        val actions = list(data["commandActions"])
        val aggregated = coalesce(data["aggregatedOutput"])
        val output = if (aggregated != null) str(aggregated) else plain(result)
        val only = { type: String -> actions.isNotEmpty() && actions.all { str(it["type"]) == type } }
        if (!jsTruthy(data["exitCode"])) {
            if (only("read")) return AgentView.Read(actions.map { str(it["path"]) }, output)
            if (only("listFiles")) return AgentView.ListDir(str(actions[0]["path"]).ifEmpty { "." }, output)
            if (only("search") && actions.size == 1) {
                return AgentView.Search(str(coalesce(actions[0]["query"], actions[0]["command"])), output)
            }
        }
        return AgentView.Command(str(data["command"]), output, exitCodeOf(data["exitCode"]))
    }
    if (str(data["type"]) == "fileChange") {
        return AgentView.Edit(list(data["changes"]).map { codexFile(it) })
    }
    if (str(data["type"]) == "webSearch") {
        return AgentView.Web(str(data["query"]), "")
    }

    // ACP tool calls; permission requests carry the call in params.toolCall
    // (acp.py:137-146). Like T3, oldText/newText are taken as whole files,
    // so lines are numbered from 1, except for agents known to send snippets.
    val requested = obj(obj(data["params"])["toolCall"])
    val call = if (requested.isNotEmpty()) requested else data
    val diffs = list(call["content"]).filter { str(it["type"]) == "diff" }
    if (diffs.isNotEmpty()) {
        val snippets = isSnippetEdit(obj(call["rawInput"]))
        return AgentView.Edit(
            diffs.map { part ->
                val path = str(part["path"])
                DiffFile(path, patch(path, str(part["oldText"]), str(part["newText"]), !snippets || isNull(part["oldText"])))
            },
        )
    }
    val input = obj(call["rawInput"])
    val callOutput = plainJson(coalesce(call["rawOutput"], JsonPrimitive(result)))
    when (str(call["kind"])) {
        "execute" -> {
            return AgentView.Command(str(coalesce(input["command"], args["command"], call["title"])), callOutput, null)
        }
        "read" -> {
            val located = list(call["locations"]).map { str(it["path"]) }
            val inputPath = str(coalesce(input["path"], input["file_path"], input["abs_path"], input["AbsolutePath"]))
            val paths = if (located.isNotEmpty()) located else if (inputPath.isNotEmpty()) listOf(inputPath) else emptyList()
            return if (paths.isNotEmpty()) AgentView.Read(paths, callOutput) else null
        }
        "search" -> {
            val query = str(coalesce(input["pattern"], input["query"], input["Query"], input["Pattern"], call["title"]))
            return AgentView.Search(query, callOutput)
        }
        "fetch" -> {
            return if (jsTruthy(input["url"]) || jsTruthy(input["Url"])) {
                AgentView.Fetch(str(coalesce(input["url"], input["Url"])), callOutput)
            } else {
                AgentView.Web(str(coalesce(input["query"], input["Query"], call["title"])), callOutput)
            }
        }
    }

    // Claude Code and Pi, read from the call's arguments: Claude's result
    // event replaces its call (claude_code.py:143-152 — provider_data becomes
    // the whole message; its tool_use_result carries structuredPatch). Once
    // an edit finishes, both report the real patch (Pi: result.details.patch).
    val path = str(coalesce(args["file_path"], args["path"]))
    // Claude's event is its whole user message; its tool_use_result belongs
    // to this file only.
    val toolUseResult = obj(data["tool_use_result"])
    val filePath = toolUseResult["filePath"]
    val hunkObjs = if (isNull(filePath) || str(filePath) == path) {
        list(toolUseResult["structuredPatch"])
    } else {
        emptyList()
    }
    val piPatch = str(obj(obj(data["result"])["details"])["patch"])
    val finished: DiffFile? = when {
        hunkObjs.isNotEmpty() -> DiffFile(path, formatHunks(path, hunkObjs.map { patchHunkOf(it) }))
        isPatch(piPatch) -> DiffFile(path, piPatch)
        else -> null
    }
    val output = plain(result)
    when (name) {
        "Read", "read", "NotebookRead" -> {
            val notebookPath = str(args["notebook_path"])
            return if (path.isNotEmpty() || notebookPath.isNotEmpty()) {
                AgentView.Read(listOf(path.ifEmpty { notebookPath }), output)
            } else {
                null
            }
        }
        "Grep", "grep", "Glob", "find" -> return AgentView.Search(str(args["pattern"]), output)
        "LS", "ls" -> return AgentView.ListDir(path.ifEmpty { "." }, output)
        "WebSearch" -> return AgentView.Web(str(args["query"]), output)
        "WebFetch" -> return AgentView.Fetch(str(args["url"]), output)
        "Bash", "bash" -> {
            val details = obj(data["result"])
            val exit = exitCodeOf(coalesce(obj(details["details"])["exit_code"], details["exit_code"]))
            return AgentView.Command(str(args["command"]), output, exit)
        }
        "Edit" -> return AgentView.Edit(listOf(finished ?: DiffFile(path, editFile(path, listOf(args)))))
        "MultiEdit", "edit" ->
            return AgentView.Edit(listOf(finished ?: DiffFile(path, editFile(path, list(args["edits"])))))
        "Write", "write" ->
            return AgentView.Edit(
                listOf(finished ?: DiffFile(path, patch(path, "", str(args["content"]), true))),
            )
    }
    return null
}

/**
 * terminalView (agentViews.ts:290-398): Open WebUI's own Open Terminal tools
 * and run_program, by name. Each finished result must have the shape they
 * return (`shaped`), so a different tool with the same name keeps the
 * generic card. Only for calls WITHOUT provider_data/native.
 */
internal fun terminalView(item: JsonObject, result: String): AgentView? {
    if (jsTruthy(item["provider_data"]) || jsTruthy(item["native"])) return null
    val args = parseArguments((item["arguments"] as? JsonPrimitive)?.content)
    val data = parseObjectText(result)
    val resultEmpty = result.isEmpty()
    fun shaped(vararg keys: String) = resultEmpty || keys.any { it in data }
    val path = str(args["path"])
    val pathOf = { entry: JsonObject ->
        str(coalesce(entry["relative_path"], entry["path"], entry["name"], entry["file"]))
    }
    // lines() (agentViews.ts:284-285): map → filter(Boolean) → join.
    val linesOf = { entries: List<JsonObject>, line: (JsonObject) -> String ->
        entries.map(line).filter { it.isNotEmpty() }.joinToString("\n")
    }

    when (str(item["name"])) {
        "run_command", "get_process_status" -> {
            // A command still running when the call returns is followed by
            // get_process_status, whose result names the command again.
            val command = str(coalesce(args["command"], data["command"]))
            if (command.isEmpty() || !shaped("status")) return null
            return AgentView.Command(
                command,
                list(data["output"]).joinToString("") { str(it["data"]) },
                exitCodeOf(data["exit_code"]),
            )
        }
        "read_file" -> {
            return if (path.isNotEmpty() && shaped("content", "path")) {
                AgentView.Read(listOf(path), str(data["content"]))
            } else {
                null
            }
        }
        "grep_search" -> {
            val query = str(args["query"])
            if (query.isEmpty() || !shaped("matches")) return null
            return AgentView.Search(
                query,
                linesOf(list(data["matches"])) { match ->
                    val line = match["line"]
                    if (!isNull(line)) "${str(match["file"])}:${str(line)}: ${str(match["content"])}"
                    else str(match["file"])
                },
            )
        }
        "glob_search", "search_files", "match_files" -> {
            val query = str(coalesce(args["pattern"], args["query"]))
            if (query.isEmpty() || !shaped("matches", "results")) return null
            val entries = list(coalesce(data["matches"], data["results"]))
            return AgentView.Search(query, linesOf(entries) { pathOf(it) })
        }
        "list_files" -> {
            if (!shaped("entries")) return null
            return AgentView.ListDir(
                str(args["directory"]).ifEmpty { "." },
                linesOf(list(data["entries"])) { entry ->
                    val entryPath = pathOf(entry)
                    if (str(entry["type"]) == "directory") "$entryPath/" else entryPath
                },
            )
        }
        "write_file" -> {
            if (path.isEmpty() || !shaped("size")) return null
            val finished = str(data["patch"])
            // Without a patch, only a new file's diff is known: its content,
            // numbered from 1 (created === false → no diff at all).
            val createdFalse = (data["created"] as? JsonPrimitive)?.let { !it.isString && it.content == "false" } == true
            val diff = when {
                isPatch(finished) -> finished
                createdFalse -> ""
                else -> patch(path, "", str(args["content"]), true)
            }
            return AgentView.Edit(listOf(DiffFile(path, diff)))
        }
        "run_program" -> {
            val code = str(args["code"])
            if (code.isEmpty() || !shaped("stdout", "error")) return null
            // What the program printed, then what it returned.
            val stdout = str(data["stdout"]).removeSuffix("\n")
            val res = data["result"]
            val resText = when (res) {
                null, is JsonNull -> ""
                is JsonPrimitive -> if (res.isString) res.content else prettyJson(res)
                else -> prettyJson(res)
            }
            val output = listOf(stdout, resText).filter { it.isNotEmpty() }.joinToString("\n")
            return AgentView.Program(code, output, str(coalesce(data["stderr"], data["error"])))
        }
        "replace_file_content" -> {
            if (path.isEmpty() || !shaped("size")) return null
            val finished = str(data["patch"])
            return if (isPatch(finished)) {
                AgentView.Edit(listOf(DiffFile(path, finished)))
            } else {
                AgentView.Edit(
                    listOf(
                        DiffFile(
                            path,
                            editFile(
                                path,
                                list(args["replacements"]).map { chunk ->
                                    buildJsonObject {
                                        put("oldText", JsonPrimitive(str(chunk["target"])))
                                        put("newText", JsonPrimitive(str(chunk["replacement"])))
                                    }
                                },
                            ),
                        ),
                    ),
                )
            }
        }
    }
    return null
}

/** agentView(item, result) ?? terminalView(item, result) — the web's
 *  buildToolCallToken view selection (structuredOutput.ts:262). */
internal fun agentOrTerminalView(item: JsonObject, result: String): AgentView? =
    agentView(item, result) ?: terminalView(item, result)

private fun fileName(path: String): String =
    path.split('/').filter { it.isNotEmpty() }.lastOrNull() ?: path

/** agentViewName (agentViews.ts:402-420). */
internal fun agentViewName(view: AgentView): String = when (view) {
    is AgentView.Command -> view.command.lineSequence().firstOrNull().orEmpty()
    is AgentView.Edit -> view.files.joinToString(", ") { fileName(it.path) }
    is AgentView.Read -> view.paths.joinToString(", ") { fileName(it) }
    is AgentView.Search -> view.query
    is AgentView.Web -> view.query
    is AgentView.ListDir -> view.path
    is AgentView.Fetch -> view.url
    is AgentView.Program -> "run_program"
}

/** agentViewOutput (agentViews.ts:423): edits show their diffs instead. */
internal fun agentViewOutput(view: AgentView): String = when (view) {
    is AgentView.Edit -> ""
    is AgentView.Command -> view.output
    is AgentView.Read -> view.output
    is AgentView.Search -> view.output
    is AgentView.ListDir -> view.output
    is AgentView.Web -> view.output
    is AgentView.Fetch -> view.output
    is AgentView.Program -> view.output
}

data class DiffStats(val additions: Int, val deletions: Int)

/** diffStats (agentViews.ts:425-433): +N/−M for the header chip. */
internal fun diffStats(diff: String): DiffStats {
    var additions = 0
    var deletions = 0
    for (line in diff.split("\n")) {
        when {
            line.startsWith("+") && !line.startsWith("+++ ") -> additions++
            line.startsWith("-") && !line.startsWith("--- ") -> deletions++
        }
    }
    return DiffStats(additions, deletions)
}