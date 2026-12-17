package dev.beacon.feature.surfaces

import dev.beacon.core.api.NotificationActorRow
import dev.beacon.core.api.NotificationRow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B9 notifications pure rules (docs/protocol-notes.md §Notifications). The
 * label map mirrors the web's inboxLabels over the server's 10 event types
 * (models/notifications.py:66-80); timestamps are STRINGIFIED ns on the wire
 * (utils/inbox.py:364-368) — the rule parses them, and unknown event types
 * render a capitalized tail instead of crashing (schema velocity).
 */
class NotificationsRulesTest {

    private val json = Json { ignoreUnknownKeys = true }
    private val now = 1_765_843_200_000L // pinned clock (ms)
    private val bob = NotificationActorRow(id = "u2", name = "Bob")

    private fun data(obj: String): JsonObject = json.parseToJsonElement(obj) as JsonObject

    @Test
    fun `labels cover the server's ten event types`() {
        assertEquals("Bob commented", notificationLabel("comment.created", bob, null))
        assertEquals("Bob replied", notificationLabel("comment.replied", bob, null))
        assertEquals("Bob mentioned you", notificationLabel("comment.mentioned", bob, null))
        assertEquals("Bob mentioned you", notificationLabel("channel.mentioned", bob, null))
        assertEquals("Bob replied", notificationLabel("channel.replied", bob, null))
        assertEquals("Upcoming event", notificationLabel("calendar.alert_triggered", bob, null))
        assertEquals("Automation failed", notificationLabel("automation.run_failed", bob, null))
        assertEquals("Bob assigned you a task", notificationLabel("task.assigned", bob, null))
        assertEquals("Announcement", notificationLabel("system.announcement", null, null))
        // chat.mentioned carries the MODEL name in data (ChatMentionData).
        assertEquals(
            "llama-70b mentioned you",
            notificationLabel("chat.mentioned", bob, data("""{"model_name": "llama-70b"}""")),
        )
    }

    @Test
    fun `missing actors and models fall back without crashing`() {
        assertEquals("Someone commented", notificationLabel("comment.created", null, null))
        assertEquals("Someone commented", notificationLabel("comment.created", NotificationActorRow(name = ""), null))
        // No model_name in data → actor name, then Someone.
        assertEquals(
            "Bob mentioned you",
            notificationLabel("chat.mentioned", bob, data("""{"message_id": "m1"}""")),
        )
        assertEquals(
            "Someone mentioned you",
            notificationLabel("chat.mentioned", null, data("{}")),
        )
        // Unknown event type: capitalized tail of "<kind>.<verb>".
        assertEquals("Pinned", notificationLabel("channel.pinned", bob, null))
        // A type with no dot renders as-is, capitalized.
        assertEquals("Weird", notificationLabel("weird", bob, null))
    }

    @Test
    fun `announcement bodies come from data message, others from preview`() {
        val announcement = NotificationRow(
            id = "n2",
            event_type = "system.announcement",
            preview = "",
            data = data("""{"message": "Scheduled maintenance Saturday."}"""),
        )
        assertEquals("Scheduled maintenance Saturday.", notificationBody(announcement))
        // Announcement with a BLANK message falls through to the preview.
        assertEquals(
            "fallback",
            notificationBody(announcement.copy(data = data("""{"message": "  "}"""), preview = "fallback")),
        )
        // Every other type uses the server-joined preview verbatim.
        val mention = NotificationRow(id = "n1", event_type = "chat.mentioned", preview = "hey @Bob can you check this?")
        assertEquals("hey @Bob can you check this?", notificationBody(mention))
        assertEquals("", notificationBody(NotificationRow(event_type = "task.assigned")))
    }

    @Test
    fun `new-flag is the open-response flag only`() {
        assertTrue(notificationIsNew(NotificationRow(is_new = true)))
        assertFalse(notificationIsNew(NotificationRow(is_new = false)))
        assertFalse(notificationIsNew(NotificationRow(is_new = null))) // plain GET never sets it
    }

    @Test
    fun `time labels parse stringified ns stamps`() {
        val ns = { ms: Long -> ms.toString() } // strings on the wire!
        assertEquals("now", notificationTimeLabel(ns(now - 30_000), now))
        assertEquals("5m", notificationTimeLabel(ns(now - 5 * 60_000), now))
        assertEquals("3h", notificationTimeLabel(ns(now - 3 * 3_600_000), now))
        assertEquals("2d", notificationTimeLabel(ns(now - 2 * 86_400_000), now))
        val old = notificationTimeLabel(ns(now - 30 * 86_400_000), now)
        assertTrue(old.isNotEmpty())
        // Garbage and null render as empty, never a crash.
        assertEquals("", notificationTimeLabel(null, now))
        assertEquals("", notificationTimeLabel("not-a-number", now))
    }

    @Test
    fun `routing maps chat resources only`() {
        assertEquals(
            "chat/t1",
            notificationRoute(NotificationRow(resource_type = "chat", resource_id = "t1")),
        )
        // Channels need a NAME the payload doesn't carry — stay put.
        assertNull(notificationRoute(NotificationRow(resource_type = "channel", resource_id = "c1")))
        assertNull(notificationRoute(NotificationRow(resource_type = null, resource_id = null)))
        assertNull(notificationRoute(null))
        assertNull(notificationRoute(NotificationRow(resource_type = "chat", resource_id = "")))
    }
}