package dev.beacon.core.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * C2 · share-link allow-replies wire fixture (docs/protocol-notes.md §Share
 * link). POST /api/v1/chats/{id}/share `{share_mode?}` → ChatResponse carrying
 * `share_id` (chats.py:2083-2127). The sharing mode is the web's ShareChatModal
 * "Sharing mode" select (ShareChatModal.svelte:193-194): absent/null = "Clone
 * only" (a frozen snapshot), "continue" = "Allow replies" (the recipient can
 * keep the conversation going).
 */
class ShareModeTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    private fun serverApi(server: MockWebServer) = OwuiApi(
        client = okhttp3.OkHttpClient(),
        json = json,
        source = InstanceSource { server.url("/").toString().trimEnd('/') },
    )

    private fun shareResponse(shareId: String) = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "application/json")
        .body("""{"share_id": "$shareId", "chat_id": "c1", "title": "t"}""")
        .build()

    @Test
    fun `clone-only share omits share_mode`() = runTest {
        val server = MockWebServer()
        server.enqueue(shareResponse("abc123"))
        server.start()
        try {
            assertEquals("abc123", serverApi(server).shareChat("c1", null))
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/chats/c1/share", recorded.url.encodedPath)
            val body = Json.parseToJsonElement(recorded.body!!.utf8()) as kotlinx.serialization.json.JsonObject
            // Clone only: no share_mode key at all (the server defaults to null).
            assertFalse(body.containsKey("share_mode"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `allow-replies share carries share_mode continue`() = runTest {
        val server = MockWebServer()
        server.enqueue(shareResponse("def456"))
        server.start()
        try {
            assertEquals("def456", serverApi(server).shareChat("c1", "continue"))
            val recorded = server.takeRequest()
            val body = Json.parseToJsonElement(recorded.body!!.utf8()) as kotlinx.serialization.json.JsonObject
            assertEquals(
                "continue",
                (body["share_mode"] as? kotlinx.serialization.json.JsonPrimitive)?.content,
            )
        } finally {
            server.close()
        }
    }

    @Test
    fun `refused share returns null`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse.Builder().code(401).body("{}").build())
        server.start()
        try {
            assertNull(serverApi(server).shareChat("c1", null))
        } finally {
            server.close()
        }
    }
}