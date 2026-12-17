package dev.beacon.feature.surfaces

import dev.beacon.core.api.ActivityActorRow
import dev.beacon.core.api.ActivityObjectRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * B2 activity pure rules (docs/protocol-notes.md §Activity). The verb set is
 * the server's own 20 literals (routers/activity.py — grepped quoted
 * literals); unknown verbs fall back to a capitalized tail, never a crash.
 */
class ActivityRulesTest {

    @Test
    fun `verb labels cover the server's literal set`() {
        assertEquals("Replied", activityVerbLabel("chat.replied"))
        assertEquals("Waiting", activityVerbLabel("chat.waiting"))
        assertEquals("Working", activityVerbLabel("chat.working"))
        assertEquals("Wrote", activityVerbLabel("chat.wrote"))
        assertEquals("Created", activityVerbLabel("chat.created"))
        assertEquals("Shared", activityVerbLabel("chat.shared"))
        assertEquals("Failed", activityVerbLabel("chat.failed"))
        assertEquals("Ran", activityVerbLabel("automation.ran"))
        assertEquals("Failed", activityVerbLabel("automation.failed"))
        assertEquals("Created", activityVerbLabel("task.created"))
        assertEquals("Updated", activityVerbLabel("task.updated"))
        assertEquals("Posted", activityVerbLabel("channel.posted"))
        assertEquals("Added", activityVerbLabel("channel.added"))
        assertEquals("Pinned", activityVerbLabel("channel.pinned"))
        assertEquals("Created", activityVerbLabel("comment.created"))
        assertEquals("Created", activityVerbLabel("note.created"))
        assertEquals("Scheduled", activityVerbLabel("calendar.scheduled"))
        assertEquals("Answered", activityVerbLabel("calendar.answered"))
        assertEquals("Created", activityVerbLabel("knowledge.created"))
        assertEquals("Added a file", activityVerbLabel("knowledge.file_added"))
    }

    @Test
    fun `unknown verbs fall back to a capitalized tail`() {
        // Schema velocity: a new verb renders as its own words.
        assertEquals("Branched", activityVerbLabel("chat.branched"))
        assertEquals("Whatever", activityVerbLabel("kind.whatever"))
        // No dot at all → the type itself.
        assertEquals("Mystery", activityVerbLabel("mystery"))
    }

    @Test
    fun `kind extraction takes the segment before the dot`() {
        assertEquals("chat", activityKindOf("chat.replied"))
        assertEquals("workspace", activityKindOf("workspace.skill"))
        assertNull(activityKindOf("nodot"))
        assertNull(activityKindOf(""))
    }

    @Test
    fun `actor label falls back when the name is blank`() {
        assertEquals("Ann", activityActorLabel(ActivityActorRow(type = "user", id = "u1", name = "Ann")))
        // The server fills names at the end of the request; a user missing
        // from the table resolves to '' (routers/activity.py:575-578).
        assertEquals("Someone", activityActorLabel(ActivityActorRow(type = "user", id = "u9", name = "")))
        assertEquals("Someone", activityActorLabel(ActivityActorRow(type = "user", id = "u9")))
        assertEquals("Someone", activityActorLabel(null))
    }

    @Test
    fun `count chip only shows collapsed runs`() {
        assertEquals("", activityCountLabel(1))
        assertEquals("", activityCountLabel(0))
        assertEquals("×3", activityCountLabel(3))
    }

    @Test
    fun `object label prefers the title, then the number`() {
        assertEquals("Research notes", activityObjectLabel(ActivityObjectRow(type = "chat", id = "t1", title = "Research notes")))
        assertEquals("#12", activityObjectLabel(ActivityObjectRow(type = "task", id = "x", number = 12)))
        // No title, no number → the kind capitalized; nothing at all → "it".
        assertEquals("Chat", activityObjectLabel(ActivityObjectRow(type = "chat", id = "t1")))
        assertEquals("it", activityObjectLabel(null))
    }
}