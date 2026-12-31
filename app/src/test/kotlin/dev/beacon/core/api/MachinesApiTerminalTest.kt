package dev.beacon.core.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/** HTTP fixtures for the Open Terminal session routes used by TerminalShellClient. */
class MachinesApiTerminalTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun server(): MockWebServer = MockWebServer().apply { start() }

    private fun jsonRow(body: String) = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "application/json")
        .body(body)
        .build()

    private fun api(server: MockWebServer): MachinesApi = MachinesApi(
        client = okhttp3.OkHttpClient(),
        json = json,
        source = InstanceSource { server.url("/").toString().trimEnd('/') },
    )

    private fun request(server: MockWebServer) =
        server.takeRequest(5, TimeUnit.SECONDS)!!

    @Test
    fun `create terminal session posts no body and decodes id`() = runTest {
        val server = server()
        server.enqueue(jsonRow("""{"name":"box"}""")) // prefix probe
        server.enqueue(jsonRow("""{"id":"session-1"}"""))
        try {
            val session = api(server).createTerminalSession("m 1")
            assertNotNull(session)
            assertEquals("session-1", session!!.id)
            assertEquals("/api/v1/machines/", request(server).url.encodedPath)
            val post = request(server)
            assertEquals("POST", post.method)
            assertEquals("/api/v1/machines/m%201/api/terminals", post.url.encodedPath)
            assertEquals("", post.body!!.utf8())
        } finally {
            server.close()
        }
    }

    @Test
    fun `delete terminal session escapes the opaque id`() = runTest {
        val server = server()
        server.enqueue(jsonRow("""{"name":"box"}""")) // prefix probe
        server.enqueue(MockResponse.Builder().code(200).build())
        try {
            assertTrue(api(server).deleteTerminalSession("m-1", "s/ 1"))
            request(server) // prefix probe
            val delete = request(server)
            assertEquals("DELETE", delete.method)
            assertEquals("/api/v1/machines/m-1/api/terminals/s%2F%201", delete.url.encodedPath)
            assertEquals("", delete.body!!.utf8())
        } finally {
            server.close()
        }
    }

    @Test
    fun `terminal session revalidation reports http availability`() = runTest {
        val server = server()
        server.enqueue(jsonRow("""{"name":"box"}""")) // prefix probe
        server.enqueue(jsonRow("""{"id":"session-1"}"""))
        server.enqueue(MockResponse.Builder().code(404).build())
        try {
            val api = api(server)
            assertTrue(api.terminalSessionExists("m-1", "session-1"))
            assertFalse(api.terminalSessionExists("m-1", "session-1"))
            request(server) // prefix probe
            assertEquals("GET", request(server).method)
            assertEquals("GET", request(server).method)
        } finally {
            server.close()
        }
    }

    @Test
    fun `malformed create response is not a session`() = runTest {
        val server = server()
        server.enqueue(jsonRow("""{"name":"box"}""")) // prefix probe
        server.enqueue(jsonRow("""{"not_id":"session-1"}"""))
        try {
            assertNull(api(server).createTerminalSession("m-1"))
            request(server)
            request(server)
        } finally {
            server.close()
        }
    }
}
