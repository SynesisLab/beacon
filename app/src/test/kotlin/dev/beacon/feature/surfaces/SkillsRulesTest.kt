package dev.beacon.feature.surfaces

import dev.beacon.core.api.SkillFileSummary
import dev.beacon.core.api.SkillRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B7 skills pure rules (docs/protocol-notes.md §Skills). The slug mirrors the
 * server-side create slug (routers/skills.py:230-236); the write gate rides
 * `write_access` (SkillAccessResponse, models/skills.py:90-92).
 */
class SkillsRulesTest {

    @Test
    fun `slug matches the server create slug`() {
        // routers/skills.py:230-236: lowercase, spaces→'-', `[a-z0-9_-]+` kept.
        assertEquals("research-helper", skillsSlugId("Research Helper"))
        assertEquals("web-research", skillsSlugId("Web Research"))
        // Symbols outside the charset are dropped (the server would 400).
        assertEquals("my-skill-v2", skillsSlugId("My Skill! @v2"))
        assertEquals("skill_x", skillsSlugId("skill_x"))
        assertEquals("a-b", skillsSlugId("A B"))
    }

    @Test
    fun `active label maps is_active`() {
        assertEquals("Active", skillsActiveLabel(true))
        assertEquals("Inactive", skillsActiveLabel(false))
    }

    @Test
    fun `write gate rides write_access only`() {
        val writable = SkillRow(id = "s-1", name = "n", write_access = true)
        val readOnly = SkillRow(id = "s-2", name = "n", write_access = false)
        val unknown = SkillRow(id = "s-3", name = "n", write_access = null)
        assertTrue(skillsCanWrite(writable))
        assertFalse(skillsCanWrite(readOnly))
        // Absent write_access hides the controls (the list row defaults it
        // away for rows the server did not compute).
        assertFalse(skillsCanWrite(unknown))
    }

    @Test
    fun `file label appends the size when present`() {
        assertEquals("SKILL.md · 128 B", skillsFileLabel(SkillFileSummary(path = "SKILL.md", size = 128)))
        assertEquals("data/notes.md", skillsFileLabel(SkillFileSummary(path = "data/notes.md", size = null)))
    }
}