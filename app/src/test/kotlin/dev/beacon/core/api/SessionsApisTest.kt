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
 * B11 session-management wire fixtures (docs/protocol-notes.md §Sessions —
 * verified against the open-webui clone 2026-12-17). The sessions router rides
 * the auths router (auths.py:93, prefix '/sessions'; auths mounts at
 * /api/v1/auths, main.py:802), so every route lives under
 * /api/v1/auths/sessions. GET answers a BARE list of live sessions only
 * (models/auth_sessions.py:78-95); the stamps are epoch SECONDS
 * (`int(time.time())`, models/auth_sessions.py:52) — unlike the ns apps
 * surfaces.
 */
class SessionsApisTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    /** A live session row (AuthSessions.list projection, models/auth_sessions.py:
     *  88-94): the client-chosen name + three epoch-SECOND stamps. The
     *  refresh_token_id and encrypted token never ride the wire. */
    private val sessionJson = """
        {
          "id": "550e8400-e29b-41d4-a716-446655440000",
          "name": "Beacon Android",
          "created_at": 1765843200,
          "updated_at": 1765843260,
          "expires_at": 1766448000
        }
    """.trimIndent()

    private fun jsonRows(body: String) = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "application/json")
        .body(body)
        .build()

    private fun serverApi(server: MockWebServer) = SessionsApis(
        client = okhttp3.OkHttpClient(),
        json = json,
        source = InstanceSource { server.url("/").toString().trimEnd('/') },
    )

    @Test
    fun `list decodes the bare session list`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""[$sessionJson]"""))
        server.start()
        try {
            val rows = serverApi(server).list()
            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/api/v1/auths/sessions", recorded.url.encodedPath)
            assertEquals(1, rows.size)
            val row = rows[0]
            assertEquals("550e8400-e29b-41d4-a716-446655440000", row.id)
            assertEquals("Beacon Android", row.name)
            assertEquals(1765843200L, row.created_at)
            assertEquals(1765843260L, row.updated_at)
            assertEquals(1766448000L, row.expires_at)
        } finally {
            server.close()
        }
    }

    @Test
    fun `list tolerates an empty list`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("[]"))
        server.start()
        try {
            assertTrue(serverApi(server).list().isEmpty())
        } finally {
            server.close()
        }
    }

    @Test
    fun `revoke deletes the session and reports status`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""{"status":true}"""))
        server.start()
        try {
            assertTrue(serverApi(server).revoke("550e8400-e29b-41d4-a716-446655440000"))
            val recorded = server.takeRequest()
            assertEquals("DELETE", recorded.method)
            assertEquals("/api/v1/auths/sessions/550e8400-e29b-41d4-a716-446655440000", recorded.url.encodedPath)
        } finally {
            server.close()
        }
    }

    @Test
    fun `deleteOAuthSession encodes the provider path segment`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("true"))
        server.start()
        try {
            assertTrue(serverApi(server).deleteOAuthSession("mcp:server-id"))
            val recorded = server.takeRequest()
            assertEquals("DELETE", recorded.method)
            // The ':' rides as %3A (encodeURIComponent parity,
            // IntegrationsMenu.svelte:795).
            assertEquals("/api/v1/auths/oauth/sessions/mcp%3Aserver-id", recorded.url.encodedPath)
        } finally {
            server.close()
        }
    }

    @Test
    fun `deleteOAuthSession reports a missing provider as false`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("false"))
        server.start()
        try {
            assertFalse(serverApi(server).deleteOAuthSession("google"))
        } finally {
            server.close()
        }
    }
}