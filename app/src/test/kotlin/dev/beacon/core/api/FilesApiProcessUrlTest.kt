package dev.beacon.core.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FilesApiProcessUrlTest {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    @Test
    fun processUrlPostsVerifiedBodyAndDecodesAllResponseVariants() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json")
                .body(
                    """{"status":true,"type":"web","name":"https://example.com","url":"https://example.com","collection_name":"c1","content":"Hello"}""",
                )
                .build(),
        )
        server.start()
        try {
            val api = FilesApi(
                client = okhttp3.OkHttpClient(),
                json = json,
                source = InstanceSource { server.url("/").toString().trimEnd('/') },
            )
            val response = api.processUrl("https://example.com")
            val recorded = server.takeRequest()

            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/retrieval/process/url", recorded.url.encodedPath)
            assertEquals("true", recorded.url.queryParameter("process"))
            val body = Json.parseToJsonElement(recorded.body!!.utf8()) as JsonObject
            assertEquals(
                "https://example.com",
                (body["url"] as JsonPrimitive).content,
            )
            assertTrue(body.containsKey("collection_name"))
            assertEquals("web", response.type)
            assertEquals("Hello", response.content)
        } finally {
            server.close()
        }
    }

    @Test
    fun processUrlDecodesUploadedFileResponse() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json")
                .body(
                    """{"status":true,"type":"file","name":"a.txt","url":"https://example.com/a.txt","collection_name":"file-f1","file":{"id":"f1","meta":{"content_type":"text/plain","size":4}}}""",
                )
                .build(),
        )
        server.start()
        try {
            val api = FilesApi(
                client = okhttp3.OkHttpClient(),
                json = json,
                source = InstanceSource { server.url("/").toString().trimEnd('/') },
            )
            val response = api.processUrl("https://example.com/a.txt")
            assertEquals("file", response.type)
            assertEquals("f1", (response.file?.get("id") as JsonPrimitive).content)
        } finally {
            server.close()
        }
    }
}
