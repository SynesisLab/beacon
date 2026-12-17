package dev.beacon.feature.surfaces

import dev.beacon.core.api.TeamRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B6 teams pure-rule tests (docs/protocol-notes.md §Teams). The role labels
 * mirror models/teams.py:204 ('owner' also when the caller owns an ancestor);
 * the identifier chip is hidden when blank; the owner gate reads
 * TeamResponse.role (routers/teams.py:42-59).
 */
class TeamsRulesTest {

    private fun team(role: String?, identifier: String? = null) = TeamRow(
        id = "t-1",
        user_id = "u-1",
        name = "Core team",
        identifier = identifier,
        is_private = true,
        created_at = 1765843200L,
        updated_at = 1765843200L,
        member_count = 2,
        role = role,
    )

    @Test
    fun `role labels map owner and member, null is a dash`() {
        assertEquals("Owner", teamsRoleLabel("owner"))
        assertEquals("Member", teamsRoleLabel("member"))
        // null role = not a member (models/teams.py:204) — never "Member".
        assertEquals("—", teamsRoleLabel(null))
        assertEquals("—", teamsRoleLabel("admin"))
    }

    @Test
    fun `member row role label falls back to Member`() {
        assertEquals("Owner", teamsMemberRoleLabel("owner"))
        assertEquals("Member", teamsMemberRoleLabel("member"))
        assertEquals("Member", teamsMemberRoleLabel("weird"))
    }

    @Test
    fun `identifier chip hides when null or blank`() {
        assertEquals("CORE", teamsIdentifierLabel("CORE"))
        assertNull(teamsIdentifierLabel(null))
        assertNull(teamsIdentifierLabel(""))
        assertNull(teamsIdentifierLabel("   "))
    }

    @Test
    fun `owner gate reads the caller role`() {
        assertTrue(teamsIsOwner(team("owner")))
        assertFalse(teamsIsOwner(team("member")))
        assertFalse(teamsIsOwner(team(null)))
    }

    @Test
    fun `opposite role flips member and owner`() {
        assertEquals("owner", teamsOppositeRole("member"))
        assertEquals("member", teamsOppositeRole("owner"))
    }
}