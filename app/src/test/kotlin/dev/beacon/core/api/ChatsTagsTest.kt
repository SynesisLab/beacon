package dev.beacon.core.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * C3 · tag wire fixtures (docs/protocol-notes.md §Tags). TagModel is
 * {id, name, user_id, meta?} (models/tags.py:66-71). The write routes answer
 * with the REFRESHED tag list, so add/delete decode List<ChatTagRow> too.
 *
 * - GET  /api/v1/chats/all/tags      → every tag the user has used (chats.py:1216)
 * - GET  /api/v1/chats/{id}/tags     → this chat's tags (chats.py:2562)
 * - POST /api/v1/chats/{id}/tags {name} → add (chats.py:2597)
 * - DELETE /api/v1/chats/{id}/tags {name} → remove (chats.py:2634)
 */
class ChatsTagsTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    private fun serverApi(server: MockWebServer) = ChatsApi(
        client = okhttp3.OkHttpClient(),
        json = json,
        source = InstanceSource { server.url("/").toString().trimEnd('/') },
    )

    private fun tagList(vararg names: String) = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "application/json")
        .body(
            names.joinToString(",", prefix = "[", postfix = "]") { name ->
                """{"id": "${name.lowercase().replace(' ', '_')}", "name": "$name", "user_id": "u1"}"""
            },
        )
        .build()

    @Test
    fun `allTags decodes the user's tag list`() = runTest {
        val server = MockWebServer()
        server.enqueue(tagList("research", "work"))
        server.start()
        try {
            val tags = serverApi(server).allTags()
            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/api/v1/chats/all/tags", recorded.url.encodedPath)
            assertEquals(listOf("research", "work"), tags.map { it.name })
            assertEquals("research", tags[0].id)
        } finally {
            server.close()
        }
    }

    @Test
    fun `chatTags decodes one chat's tags`() = runTest {
        val server = MockWebServer()
        server.enqueue(tagList("urgent"))
        server.start()
        try {
            val tags = serverApi(server).chatTags("c1")
            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/api/v1/chats/c1/tags", recorded.url.encodedPath)
            assertEquals(listOf("urgent"), tags.map { it.name })
        } finally {
            server.close()
        }
    }

    @Test
    fun `addTag posts the name and returns the refreshed list`() = runTest {
        val server = MockWebServer()
        server.enqueue(tagList("research", "newtag"))
        server.start()
        try {
            val tags = serverApi(server).addTag("c1", "newtag")
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/chats/c1/tags", recorded.url.encodedPath)
            val body = Json.parseToJsonElement(recorded.body!!.utf8()) as kotlinx.serialization.json.JsonObject
            assertEquals(
                "newtag",
                (body["name"] as? kotlinx.serialization.json.JsonPrimitive)?.content,
            )
            assertEquals(listOf("research", "newtag"), tags.map { it.name })
        } finally {
            server.close()
        }
    }

    @Test
    fun `deleteTag sends a JSON body and returns the refreshed list`() = runTest {
        val server = MockWebServer()
        server.enqueue(tagList("research"))
        server.start()
        try {
            val tags = serverApi(server).deleteTag("c1", "urgent")
            val recorded = server.takeRequest()
            assertEquals("DELETE", recorded.method)
            assertEquals("/api/v1/chats/c1/tags", recorded.url.encodedPath)
            // DELETE carries a JSON body {name} (chats.py:2634-2650) — OkHttp
            // needs .delete(body); a bodyless DELETE would 422.
            val body = Json.parseToJsonElement(recorded.body!!.utf8()) as kotlinx.serialization.json.JsonObject
            assertEquals(
                "urgent",
                (body["name"] as? kotlinx.serialization.json.JsonPrimitive)?.content,
            )
            assertEquals(listOf("research"), tags.map { it.name })
        } finally {
            server.close()
        }
    }
}