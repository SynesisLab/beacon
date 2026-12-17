package dev.beacon.core.render

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B1 agent-view tests: the jsdiff v9 port (structuredPatch/diffLines/LineDiff
 * torture cases), the reader helpers (str/jsTruthy/plain), and the per-runner
 * view ports (Codex, ACP, Claude/Pi, Open Terminal). Wire proofs in
 * docs/protocol-notes.md §Agent views.
 */
class AgentViewsTest {
    private val json = Json

    private fun item(vararg fields: Pair<String, String>): kotlinx.serialization.json.JsonObject =
        json.parseToJsonElement(
            fields.joinToString(",", "{", "}") { (k, v) -> "\"$k\":$v" },
        ) as kotlinx.serialization.json.JsonObject

    // ── diff engine (dist/diff.js) ──────────────────────────────────────────

    @Test
    fun structuredPatch_emptyInputsYieldNoHunks() {
        assertEquals(emptyList<PatchHunk>(), structuredPatch("", ""))
        // formatHunks always emits the --- / +++ header pair, even with zero
        // hunks (agentViews.ts:33 — parity, the empty edit just shows headers).
        assertEquals("--- a/f.txt\n+++ b/f.txt", patch("f.txt", "", "", true))
    }

    @Test
    fun structuredPatch_identicalTextNoHunks() {
        assertEquals(emptyList<PatchHunk>(), structuredPatch("a\nb\n", "a\nb\n"))
    }

    @Test
    fun structuredPatch_singleLineChange() {
        val hunks = structuredPatch("a\nb\nc\n", "a\nB\nc\n")!!
        assertEquals(1, hunks.size)
        val hunk = hunks[0]
        assertEquals(1, hunk.oldStart)
        assertEquals(3, hunk.oldLines)
        assertEquals(1, hunk.newStart)
        assertEquals(3, hunk.newLines)
        assertEquals(listOf(" a", "-b", "+B", " c"), hunk.lines)
    }

    @Test
    fun structuredPatch_contextThree() {
        // Ten lines, change the middle → 3 lines of context around the hunk.
        val old = (1..10).joinToString("\n") { "line$it" } + "\n"
        val new = (1..10).joinToString("\n") { if (it == 5) "changed" else "line$it" } + "\n"
        val hunk = structuredPatch(old, new)!!.single()
        // Context: lines 2-4 before, lines 6-8 after.
        assertEquals(2, hunk.oldStart)
        assertEquals(7, hunk.oldLines)
        assertEquals(listOf(" line2", " line3", " line4", "-line5", "+changed", " line6", " line7", " line8"), hunk.lines)
    }

    @Test
    fun structuredPatch_crlfLines() {
        // CRLF separators are tokens of their own; a change inside one file
        // still diffs cleanly. The patch lines keep the lone "\r" — the v9
        // cleanup strips only the trailing "\n" (dist/diff.js:2071-2080).
        val hunks = structuredPatch("a\r\nb\r\nc\r\n", "a\r\nB\r\nc\r\n")!!
        val hunk = hunks.single()
        assertEquals(listOf(" a\r", "-b\r", "+B\r", " c\r"), hunk.lines)
    }

    @Test
    fun structuredPatch_mixedLineEndings_noCrash() {
        // Lone \r (old-Mac) is NOT a line separator for the v9 tokenizer —
        // "a\r" and "a\r\n" are different tokens; the diff still resolves.
        val hunks = structuredPatch("a\r\nb\n", "a\r\nB\n")
        assertEquals(1, hunks!!.size)
        assertTrue(hunks[0].lines.any { it == "-b" })
        assertTrue(hunks[0].lines.any { it == "+B" })
    }

    @Test
    fun structuredPatch_unterminatedLastLine() {
        // No trailing newline: the last token keeps none (splitLines parity).
        val hunks = structuredPatch("a\nb", "a\nc")!!
        val lines = hunks.single().lines
        assertTrue(lines.any { it == "-b" })
        assertTrue(lines.any { it == "+c" })
    }

    @Test
    fun structuredPatch_editCapBailsOut() {
        // Past maxEditLength (2000) the walk gives up → null → patch "" (the
        // edit shows without a preview, T3 parity).
        val old = (1..3000).joinToString("\n") { "old$it" } + "\n"
        val new = (1..3000).joinToString("\n") { "new$it" } + "\n"
        assertNull(structuredPatch(old, new))
        assertEquals("", patch("big.txt", old, new, true))
    }

    @Test
    fun patch_numberedAndUnnumbered() {
        val numbered = patch("src/app.kt", "a\nb\n", "a\nB\n", true)
        assertTrue(numbered.startsWith("--- a/src/app.kt\n+++ b/src/app.kt\n@@ -"))
        // Unnumbered: the FIRST hunk carries no @@ header at all; only later
        // hunks get a bare "@@" between them (agentViews.ts:38-40).
        val bare = patch("src/app.kt", "a\nb\n", "a\nB\n", false)
        assertTrue(bare.startsWith("--- a/src/app.kt\n+++ b/src/app.kt\n"))
        assertTrue(!bare.contains("@@ -"))
        assertTrue(bare.contains("+B"))
    }

    @Test
    fun isPatch_detectsHeaderLines() {
        assertTrue(isPatch("--- a/f\n+++ b/f\n@@ -1,1 +1,1 @@\n-a\n+b"))
        assertTrue(isPatch("diff --git a/f b/f\n--- a/f\n+++ b/f\n"))
        assertTrue(isPatch("plain\n--- looks like a diff\n"))
        assertTrue(!isPatch("just output text"))
        assertTrue(!isPatch(""))
    }

    @Test
    fun diffStats_countsPlusMinusLines() {
        val diff = "--- a/f\n+++ b/f\n@@ -1,2 +1,3 @@\n a\n-b\n+B\n+C\n"
        val stats = diffStats(diff)
        assertEquals(2, stats.additions)
        assertEquals(1, stats.deletions)
        assertEquals(DiffStats(0, 0), diffStats("nothing here"))
    }

    // ── readers (agentViews.ts:17-22, 69-106) ───────────────────────────────

    @Test
    fun str_and_jsTruthy_parity() {
        assertEquals("", str(null))
        assertEquals("3", str(JsonPrimitive(3)))
        assertEquals("42", str(JsonPrimitive(42)))
        assertTrue(jsTruthy(JsonPrimitive("x")))
        assertTrue(!jsTruthy(JsonPrimitive("")))
        assertTrue(!jsTruthy(JsonPrimitive(0)))
        // JS truthiness: the STRING "false" is truthy; only boolean false is falsy.
        assertTrue(jsTruthy(JsonPrimitive("false")))
        assertTrue(!jsTruthy(JsonPrimitive(false)))
        assertTrue(jsTruthy(JsonPrimitive("false-ish")))
    }

    @Test
    fun plain_unwrapsOnlyKnownWrappers() {
        assertEquals("Sunny", plain("Sunny"))
        // {"output": ...} → the inner text.
        assertEquals("hello", plain("""{"output":"hello"}"""))
        // Content-parts array → joined text.
        assertEquals("hi there", plain("""[{"type":"input_text","text":"hi there"}]"""))
        // A quoted JSON string unwraps one level.
        assertEquals("plain", plain("\"plain\""))
        // Printed JSON that is NOT a wrapper keeps its shape.
        val printed = """{"value":1}"""
        assertEquals(printed, plain(printed))
        assertEquals("", plain(null))
    }

    // ── Codex app-server (codex.py:164-172) ─────────────────────────────────

    @Test
    fun codex_commandExecution_becomesCommandView() {
        val view = agentView(
            item(
                "type" to "\"function_call\"",
                "name" to "\"exec\"",
                "arguments" to "\"{}\"",
                "provider_data" to
                    """{"type":"commandExecution","command":"npm test","exitCode":0,""" +
                        """"aggregatedOutput":"all tests passed"}""",
            ),
            "all tests passed",
        )!!
        assertEquals(
            AgentView.Command("npm test", "all tests passed", 0),
            view,
        )
    }

    @Test
    fun codex_readOnlyActionBecomesReadView() {
        // No exit code yet + every action is a read → it reads as a read.
        val view = agentView(
            item(
                "name" to "\"exec\"",
                "arguments" to "\"{}\"",
                "provider_data" to
                    """{"type":"commandExecution","command":"cat notes.md",""" +
                        """"commandActions":[{"type":"read","path":"notes.md"}],""" +
                        """"aggregatedOutput":"the notes"}""",
            ),
            "the notes",
        )!!
        assertEquals(AgentView.Read(listOf("notes.md"), "the notes"), view)
    }

    @Test
    fun codex_fileChangeBecomesEditView() {
        val view = agentView(
            item(
                "name" to "\"apply_patch\"",
                "arguments" to "\"{}\"",
                "provider_data" to
                    """{"type":"fileChange","changes":[{"path":"src/app.kt",""" +
                        """"diff":"--- a/src/app.kt\n+++ b/src/app.kt\n@@ -1,1 +1,1 @@\n-a\n+B\n",""" +
                        """"kind":{"type":"update"}}]}""",
            ),
            "ok",
        )!!
        assertEquals(
            AgentView.Edit(
                listOf(
                    DiffFile(
                        "src/app.kt",
                        "--- a/src/app.kt\n+++ b/src/app.kt\n@@ -1,1 +1,1 @@\n-a\n+B\n",
                    ),
                ),
            ),
            view,
        )
    }

    // ── ACP (acp.py:137-153) ────────────────────────────────────────────────

    @Test
    fun acp_executeBecomesCommandView() {
        val view = agentView(
            item(
                "name" to "\"toolu_1\"",
                "arguments" to "\"{}\"",
                "provider_data" to
                    """{"kind":"execute","title":"Shell","rawInput":{"command":"ls -la"}}""",
            ),
            "total 0",
        )!!
        assertEquals(AgentView.Command("ls -la", "total 0", null), view)
    }

    @Test
    fun acp_permissionRequest_unwrapsParamsToolCall() {
        // acp.py:137-146 — the call rides inside params.toolCall.
        val view = agentView(
            item(
                "name" to "\"toolu_2\"",
                "arguments" to "\"{}\"",
                "provider_data" to
                    """{"params":{"toolCall":{"kind":"execute","rawInput":{"command":"pwd"}}}}""",
            ),
            "/home/user",
        )!!
        assertEquals(AgentView.Command("pwd", "/home/user", null), view)
    }

    @Test
    fun acp_diffsBecomesEditView_numberedFromOne() {
        val view = agentView(
            item(
                "name" to "\"toolu_3\"",
                "arguments" to "\"{}\"",
                "provider_data" to
                    """{"kind":"edit","rawInput":{"file_path":"f.kt"},"content":[{"type":"diff",""" +
                        """"path":"f.kt","oldText":"a\nb\n","newText":"a\nB\n"}]}""",
            ),
            "done",
        )!!
        val edit = (view as AgentView.Edit).files.single()
        assertEquals("f.kt", edit.path)
        // Not a snippet edit → oldText taken as whole file → numbered.
        assertTrue(edit.diff.contains("@@ -1,"))
        assertTrue(edit.diff.contains("-b"))
        assertTrue(edit.diff.contains("+B"))
    }

    // ── Claude Code / Pi (claude_code.py:139/150) ───────────────────────────

    @Test
    fun claude_bash_carriesExitCode() {
        val view = agentView(
            item(
                "name" to "\"Bash\"",
                "arguments" to "\"{\\\"command\\\":\\\"npm test\\\"}\"",
                "provider_data" to """{"result":{"details":{"exit_code":1}}}""",
            ),
            "1 test failed",
        )!!
        assertEquals(AgentView.Command("npm test", "1 test failed", 1), view)
    }

    @Test
    fun claude_writeWithStructuredPatch_rendersTheRealPatch() {
        // claude_code.py:150 — the result event REPLACES the call's
        // provider_data; tool_use_result.structuredPatch carries the hunks.
        val view = agentView(
            item(
                "name" to "\"Write\"",
                "arguments" to "\"{\\\"file_path\\\":\\\"f.kt\\\"}\"",
                "provider_data" to
                    """{"tool_use_result":{"filePath":"f.kt","structuredPatch":[{""" +
                        """"oldStart":1,"oldLines":2,"newStart":1,"newLines":2,""" +
                        """"lines":[" a\n","-b\n","+B\n"]}]}}""",
            ),
            "written",
        )!!
        val edit = (view as AgentView.Edit).files.single()
        assertEquals("f.kt", edit.path)
        assertTrue(edit.diff.contains("-b"))
        assertTrue(edit.diff.contains("+B"))
    }

    @Test
    fun claude_editWithoutResult_fallsBackToSnippetPatch() {
        val view = agentView(
            item(
                "name" to "\"Edit\"",
                "arguments" to "\"{\\\"file_path\\\":\\\"f.kt\\\",\\\"old_string\\\":\\\"b\\\",\\\"new_string\\\":\\\"B\\\"}\"",
                "provider_data" to """{"tool_use_result":{}}""",
            ),
            "edited",
        )!!
        val edit = (view as AgentView.Edit).files.single()
        assertEquals("f.kt", edit.path)
        // Snippet → unnumbered patch (no oldText-as-whole-file assumption).
        assertTrue(isPatch(edit.diff))
        assertTrue(edit.diff.contains("+B"))
    }

    @Test
    fun claude_otherFilePathsIgnored() {
        // tool_use_result belongs to THIS file only: a different filePath
        // must not leak its patch in.
        val view = agentView(
            item(
                "name" to "\"Write\"",
                "arguments" to "\"{\\\"file_path\\\":\\\"f.kt\\\",\\\"content\\\":\\\"new\\\"}\"",
                "provider_data" to
                    """{"tool_use_result":{"filePath":"other.kt","structuredPatch":[{""" +
                        """"oldStart":1,"oldLines":1,"newStart":1,"newLines":1,"lines":["-x\n","+y\n"]}]}}""",
            ),
            "written",
        )!!
        val edit = (view as AgentView.Edit).files.single()
        // Falls back to the whole-file add from args.content.
        assertTrue(edit.diff.contains("+new"))
        assertTrue(!edit.diff.contains("+y"))
    }

    @Test
    fun ask_user_neverGetsAView() {
        assertNull(
            agentView(
                item(
                    "name" to "\"ask_user\"",
                    "arguments" to "\"{}\"",
                    "provider_data" to """{"question":"ok?"}""",
                ),
                "yes",
            ),
        )
    }

    // ── Open Terminal (no provider_data — matched by name + result shape) ───

    @Test
    fun terminal_runCommand_becomesCommandView() {
        val view = terminalView(
            item(
                "name" to "\"run_command\"",
                "arguments" to "\"{\\\"command\\\":\\\"ls\\\"}\"",
            ),
            """{"status":"completed","exit_code":0,"output":[{"data":"file.txt"}]}""",
        )!!
        assertEquals(AgentView.Command("ls", "file.txt", 0), view)
    }

    @Test
    fun terminal_runCommand_wrongShape_staysGeneric() {
        // A result without the expected shape keeps the generic card.
        assertNull(
            terminalView(
                item("name" to "\"run_command\"", "arguments" to "\"{\\\"command\\\":\\\"ls\\\"}\""),
                "something else entirely",
            ),
        )
    }

    @Test
    fun terminal_readFile_becomesReadView() {
        val view = terminalView(
            item("name" to "\"read_file\"", "arguments" to "\"{\\\"path\\\":\\\"a.txt\\\"}\""),
            """{"content":"hello","path":"a.txt"}""",
        )!!
        assertEquals(AgentView.Read(listOf("a.txt"), "hello"), view)
    }

    @Test
    fun terminal_listFiles_marksDirectories() {
        val view = terminalView(
            item("name" to "\"list_files\"", "arguments" to "\"{\\\"directory\\\":\\\".\\\"}\""),
            """{"entries":[{"name":"sub","type":"directory"},{"name":"f.txt","type":"file"}]}""",
        )!!
        assertEquals(AgentView.ListDir(".", "sub/\nf.txt"), view)
    }

    @Test
    fun terminal_runProgram_joinsStdoutAndResult() {
        val view = terminalView(
            item("name" to "\"run_program\"", "arguments" to "\"{\\\"code\\\":\\\"print(1)\\\"}\""),
            """{"stdout":"1\n","result":1}""",
        )!!
        assertEquals(AgentView.Program("print(1)", "1\n1", ""), view)
    }

    @Test
    fun terminal_providerDataWins() {
        // terminalView only fires WITHOUT provider_data (agentView already ran).
        assertNull(
            terminalView(
                item(
                    "name" to "\"run_command\"",
                    "arguments" to "\"{\\\"command\\\":\\\"ls\\\"}\"",
                    "provider_data" to """{"type":"commandExecution"}""",
                ),
                """{"status":"completed"}""",
            ),
        )
    }

    // ── name/output helpers ─────────────────────────────────────────────────

    @Test
    fun agentViewName_andOutput() {
        assertEquals(
            "npm test",
            agentViewName(AgentView.Command("npm test\nagain", "out", 0)),
        )
        assertEquals("app.kt", agentViewName(AgentView.Edit(listOf(DiffFile("src/app.kt", "d")))))
        assertEquals("", agentViewOutput(AgentView.Edit(listOf(DiffFile("f", "d")))))
        assertEquals("out", agentViewOutput(AgentView.Command("c", "out", 0)))
        assertEquals("run_program", agentViewName(AgentView.Program("code", "out", "")))
    }
}