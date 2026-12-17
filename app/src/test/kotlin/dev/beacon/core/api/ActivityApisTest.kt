package dev.beacon.core.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B2 activity wire fixtures (docs/protocol-notes.md §Activity — verified
 * against the open-webui clone 2026-12-17). GET /api/v1/activity/?limit=&
 * show=&actor=&sort= → {items, more_waiting} (routers/activity.py:51-56, :585).
 * Items: {id, type, created_at, actor{type,id,name?}, object{type,id,title,
 * number?}, target nullable, data{}, count} (:34-45). User actor names are
 * filled server-side at the END of the request (:575-578). TIMESTAMP units
 * are MIXED — ns for comments/messages/notes/calendar/runs, seconds for the
 * rest (:30-31) — the API layer keeps them raw.
 */
class ActivityApisTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    /** A chat row: actor name filled, seconds unit, count collapsed ×3,
     *  data carries the model reference (routers/activity.py:132-133). */
    private val chatItemJson = """
        {
          "id": "chat.replied:t1:1765843200:u1",
          "type": "chat.replied",
          "created_at": 1765843200,
          "actor": {"type": "model", "id": "llama", "name": "Llama"},
          "object": {"type": "chat", "id": "t1", "title": "Research notes"},
          "target": null,
          "data": {"model": {"type": "model", "id": "llama", "name": "Llama"}},
          "count": 3
        }
    """.trimIndent()

    /** A note row: ns timestamp (units differ per kind, :30-31), user actor
     *  whose name the server resolved (:575-578), count 1. */
    private val noteItemJson = """
        {
          "id": "note.created:n2:1765843200000000000:u1",
          "type": "note.created",
          "created_at": 1765843200000000000,
          "actor": {"type": "user", "id": "u1", "name": "Ann"},
          "object": {"type": "note", "id": "n2", "title": "Meeting notes"},
          "target": {"type": "folder", "id": "f1", "title": "Work"},
          "data": {},
          "count": 1
        }
    """.trimIndent()

    private fun jsonRows(body: String) = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "application/json")
        .body(body)
        .build()

    private fun serverApi(server: MockWebServer) = ActivityApis(
        client = okhttp3.OkHttpClient(),
        json = json,
        source = InstanceSource { server.url("/").toString().trimEnd('/') },
    )

    @Test
    fun `list decodes the items page with mixed timestamp units`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""{"items": [$chatItemJson, $noteItemJson], "more_waiting": false}"""))
        server.start()
        try {
            val page = serverApi(server).list(limit = 20)
            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/api/v1/activity/", recorded.url.encodedPath)
            assertEquals("20", recorded.url.queryParameter("limit"))
            assertEquals(2, page.items.size)
            assertFalse(page.more_waiting)
            val chat = page.items[0]
            assertEquals("chat.replied", chat.type)
            // Seconds unit — raw at the API layer (epochToMillis rescales).
            assertEquals(1765843200L, chat.created_at)
            assertEquals("Llama", chat.actor?.name)
            assertEquals("Research notes", chat.`object`?.title)
            assertNull(chat.target)
            assertEquals(3, chat.count)
            // data survives as a JsonElement (schema velocity).
            assertTrue(chat.data.toString().contains("llama"))
            val note = page.items[1]
            // Nanosecond unit on a different kind (:30-31) — also raw.
            assertEquals(1765843200000000000L, note.created_at)
            assertEquals("Ann", note.actor?.name)
            assertEquals("folder", note.target?.type)
        } finally {
            server.close()
        }
    }

    @Test
    fun `list forwards show actor and sort`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""{"items": [], "more_waiting": false}"""))
        server.start()
        try {
            serverApi(server).list(limit = 5, show = "chats", actor = "people", lastActivity = true)
            val recorded = server.takeRequest()
            assertEquals("5", recorded.url.queryParameter("limit"))
            assertEquals("chats", recorded.url.queryParameter("show"))
            assertEquals("people", recorded.url.queryParameter("actor"))
            assertEquals("last_activity", recorded.url.queryParameter("sort"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `list clamps the limit into the server's window`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""{"items": [], "more_waiting": false}"""))
        server.start()
        try {
            serverApi(server).list(limit = 500)
            val recorded = server.takeRequest()
            assertEquals("50", recorded.url.queryParameter("limit"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `list omits absent filters`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""{"items": [], "more_waiting": true}"""))
        server.start()
        try {
            val page = serverApi(server).list()
            val recorded = server.takeRequest()
            val query = recorded.requestLine.orEmpty()
            assertFalse(query.contains("show"))
            assertFalse(query.contains("actor"))
            assertFalse(query.contains("sort"))
            assertTrue(page.more_waiting)
            assertEquals(0, page.items.size)
        } finally {
            server.close()
        }
    }
}