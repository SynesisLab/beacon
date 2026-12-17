package dev.beacon.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * B1 internal-row parse tests against the wire shapes the backend writes
 * (subagents.py:988-1024 subagent report, :595-632 process report) and the
 * web parsers they mirror (SubagentResultRow.svelte:17-36,
 * ProcessResultRow.svelte:14-31).
 */
class InternalRowsTest {

    // ── subagent reports ────────────────────────────────────────────────────

    @Test
    fun subagentReport_parsesAllFields() {
        val content =
            "[ASYNC SUBAGENT COMPLETE - del_abc]\n" +
                "A background subagent you dispatched earlier has finished. " +
                "If other sub-agents are still running, reply with one line. " +
                "Otherwise answer in full using every report.\n" +
                "\n" +
                "Title: Research X\n" +
                "Original task: investigate the auth bug\n" +
                "Context provided: repo main\n" +
                "Subagent chat: chat_123\n" +
                "Status: completed   Duration: 3.2s\n" +
                "--- RESULT ---\n" +
                "Root cause: token refresh race."
        val reports = parseSubagentReports(content)
        assertEquals(1, reports.size)
        val report = reports[0]
        // The Title line wins only because an Original task line follows it.
        assertEquals("Research X", report.title)
        assertEquals("chat_123", report.chatId)
        assertEquals("completed", report.status)
        assertEquals("3.2s", report.duration)
        assertEquals("Root cause: token refresh race.", report.result)
    }

    @Test
    fun subagentReport_titleFallsBackToOriginalTask() {
        // No Title line → the original task text is the label.
        val content =
            "[ASYNC SUBAGENT COMPLETE - del_x]\n" +
                "Some preamble\n" +
                "\n" +
                "Original task: fix the flaky test\n" +
                "Subagent chat: c1\n" +
                "Status: completed   Duration: 1.0s\n" +
                "--- RESULT ---\n" +
                "Fixed."
        val report = parseSubagentReports(content).single()
        assertEquals("fix the flaky test", report.title)
        assertEquals("completed", report.status)
    }

    @Test
    fun subagentReport_multipleReportsInOneMessage() {
        // Several that finished together share ONE internal message.
        val content =
            "[ASYNC SUBAGENT COMPLETE - d1]\n" +
                "Title: A\nOriginal task: a\nSubagent chat: c1\n" +
                "Status: completed   Duration: 1.0s\n--- RESULT ---\nFirst.\n" +
                "[ASYNC SUBAGENT COMPLETE - d2]\n" +
                "Title: B\nOriginal task: b\nSubagent chat: c2\n" +
                "Status: interrupted   Duration: 2.0s\n--- RESULT ---\n" +
                "The subagent was interrupted before completing."
        val reports = parseSubagentReports(content)
        assertEquals(2, reports.size)
        assertEquals("A", reports[0].title)
        assertEquals("c1", reports[0].chatId)
        assertEquals("B", reports[1].title)
        assertEquals("c2", reports[1].chatId)
        assertEquals("interrupted", reports[1].status)
    }

    @Test
    fun subagentLabels() {
        assertEquals("Sub-agent finished", subagentLabel("completed"))
        assertEquals("Sub-agent stopped", subagentLabel("interrupted"))
        assertEquals("Sub-agent failed", subagentLabel("failed"))
        assertEquals("Sub-agent failed", subagentLabel(""))
    }

    // ── background process reports ──────────────────────────────────────────

    @Test
    fun processReport_parsesAllFields() {
        val content =
            "[BACKGROUND PROCESS COMPLETE - proc_1]\n" +
                "A command you started earlier has finished.\n" +
                "Command: npm test\n" +
                "Status: completed   Exit code: 1\n" +
                "Log: /tmp/beacon/log.txt\n" +
                "--- OUTPUT ---\n" +
                "1 test failed"
        val reports = parseProcessReports(content)
        assertEquals(1, reports.size)
        val report = reports[0]
        assertEquals("npm test", report.command)
        assertEquals("completed", report.status)
        assertEquals("1", report.exitCode)
        assertEquals("1 test failed", report.output)
    }

    @Test
    fun processReport_zeroExitCodeFinishes() {
        val content =
            "[BACKGROUND PROCESS COMPLETE - proc_2]\n" +
                "A command you started earlier has finished.\n" +
                "Command: echo hi\n" +
                "Status: completed   Exit code: 0\n" +
                "--- OUTPUT ---\n" +
                "hi"
        val report = parseProcessReports(content).single()
        assertEquals("0", report.exitCode)
        assertEquals("Command finished", processLabel(report.status, report.exitCode))
    }

    @Test
    fun processReport_lostConnection() {
        // Status: unknown, no exit code → the command "was lost".
        val content =
            "[BACKGROUND PROCESS COMPLETE - proc_3]\n" +
                "The connection to the machine was lost before this command " +
                "finished. It may still be running; check it with get_process_status.\n" +
                "Command: npm test\n" +
                "Status: unknown\n" +
                "Log: \n" +
                "--- OUTPUT ---\n"
        val report = parseProcessReports(content).single()
        assertEquals("unknown", report.status)
        assertEquals("", report.exitCode)
        assertEquals("", report.output)
        assertEquals("Command lost", processLabel(report.status, report.exitCode))
        assertEquals("Command failed", processLabel("completed", "1"))
    }
}