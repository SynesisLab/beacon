package dev.beacon.feature.surfaces

import dev.beacon.core.api.SessionRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B11 session-management pure rules (docs/protocol-notes.md §Sessions). The
 * stamps are epoch SECONDS (models/auth_sessions.py:52 — int(time.time()));
 * epochToMillis normalizes by magnitude. Every label rule is pure — `nowMillis`
 * is a parameter so the clock is pinned here.
 */
class SessionsRulesTest {

    /** A fixed reference clock: 2025-12-16T12:00:00Z in millis. */
    private val now = 1_765_932_000_000L

    private fun row(
        name: String = "Beacon Android",
        createdAt: Long = 1_765_843_200L,
        expiresAt: Long = 1_766_448_000L,
    ) = SessionRow(
        id = "s1",
        name = name,
        created_at = createdAt,
        updated_at = createdAt,
        expires_at = expiresAt,
    )

    @Test
    fun `created label uses relative time under a week`() {
        // now → "Created now"
        assertEquals("Created now", sessionCreatedLabel(now / 1000, now))
        // 5 minutes ago
        assertEquals("Created 5m ago", sessionCreatedLabel((now - 5 * 60_000) / 1000, now))
        // 3 hours ago
        assertEquals("Created 3h ago", sessionCreatedLabel((now - 3 * 3_600_000) / 1000, now))
        // 2 days ago
        assertEquals("Created 2d ago", sessionCreatedLabel((now - 2 * 86_400_000) / 1000, now))
    }

    @Test
    fun `created label falls back to a date past a week`() {
        val label = sessionCreatedLabel((now - 30 * 86_400_000L) / 1000, now)
        assertTrue(label.startsWith("Created "))
        assertTrue(label.length > "Created ".length)
    }

    @Test
    fun `created label tolerates a zero stamp`() {
        // epochToMillis(0) → null → "" (defensive; the list never carries 0).
        assertEquals("", sessionCreatedLabel(0, now))
    }

    @Test
    fun `expires label splits today, days and dates`() {
        // Already past → defensive "Expired".
        assertEquals("Expired", sessionExpiresLabel((now - 86_400_000L) / 1000, now))
        // Later today (< 1 day) → "Expires today".
        assertEquals("Expires today", sessionExpiresLabel((now + 5 * 3_600_000L) / 1000, now))
        // 3 days out.
        assertEquals("Expires in 3d", sessionExpiresLabel((now + 3 * 86_400_000L) / 1000, now))
        // 30 days out → date fallback.
        val label = sessionExpiresLabel((now + 30 * 86_400_000L) / 1000, now)
        assertTrue(label.startsWith("Expires "))
        assertTrue(label.length > "Expires ".length)
    }

    @Test
    fun `status line joins created and expiry`() {
        val line = sessionStatusLine(row(createdAt = (now - 2 * 86_400_000) / 1000, expiresAt = (now + 3 * 86_400_000) / 1000), now)
        assertEquals("Created 2d ago · Expires in 3d", line)
    }

    @Test
    fun `status line omits a blank half`() {
        // A zero created_at yields "" for the created half → only the expiry.
        val line = sessionStatusLine(row(createdAt = 0, expiresAt = (now + 3 * 86_400_000) / 1000), now)
        assertEquals("Expires in 3d", line)
    }
}