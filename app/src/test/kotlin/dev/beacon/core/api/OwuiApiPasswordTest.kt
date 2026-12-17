package dev.beacon.core.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B12 password-change wire fixture (docs/protocol-notes.md §Password). The
 * route is POST /api/v1/auths/update/password {password*, new_password*} →
 * bool (auths.py:330-374). The CURRENT password is verified server-side (400 on
 * a mismatch); the new one passes validate_password (400). On success the
 * issued session is stale — the caller signs out (web parity
 * UpdatePassword.svelte).
 */
class OwuiApiPasswordTest {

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
    fun `updatePassword posts the pair and decodes the bool`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("true").build())
        server.start()
        try {
            assertTrue(serverApi(server).updatePassword("old-pw", "new-pw"))
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/auths/update/password", recorded.url.encodedPath)
            val body = Json.parseToJsonElement(recorded.body!!.utf8()) as kotlinx.serialization.json.JsonObject
            val str = { k: String -> (body[k] as? kotlinx.serialization.json.JsonPrimitive)?.content }
            assertEquals("old-pw", str("password"))
            assertEquals("new-pw", str("new_password"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `updatePassword decodes a false result`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "application/json").body("false").build())
        server.start()
        try {
            assertFalse(serverApi(server).updatePassword("old-pw", "new-pw"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `updatePassword surfaces a 400 incorrect-password as an exception`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse.Builder().code(400).addHeader("Content-Type", "application/json").body("""{"detail":"Incorrect password"}""").build())
        server.start()
        try {
            val result = runCatching { serverApi(server).updatePassword("wrong", "new-pw") }
            assertTrue(result.isFailure)
            assertEquals(400, (result.exceptionOrNull() as OwuiApiException).code)
        } finally {
            server.close()
        }
    }
}