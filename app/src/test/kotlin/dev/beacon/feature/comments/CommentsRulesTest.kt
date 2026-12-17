package dev.beacon.feature.comments

import dev.beacon.core.api.CommentReactionRow
import dev.beacon.core.api.CommentRow
import dev.beacon.core.api.CommentUserRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B8 comments pure rules (docs/protocol-notes.md §Comments). A delete is SOFT
 * — the server nulls user_id and empties content but the row survives to keep
 * replies and quotes mounted (routers/comments.py:369-377); the UI must read
 * that state instead of dropping the row.
 */
class CommentsRulesTest {

    private val now = 1_765_843_200_000L // pinned clock (ms)

    @Test
    fun `author labels cover live, deleted and unknown authors`() {
        assertEquals(
            "Ann",
            commentAuthorLabel(CommentRow(id = "c1", user_id = "u1", user = CommentUserRow(id = "u1", name = "Ann"))),
        )
        // Soft delete: user_id nulled AND content emptied (:373).
        assertEquals("(deleted)", commentAuthorLabel(CommentRow(id = "c1", user_id = null, content = "")))
        // A user row that failed the join resolves to a blank name.
        assertEquals(
            "Unknown",
            commentAuthorLabel(CommentRow(id = "c1", user_id = "u9", user = CommentUserRow(id = "u9", name = ""))),
        )
    }

    @Test
    fun `deleted rows are detected by the nulled author`() {
        assertTrue(commentIsDeleted(CommentRow(id = "c1", user_id = null, content = "")))
        assertFalse(commentIsDeleted(CommentRow(id = "c1", user_id = "u1", content = "hi")))
    }

    @Test
    fun `relative labels follow the server's ns timestamps`() {
        // ns inputs normalize through epochToMillis (SurfaceWriteScreens.kt).
        val ns = { ms: Long -> ms * 1_000_000L }
        assertEquals("now", commentTimeLabel(ns(now - 30_000), now))
        assertEquals("now", commentTimeLabel(ns(now), now))
        assertEquals("5m", commentTimeLabel(ns(now - 5 * 60_000), now))
        assertEquals("3h", commentTimeLabel(ns(now - 3 * 3_600_000), now))
        assertEquals("2d", commentTimeLabel(ns(now - 2 * 86_400_000), now))
        // Beyond a week the label falls back to a localized date (not pinned).
        val old = commentTimeLabel(ns(now - 30 * 86_400_000), now)
        assertTrue(old.isNotEmpty())
        assertEquals("", commentTimeLabel(null, now))
    }

    @Test
    fun `reaction chips show counts only above one`() {
        assertEquals("👍", reactionChipLabel("👍", 1))
        assertEquals("👍 3", reactionChipLabel("👍", 3))
    }

    @Test
    fun `optimistic toggle flips only the targeted row`() {
        val row = CommentRow(
            id = "c1",
            user_id = "u1",
            reactions = listOf(
                CommentReactionRow(name = "👍", count = 3, reacted = true),
                CommentReactionRow(name = "👀", count = 1, reacted = false),
            ),
        )
        // React→unreact: 👍 count drops 3→2, reacted flips to false; 👀 untouched.
        val off = row.withReactionToggled("c1", "👍", wasReacted = true)
        assertEquals(2, off.reactions[0].count)
        assertFalse(off.reactions[0].reacted)
        assertEquals(1, off.reactions[1].count)
        // Unreact→react: 👍 count climbs back to 3, and 👀 flips for its own tap.
        val on = off.withReactionToggled("c1", "👍", wasReacted = false)
        assertEquals(3, on.reactions[0].count)
        assertTrue(on.reactions[0].reacted)
        val eyes = on.withReactionToggled("c1", "👀", wasReacted = false)
        assertEquals(2, eyes.reactions[1].count)
        assertTrue(eyes.reactions[1].reacted)
        // A different comment id leaves the row untouched.
        assertEquals(row, row.withReactionToggled("c2", "👍", wasReacted = true))
        // A count-1 name being UNreacted (caller's own tap removed) drops out.
        val dropped = row.withReactionToggled("c1", "👀", wasReacted = true)
        assertEquals(listOf("👍"), dropped.reactions.map { it.name })
    }
}