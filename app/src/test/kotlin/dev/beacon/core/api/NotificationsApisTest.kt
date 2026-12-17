package dev.beacon.core.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B9 notifications wire fixtures (docs/protocol-notes.md §Notifications —
 * verified against the open-webui clone 2026-12-17). Every route returns a
 * BARE body and 404s while the gate is off. The critical quirk: hydrate()
 * STRINGIFIES every epoch field (utils/inbox.py:364-368) — created_at and
 * friends arrive as strings of nanoseconds, so the DTO decodes them as
 * String? and the rules parse. POST /open carries no form; PATCH carries
 * none either — OkHttp still needs a body, hence the empty one.
 */
class NotificationsApisTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    /** A chat mention: object chat_message + data.model_name (ChatMentionData,
     *  models/notifications.py:70-71) + STRING ns timestamps. */
    private val mentionJson = """
        {
          "id": "n1",
          "event_type": "chat.mentioned",
          "event_key": "chat:t1:m42:u2",
          "actor_type": "user",
          "actor_id": "u2",
          "actor": {"id": "u2", "name": "Bob"},
          "resource_type": "chat",
          "resource_id": "t1",
          "object_type": "chat_message",
          "object_id": "t1-m42",
          "data": {"model_name": "llama-70b", "message_id": "m42"},
          "title": "Research notes",
          "preview": "hey @Bob can you check this?",
          "created_at": "1765843200123456789",
          "updated_at": "1765843200123456789",
          "seen_at": null,
          "read_at": null
        }
    """.trimIndent()

    /** A system announcement: data.message carries the text (SystemData,
     *  models/notifications.py:76-77); preview is EMPTY for it. */
    private val announcementJson = """
        {
          "id": "n2",
          "event_type": "system.announcement",
          "event_key": "sys:announce-1",
          "actor_type": "system",
          "actor_id": null,
          "actor": null,
          "resource_type": null,
          "resource_id": null,
          "object_type": null,
          "object_id": null,
          "data": {"message": "Scheduled maintenance Saturday 02:00 UTC."},
          "title": "",
          "preview": "",
          "created_at": "1765843260000000000",
          "updated_at": "1765843260000000000",
          "seen_at": "1765843260000000000",
          "read_at": null
        }
    """.trimIndent()

    private fun jsonRows(body: String) = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "application/json")
        .body(body)
        .build()

    private fun serverApi(server: MockWebServer) = NotificationsApis(
        client = okhttp3.OkHttpClient(),
        json = json,
        source = InstanceSource { server.url("/").toString().trimEnd('/') },
    )

    @Test
    fun `inbox decodes string timestamps and the cursor page`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""{"items": [$mentionJson], "next_cursor": "1765843200123456789:n1"}"""))
        server.start()
        try {
            val page = serverApi(server).inbox(limit = 20)
            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/api/v1/notifications/inbox", recorded.url.encodedPath)
            assertEquals("20", recorded.url.queryParameter("limit"))
            assertNull(recorded.url.queryParameter("cursor"))
            assertEquals(1, page.items.size)
            assertEquals("1765843200123456789:n1", page.next_cursor)
            val row = page.items[0]
            // Timestamps are STRINGS on the wire — the DTO keeps them raw.
            assertEquals("1765843200123456789", row.created_at)
            assertNull(row.seen_at)
            assertEquals("chat.mentioned", row.event_type)
            assertEquals("Bob", row.actor?.name)
            assertEquals("chat", row.resource_type)
            assertEquals("chat_message", row.object_type)
            assertEquals("Research notes", row.title)
            assertNull(row.is_new) // only the /open answer carries it
        } finally {
            server.close()
        }
    }

    @Test
    fun `inbox forwards the cursor and clamps the limit`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""{"items": [], "next_cursor": null}"""))
        server.start()
        try {
            serverApi(server).inbox(cursor = "1765843200123456789:n1", limit = 500)
            val recorded = server.takeRequest()
            assertEquals("1765843200123456789:n1", recorded.url.queryParameter("cursor"))
            assertEquals("50", recorded.url.queryParameter("limit"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `count decodes the unseen count`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""{"count": 4}"""))
        server.start()
        try {
            assertEquals(4, serverApi(server).count())
            val recorded = server.takeRequest()
            assertEquals("/api/v1/notifications/inbox/count", recorded.url.encodedPath)
        } finally {
            server.close()
        }
    }

    @Test
    fun `open posts with an empty body and decodes the acknowledged page`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            jsonRows(
                """{"items": [{"id": "n1", "event_type": "chat.mentioned", "is_new": true, "created_at": "1765843200123456789"}], "next_cursor": null, "count": 0, "acknowledged_count": 1, "acknowledged_at": "1765843300000000000"}""",
            ),
        )
        server.start()
        try {
            val page = serverApi(server).open()
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/notifications/inbox/open", recorded.url.encodedPath)
            assertEquals(0, page.count)
            assertEquals(1, page.acknowledged_count)
            assertEquals("1765843300000000000", page.acknowledged_at)
            assertEquals(true, page.items[0].is_new)
        } finally {
            server.close()
        }
    }

    @Test
    fun `read patches the row and returns the hydrated answer`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            jsonRows(
                """{"id": "n1", "event_type": "chat.mentioned", "actor": {"id": "u2", "name": "Bob"}, "seen_at": "1765843300000000000", "read_at": "1765843300000000000", "created_at": "1765843200123456789", "updated_at": "1765843300000000000"}""",
            ),
        )
        server.start()
        try {
            val row = serverApi(server).read("n1")
            val recorded = server.takeRequest()
            assertEquals("PATCH", recorded.method)
            assertEquals("/api/v1/notifications/inbox/n1", recorded.url.encodedPath)
            assertEquals("1765843300000000000", row.read_at)
            assertEquals("1765843300000000000", row.seen_at)
            assertTrue(row.created_at!!.startsWith("17658432"))
        } finally {
            server.close()
        }
    }
}