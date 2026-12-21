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
 * C4 · prompts write wire fixtures (docs/protocol-notes.md §Prompts write).
 * PromptForm = {command, name, content, …} (models/prompts.py:84-95); create
 * (prompts.py:139) and update (:241) answer PromptModel | None — a refused
 * write (no workspace.prompts permission) is a 403 → null, never a crash.
 * Delete (:527) is a bodyless DELETE → bare bool.
 */
class PromptsWriteTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    private fun serverApi(server: MockWebServer) = WorkspaceApis(
        client = okhttp3.OkHttpClient(),
        json = json,
        source = InstanceSource { server.url("/").toString().trimEnd('/') },
    )

    private fun promptJson(id: String, command: String, name: String, content: String) =
        MockResponse.Builder()
            .code(200)
            .addHeader("Content-Type", "application/json")
            .body("""{"id": "$id", "command": "$command", "name": "$name", "content": "$content"}""")
            .build()

    @Test
    fun `createPrompt posts the form and returns the new row`() = runTest {
        val server = MockWebServer()
        server.enqueue(promptJson("p1", "weather", "Weather", "What's the weather?"))
        server.start()
        try {
            val row = serverApi(server).createPrompt("weather", "Weather", "What's the weather?")
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/prompts/create", recorded.url.encodedPath)
            val body = Json.parseToJsonElement(recorded.body!!.utf8()) as kotlinx.serialization.json.JsonObject
            assertEquals("weather", (body["command"] as? kotlinx.serialization.json.JsonPrimitive)?.content)
            assertEquals("Weather", (body["name"] as? kotlinx.serialization.json.JsonPrimitive)?.content)
            assertEquals("What's the weather?", (body["content"] as? kotlinx.serialization.json.JsonPrimitive)?.content)
            assertEquals("p1", row?.id)
            assertEquals("weather", row?.command)
        } finally {
            server.close()
        }
    }

    @Test
    fun `updatePrompt posts to the id update route`() = runTest {
        val server = MockWebServer()
        server.enqueue(promptJson("p1", "weather2", "Weather", "updated"))
        server.start()
        try {
            val row = serverApi(server).updatePrompt("p1", "weather2", "Weather", "updated")
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/prompts/id/p1/update", recorded.url.encodedPath)
            assertEquals("weather2", row?.command)
        } finally {
            server.close()
        }
    }

    @Test
    fun `refused create returns null (403, no workspace permission)`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse.Builder().code(403).body("{}").build())
        server.start()
        try {
            assertNull(serverApi(server).createPrompt("x", "X", "c"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `deletePrompt is a bodyless DELETE returning bool`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse.Builder().code(200).body("true").build())
        server.start()
        try {
            assertTrue(serverApi(server).deletePrompt("p1"))
            val recorded = server.takeRequest()
            assertEquals("DELETE", recorded.method)
            assertEquals("/api/v1/prompts/id/p1/delete", recorded.url.encodedPath)
        } finally {
            server.close()
        }
    }
}