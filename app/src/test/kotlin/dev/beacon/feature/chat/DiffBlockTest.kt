package dev.beacon.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B1 diff-block parse tests (diff.ts:11-109 port): line classification, the
 * paired-deletion/addition middle-segment emphasis, and the guards.
 */
class DiffBlockTest {

    private val patch =
        "--- a/f.kt\n" +
            "+++ b/f.kt\n" +
            "@@ -1,3 +1,3 @@\n" +
            " a\n" +
            "-b\n" +
            "+B\n" +
            " c\n"

    @Test
    fun parseDiffRows_classifiesEveryLine() {
        val rows = parseDiffRows(patch)
        assertEquals(DiffRowType.FILE, rows[0].type) // --- a/f.kt
        assertEquals(DiffRowType.FILE, rows[1].type) // +++ b/f.kt
        assertEquals(DiffRowType.HUNK, rows[2].type) // @@ header
        assertEquals(DiffRowType.CONTEXT, rows[3].type) // " a"
        assertEquals(DiffRowType.DELETION, rows[4].type)
        assertEquals("-", rows[4].prefix)
        assertEquals("b", rows[4].content)
        // Hunk starts at 1: " a" consumes old1/new1, "-b" old2 (new skipped).
        assertEquals(2, rows[4].oldNumber)
        assertEquals(null, rows[4].newNumber)
        assertEquals(DiffRowType.ADDITION, rows[5].type)
        assertEquals("+", rows[5].prefix)
        assertEquals("B", rows[5].content)
        assertEquals(null, rows[5].oldNumber)
        assertEquals(2, rows[5].newNumber)
        assertEquals(DiffRowType.CONTEXT, rows[6].type)
        // Numbering: deletion advances old only, addition advances new only.
        assertEquals(3, rows[6].oldNumber)
        assertEquals(3, rows[6].newNumber)
    }

    @Test
    fun parseDiffRows_emphasizesChangedMiddle() {
        // "-abc" / "+axc": the shared prefix "a" and suffix "c" trim, the
        // changed middle ("b" vs "x") highlights.
        val rows = parseDiffRows(
            "@@ -1,1 +1,1 @@\n" + "-abc\n" + "+axc\n",
        )
        val removed = rows.first { it.type == DiffRowType.DELETION }
        val added = rows.first { it.type == DiffRowType.ADDITION }
        assertEquals(listOf(DiffSegment("a", false), DiffSegment("b", true), DiffSegment("c", false)), removed.segments)
        assertEquals(listOf(DiffSegment("a", false), DiffSegment("x", true), DiffSegment("c", false)), added.segments)
    }

    @Test
    fun parseDiffRows_unpairedLinesKeepPlainSegments() {
        // Only a deletion, no matching addition → no emphasis pass.
        val rows = parseDiffRows("@@ -1,1 +0,0 @@\n-gone\n")
        val removed = rows.first { it.type == DiffRowType.DELETION }
        assertEquals(listOf(DiffSegment("gone", false)), removed.segments)
    }

    @Test
    fun parseDiffRows_identicalPairSkipped() {
        // Same text on both sides → no emphasis (the web skips it).
        val rows = parseDiffRows("@@ -1,1 +1,1 @@\n-same\n+same\n")
        assertTrue(rows.filter { it.type == DiffRowType.DELETION }.single().segments.single().let { !it.changed })
        assertTrue(rows.filter { it.type == DiffRowType.ADDITION }.single().segments.single().let { !it.changed })
    }

    @Test
    fun parseDiffRows_incompleteHunkHeaderKeepsZeroCounts() {
        // A streaming half-header must not inherit the previous numbers.
        val rows = parseDiffRows("@@ -2,3 +4,5 @@\n@@\n-x\n+y\n")
        val hunkRows = rows.filter { it.type == DiffRowType.HUNK }
        assertEquals(2, hunkRows.size)
        val deletion = rows.first { it.type == DiffRowType.DELETION }
        val addition = rows.first { it.type == DiffRowType.ADDITION }
        // Second header reset the counters → the lines carry no numbers.
        assertEquals(null, deletion.oldNumber)
        assertEquals(null, addition.newNumber)
    }

    @Test
    fun parseDiffRows_noNewlineMarkerIsMeta() {
        val rows = parseDiffRows("@@ -1,1 +1,1 @@\n-a\n\\ No newline at end of file\n+b\n")
        assertEquals(DiffRowType.META, rows[2].type)
    }
}