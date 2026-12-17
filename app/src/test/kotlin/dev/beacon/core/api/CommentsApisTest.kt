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
 * B8 comments wire fixtures (docs/protocol-notes.md §Comments — verified
 * against the open-webui clone 2026-12-17). Every route returns BARE bodies:
 * list → {items, next_cursor, total} (routers/comments.py:146-170); replies →
 * {items, next_cursor} (:233-246); a comment row carries etag(str), user,
 * reply_count, latest_reply_at, reactions[] and can_edit/can_delete
 * (models/comments.py:89-138). Edit takes the etag in the FORM body; delete
 * and unreact take QUERY params; all three answer a bare bool.
 */
class CommentsApisTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    /** A thread root with reactions, a quoted-reply sibling and the etag the
     *  server hands back for edit/delete (:117). Timestamps are ns (:182). */
    private val rootJson = """
        {
          "id": "c1",
          "user_id": "u1",
          "resource_type": "chat",
          "resource_id": "t1",
          "parent_id": null,
          "reply_to_id": null,
          "content": "What model is this run on?",
          "target_type": null,
          "target_id": null,
          "meta": null,
          "created_at": 1765843200123456789,
          "updated_at": 1765843200123456789,
          "deleted_at": null,
          "etag": "1765843200123456789",
          "user": {"id": "u1", "name": "Ann", "profile_image_url": null},
          "reply_count": 2,
          "latest_reply_at": 1765843260000000000,
          "reactions": [
            {"name": "👍", "count": 3, "reacted": true},
            {"name": "👀", "count": 1, "reacted": false}
          ],
          "can_edit": true,
          "can_delete": true
        }
    """.trimIndent()

    /** A reply that QUOTES another reply (reply_to_id, :277). */
    private val replyJson = """
        {
          "id": "r1",
          "user_id": "u2",
          "resource_type": "chat",
          "resource_id": "t1",
          "parent_id": "c1",
          "reply_to_id": "r0",
          "content": "Llama 3.1 70B.",
          "created_at": 1765843260000000000,
          "updated_at": 1765843260000000000,
          "deleted_at": null,
          "etag": "1765843260000000000",
          "user": {"id": "u2", "name": "Bob"},
          "reply_count": 0,
          "latest_reply_at": null,
          "reactions": [],
          "can_edit": false,
          "can_delete": true
        }
    """.trimIndent()

    private fun jsonRows(body: String) = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "application/json")
        .body(body)
        .build()

    private fun serverApi(server: MockWebServer) = CommentsApis(
        client = okhttp3.OkHttpClient(),
        json = json,
        source = InstanceSource { server.url("/").toString().trimEnd('/') },
    )

    @Test
    fun `list decodes the bare page with etag reactions and ns timestamps`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""{"items": [$rootJson], "next_cursor": "1765843200123456789:c1", "total": 7}"""))
        server.start()
        try {
            val page = serverApi(server).list("chat", "t1", limit = 20)
            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/api/v1/comments/", recorded.url.encodedPath)
            assertEquals("chat", recorded.url.queryParameter("resource_type"))
            assertEquals("t1", recorded.url.queryParameter("resource_id"))
            assertEquals("20", recorded.url.queryParameter("limit"))
            assertNull(recorded.url.queryParameter("cursor"))
            assertEquals(1, page.items.size)
            assertEquals("1765843200123456789:c1", page.next_cursor)
            assertEquals(7, page.total)
            val row = page.items[0]
            assertEquals("1765843200123456789", row.etag)
            assertEquals("Ann", row.user?.name)
            assertEquals(2, row.reply_count)
            assertEquals(1765843260000000000L, row.latest_reply_at)
            assertTrue(row.can_edit)
            assertTrue(row.can_delete)
            assertEquals("👍", row.reactions[0].name)
            assertEquals(3, row.reactions[0].count)
            assertTrue(row.reactions[0].reacted)
            assertFalse(row.reactions[1].reacted)
        } finally {
            server.close()
        }
    }

    @Test
    fun `list forwards the cursor and clamps the limit`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""{"items": [], "next_cursor": null, "total": 0}"""))
        server.start()
        try {
            serverApi(server).list("chat", "t1", cursor = "1765843200:c1", limit = 500)
            val recorded = server.takeRequest()
            assertEquals("1765843200:c1", recorded.url.queryParameter("cursor"))
            assertEquals("50", recorded.url.queryParameter("limit"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `context decodes the resource title`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""{"resource_type": "chat", "resource_id": "t1", "title": "Research notes"}"""))
        server.start()
        try {
            val context = serverApi(server).context("chat", "t1")
            val recorded = server.takeRequest()
            assertEquals("/api/v1/comments/context", recorded.url.encodedPath)
            assertEquals("Research notes", context.title)
        } finally {
            server.close()
        }
    }

    @Test
    fun `mentions decodes the BARE list`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""[{"id": "u1", "name": "Ann"}, {"id": "u2", "name": "Bob"}]"""))
        server.start()
        try {
            val rows = serverApi(server).mentions("chat", "t1", "b")
            val recorded = server.takeRequest()
            assertEquals("/api/v1/comments/mentions", recorded.url.encodedPath)
            assertEquals("b", recorded.url.queryParameter("query"))
            assertEquals(2, rows.size)
            assertEquals("Bob", rows[1].name)
        } finally {
            server.close()
        }
    }

    @Test
    fun `create posts the form and returns the comment`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(rootJson))
        server.start()
        try {
            val row = serverApi(server).create("chat", "t1", "What model is this run on?", tempId = "abc-123")
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/comments/", recorded.url.encodedPath)
            val body = recorded.body!!.utf8()
            // The encoder emits compact JSON (no spaces after colons).
            assertTrue(body.contains("\"resource_type\":\"chat\""))
            assertTrue(body.contains("\"temp_id\":\"abc-123\""))
            assertEquals("c1", row.id)
        } finally {
            server.close()
        }
    }

    @Test
    fun `replies paginates under the starting comment`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""{"items": [$replyJson], "next_cursor": null}"""))
        server.start()
        try {
            val page = serverApi(server).replies("c1")
            val recorded = server.takeRequest()
            assertEquals("/api/v1/comments/c1/replies", recorded.url.encodedPath)
            assertEquals("50", recorded.url.queryParameter("limit"))
            assertEquals("r1", page.items[0].id)
            assertEquals("c1", page.items[0].parent_id)
            assertEquals("r0", page.items[0].reply_to_id)
            assertFalse(page.items[0].can_edit)
        } finally {
            server.close()
        }
    }

    @Test
    fun `reply posts the reply form with the optional quote`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(replyJson))
        server.start()
        try {
            serverApi(server).reply("c1", "Llama 3.1 70B.", replyToId = "r0", tempId = "xyz")
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/comments/c1/replies", recorded.url.encodedPath)
            val body = recorded.body!!.utf8()
            assertTrue(body.contains("\"reply_to_id\":\"r0\""))
        } finally {
            server.close()
        }
    }

    @Test
    fun `edit carries the etag in the form body`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(rootJson))
        server.start()
        try {
            serverApi(server).edit("c1", "What model is this run on?", etag = "1765843200123456789")
            val recorded = server.takeRequest()
            assertEquals("PATCH", recorded.method)
            assertEquals("/api/v1/comments/c1", recorded.url.encodedPath)
            val body = recorded.body!!.utf8()
            assertTrue(body.contains("\"etag\":\"1765843200123456789\""))
        } finally {
            server.close()
        }
    }

    @Test
    fun `delete and unreact take QUERY params and answer bare bools`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("true"))
        server.enqueue(jsonRows("true"))
        server.start()
        try {
            assertTrue(serverApi(server).remove("c1", etag = "1765843200123456789"))
            val del = server.takeRequest()
            assertEquals("DELETE", del.method)
            assertEquals("1765843200123456789", del.url.queryParameter("etag"))
            assertTrue(serverApi(server).unreact("c1", "👍"))
            val un = server.takeRequest()
            assertEquals("DELETE", un.method)
            assertEquals("/api/v1/comments/c1/reactions", un.url.encodedPath)
            assertEquals("👍", un.url.queryParameter("name"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `react posts the reaction name and answers bare bool`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("true"))
        server.start()
        try {
            assertTrue(serverApi(server).react("c1", "🎉"))
            val recorded = server.takeRequest()
            assertEquals("PUT", recorded.method)
            assertEquals("/api/v1/comments/c1/reactions", recorded.url.encodedPath)
            assertTrue(recorded.body!!.utf8().contains("\"name\""))
        } finally {
            server.close()
        }
    }
}