package dev.beacon.core.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B15 playground Images-tab wire fixture (docs/protocol-notes.md §Playground).
 * POST /api/v1/images/generations {prompt} → the uploaded image-file list
 * (images.py:544-551; each row {id, url, name, content_type} — upload_image
 * returns the dict at images.py:536-540). 403 when the server's
 * ENABLE_IMAGE_GENERATION is off (images.py:547-551).
 */
class PlaygroundApisTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    private fun serverApi(server: MockWebServer) = OwuiApi(
        client = okhttp3.OkHttpClient(),
        json = json,
        source = InstanceSource { server.url("/").toString().trimEnd('/') },
    )

    @Test
    fun `imageGenerations posts the prompt and decodes the url list`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse.Builder().code(200)
                .addHeader("Content-Type", "application/json")
                .body(
                    """[
                        {"id":"f1","url":"/api/v1/files/f1/content","name":"generated-image.png","content_type":"image/png"},
                        {"id":"f2","url":"/api/v1/files/f2/content","name":"generated-image.png","content_type":"image/png"}
                    ]"""
                )
                .build()
        )
        server.start()
        try {
            val urls = serverApi(server).imageGenerations("a red fox")
            assertEquals(listOf("/api/v1/files/f1/content", "/api/v1/files/f2/content"), urls)
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/images/generations", recorded.url.encodedPath)
            val body = Json.parseToJsonElement(recorded.body!!.utf8()) as kotlinx.serialization.json.JsonObject
            assertEquals("a red fox", (body["prompt"] as? kotlinx.serialization.json.JsonPrimitive)?.content)
        } finally {
            server.close()
        }
    }

    @Test
    fun `imageGenerations decodes an empty list`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("[]").build())
        server.start()
        try {
            assertTrue(serverApi(server).imageGenerations("nothing").isEmpty())
        } finally {
            server.close()
        }
    }

    @Test
    fun `imageGenerations surfaces a 403 (generation disabled) as an exception`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse.Builder().code(403)
                .addHeader("Content-Type", "application/json")
                .body("""{"detail":"Access prohibited"}""")
                .build()
        )
        server.start()
        try {
            val result = runCatching { serverApi(server).imageGenerations("blocked") }
            assertTrue(result.isFailure)
            assertEquals(403, (result.exceptionOrNull() as OwuiApiException).code)
        } finally {
            server.close()
        }
    }

    @Test
    fun `imageGenerations skips rows without a url`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse.Builder().code(200)
                .addHeader("Content-Type", "application/json")
                .body("""[{"id":"f1","name":"no-url.png"},{"id":"f2","url":"/api/v1/files/f2/content"}]""")
                .build()
        )
        server.start()
        try {
            val urls = serverApi(server).imageGenerations("partial")
            assertEquals(listOf("/api/v1/files/f2/content"), urls)
        } finally {
            server.close()
        }
    }
}