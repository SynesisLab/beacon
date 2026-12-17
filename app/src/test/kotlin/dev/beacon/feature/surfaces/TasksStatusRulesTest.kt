package dev.beacon.feature.surfaces

import dev.beacon.core.api.TaskFolderRow
import dev.beacon.core.api.TaskRow
import dev.beacon.core.api.TaskStatusDef
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * B3 status/priority rules (models/tasks.py:34-51). The client mirrors the
 * server's fallback workflow because folder.statuses ships the RAW folder meta
 * list — an empty list means DEFAULT_TASK_STATUSES, never "no valid statuses".
 * Custom folder statuses keep their own names; unknown glyphs humanize instead
 * of crashing (schema velocity — rule 4 in CLAUDE.md).
 */
class TasksStatusRulesTest {

    private fun task(
        status: String,
        folderStatuses: List<TaskStatusDef> = emptyList(),
    ) = TaskRow(
        id = "t-1",
        title = "x",
        status = status,
        folder = TaskFolderRow(id = "f-1", name = "Work", statuses = folderStatuses),
    )

    // ── Glyph resolution ────────────────────────────────────────────────────

    @Test
    fun `glyph follows the folder mapping when the status is defined`() {
        val t = task(
            "st-9",
            listOf(TaskStatusDef(id = "st-9", name = "Review", glyph = "waiting")),
        )
        assertEquals("waiting", taskStatusGlyph(t))
    }

    @Test
    fun `glyph falls back to the raw status id for unknown statuses`() {
        assertEquals("st-9", taskStatusGlyph(task("st-9")))
        assertEquals("done", taskStatusGlyph(task("done")))
    }

    // ── Label resolution ────────────────────────────────────────────────────

    @Test
    fun `label uses the folder status name when present`() {
        val t = task(
            "st-9",
            listOf(TaskStatusDef(id = "st-9", name = "Review", glyph = "waiting")),
        )
        assertEquals("Review", taskStatusLabel(t))
    }

    @Test
    fun `blank folder status name humanizes the glyph`() {
        val t = task(
            "st-9",
            listOf(TaskStatusDef(id = "st-9", name = "  ", glyph = "in_progress")),
        )
        assertEquals("In progress", taskStatusLabel(t))
    }

    @Test
    fun `glyph vocabulary maps the five server defaults`() {
        assertEquals("Backlog", taskStatusLabel(task("backlog")))
        assertEquals("To do", taskStatusLabel(task("todo")))
        assertEquals("In progress", taskStatusLabel(task("in_progress")))
        assertEquals("Done", taskStatusLabel(task("done")))
        assertEquals("Canceled", taskStatusLabel(task("canceled")))
    }

    @Test
    fun `the waiting glyph is labeled too (STARTED_GLYPHS includes it)`() {
        // models/tasks.py:39 — ('in_progress', 'waiting') both start work.
        assertEquals("Waiting", taskStatusLabel(task("waiting")))
    }

    @Test
    fun `unknown custom statuses humanize instead of crashing`() {
        assertEquals("Stuck Review", taskStatusLabel(task("stuck-review")))
        assertEquals("Blocked On Vendor", taskStatusLabel(task("blocked_on_vendor")))
    }

    @Test
    fun `humanizeStatus title-cases and separates words`() {
        assertEquals("In Progress", humanizeStatus("in_progress"))
        assertEquals("A", humanizeStatus("a"))
        assertEquals("", humanizeStatus(""))
    }

    // ── The mirrored default workflow ───────────────────────────────────────

    @Test
    fun `default workflow mirrors DEFAULT_TASK_STATUSES exactly`() {
        // models/tasks.py:44-51 — id/name/glyph/color in server order.
        assertEquals(
            listOf(
                TaskStatusDef("backlog", "Backlog", "backlog", "gray"),
                TaskStatusDef("todo", "To do", "todo", "gray"),
                TaskStatusDef("in_progress", "In progress", "in_progress", "amber"),
                TaskStatusDef("done", "Done", "done", "violet"),
                TaskStatusDef("canceled", "Canceled", "canceled", "gray"),
            ),
            DEFAULT_TASK_STATUSES,
        )
    }

    @Test
    fun `priority vocabulary is the folder scale, most urgent first`() {
        // models/tasks.py:34 — TASK_PRIORITIES.
        assertEquals(listOf("urgent", "high", "medium", "low"), TASK_PRIORITIES)
    }
}