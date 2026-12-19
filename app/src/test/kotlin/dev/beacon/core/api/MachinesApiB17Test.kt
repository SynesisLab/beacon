package dev.beacon.core.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B17 machine-streaming wire tests (gap-analysis §B17). The machine server
 * is the external "open_terminal" bridge — source NOT in the open-webui
 * clone — so the WEB CLIENT is the definitive shape spec:
 *
 * - features probe  GET  {prefix}/{id}/api/config      (index.ts:112-133)
 * - desktop caps    GET  {prefix}/{id}/desktop         (Desktop.svelte)
 * - browser CRUD    POST/PATCH/GET/DELETE {prefix}/{id}/browser/sessions[/{sid}]
 *                   (browser.ts:5-49) incl. the chrome-switch dance
 * - socket URLs     wss conversion + machine base      (socket.ts:44-49)
 * - frame proxy     {viewUrl}/frame/{scheme}/{host}{tail} (browser.ts:54-59)
 */
class MachinesApiB17Test {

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
        source = InstanceSource { base(server) },
    )

    /** MockWebServer binds localhost — derive the expected origin from it. */
    private fun base(server: MockWebServer): String = server.url("/").toString().trimEnd('/')

    // ---- feature probe (index.ts:112-133, Tabs.svelte:1880-1891) -----------

    @Test
    fun machine_features_decode_full_flags() = runTest {
        val server = server()
        server.enqueue(jsonRow("""{"name":"box"}""")) // prefix probe
        server.enqueue(jsonRow(
            """{"features":{"agents":true,"terminal":true,"browser":true,"desktop":true,"git":true,"events":true}}"""
        ))
        try {
            val flags = api(server).machineFeatures("m-1")
            assertTrue(flags.terminalSupported)
            assertTrue(flags.desktopSupported)
            assertTrue(flags.browserSupported)
            assertEquals("/api/v1/machines/",
                server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)!!.url.encodedPath)
            assertEquals("/api/v1/machines/m-1/api/config",
                server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)!!.url.encodedPath)
        } finally {
            server.close()
        }
    }

    @Test
    fun machine_features_missing_flags_mean_unsupported() = runTest {
        val server = server()
        server.enqueue(jsonRow("""{"name":"box"}""")) // prefix probe
        server.enqueue(jsonRow("""{"features":{"terminal":true}}"""))
        try {
            val flags = api(server).machineFeatures("m-1")
            assertTrue(flags.terminalSupported)       // terminal defaults enabled
            assertFalse(flags.desktopSupported)       // desktop must be === true
            assertFalse(flags.browserSupported)
        } finally {
            server.close()
        }
    }

    @Test
    fun machine_features_probe_failure_hides_everything() = runTest {
        val server = server()
        server.enqueue(jsonRow("""{"name":"box"}""")) // prefix probe
        server.enqueue(MockResponse.Builder().code(500).build()) // HTTP failure
        server.enqueue(MockResponse.Builder().code(200)
            .addHeader("Content-Type", "application/json")
            .body("not json at all").build()) // unparseable body
        try {
            val api = api(server)
            val failed = api.machineFeatures("m-1")
            assertFalse(failed.terminalSupported) // web resets all to false on failure
            assertFalse(failed.desktopSupported)
            assertFalse(failed.browserSupported)
            server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS) // probe
            server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS) // 500
            val malformed = api.machineFeatures("m-1")
            assertFalse(malformed.terminalSupported)
            assertFalse(malformed.desktopSupported)
        } finally {
            server.close()
        }
    }

    @Test
    fun machine_features_missing_object_keeps_terminal_default() = runTest {
        val server = server()
        server.enqueue(jsonRow("""{"name":"box"}""")) // prefix probe
        server.enqueue(jsonRow("""{"name":"box"}""")) // no features key at all
        server.enqueue(jsonRow("""{"features":"not-an-object"}""")) // wrong type
        try {
            val api = api(server)
            val noFeatures = api.machineFeatures("m-1")
            // Tabs.svelte:1888 reads features?.terminal !== false → missing = shown.
            assertTrue(noFeatures.terminalSupported)
            assertFalse(noFeatures.desktopSupported)
            assertFalse(noFeatures.browserSupported)
            val wrongType = api.machineFeatures("m-1")
            assertTrue(wrongType.terminalSupported)
            assertFalse(wrongType.desktopSupported)
            server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS) // probe
            server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS) // no-features config
            server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS) // wrong-type config
        } finally {
            server.close()
        }
    }

    // ---- desktop capabilities (Desktop.svelte reads exactly four) ----------

    @Test
    fun desktop_info_defaults_when_absent_or_failed() = runTest {
        val server = server()
        server.enqueue(jsonRow("""{"name":"box"}""")) // prefix probe
        server.enqueue(MockResponse.Builder().code(404).build())
        server.enqueue(jsonRow("""{}"""))
        server.enqueue(jsonRow("""{"transport":null,"audio":null,"clipboard":null,"cursor":null}"""))
        try {
            // ONE api instance: resolvedPrefix is per-instance, so each extra
            // instance would re-probe and exhaust the response queue.
            val api = api(server)
            val failed = api.desktopInfo("m-1")
            assertEquals("vnc", failed.transportOrDefault)
            assertTrue(failed.clipboardAvailable)   // clipboard !== false
            assertFalse(failed.audioAvailable)      // audio === true
            assertFalse(failed.hideCursor)          // cursor === true

            val empty = api.desktopInfo("m-1")
            assertEquals("vnc", empty.transportOrDefault)
            assertTrue(empty.clipboardAvailable)

            val nulls = api.desktopInfo("m-1")
            assertEquals("vnc", nulls.transportOrDefault)
            assertTrue(nulls.clipboardAvailable)
            assertFalse(nulls.audioAvailable)
            assertFalse(nulls.hideCursor)
        } finally {
            server.close()
        }
    }

    @Test
    fun desktop_info_reads_four_flags() = runTest {
        val server = server()
        server.enqueue(jsonRow("""{"name":"box"}""")) // prefix probe
        server.enqueue(jsonRow(
            """{"transport":"frames","audio":true,"clipboard":false,"cursor":true}"""
        ))
        try {
            val info = api(server).desktopInfo("m-1")
            assertEquals("frames", info.transportOrDefault)
            assertTrue(info.audioAvailable)
            assertFalse(info.clipboardAvailable)
            assertTrue(info.hideCursor)
        } finally {
            server.close()
        }
    }

    // ---- browser session CRUD + chrome dance (browser.ts:16-44) ------------

    @Test
    fun create_browser_session_plain_when_chrome_unavailable() = runTest {
        val server = server()
        server.enqueue(jsonRow("""{"name":"box"}""")) // prefix probe
        server.enqueue(jsonRow(
            """{"id":"b-1","token":"tok-1","url":"","title":"","mode":"proxy","chrome_available":false}"""
        ))
        try {
            val session = api(server).createBrowserSession("m-1", "https://example.com")
            assertNotNull(session)
            assertEquals("b-1", session!!.id)
            assertEquals("proxy", session.mode)
            server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS) // prefix probe
            val post = server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)
            // Only ONE session request beyond the probe (no PATCH dance).
            assertEquals("/api/v1/machines/m-1/browser/sessions", post!!.url.encodedPath)
            assertTrue(post.body!!.utf8().contains("\"url\":\"https://example.com\""))
        } finally {
            server.close()
        }
    }

    @Test
    fun create_browser_session_switches_to_chrome_when_available() = runTest {
        val server = server()
        server.enqueue(jsonRow("""{"name":"box"}""")) // prefix probe
        server.enqueue(jsonRow(
            """{"id":"b-1","token":"tok-1","url":"","title":"","mode":"proxy","chrome_available":true}"""
        ))
        server.enqueue(jsonRow(
            """{"id":"b-1","token":"tok-1","url":"","title":"","mode":"chrome","chrome_available":true}"""
        ))
        try {
            val session = api(server).createBrowserSession("m-1")
            assertNotNull(session)
            assertEquals("chrome", session!!.mode)
            server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS) // probe
            server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS) // POST
            val patch = server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals("PATCH", patch!!.method)
            assertEquals("/api/v1/machines/m-1/browser/sessions/b-1", patch.url.encodedPath)
            assertTrue(patch.body!!.utf8().contains("\"mode\":\"chrome\""))
        } finally {
            server.close()
        }
    }

    @Test
    fun create_browser_session_resets_to_proxy_when_chrome_fails() = runTest {
        val server = server()
        server.enqueue(jsonRow("""{"name":"box"}""")) // prefix probe
        server.enqueue(jsonRow(
            """{"id":"b-1","token":"tok-1","url":"","title":"","mode":"proxy","chrome_available":true}"""
        ))
        server.enqueue(MockResponse.Builder().code(500).build()) // PATCH chrome fails
        server.enqueue(jsonRow(
            """{"id":"b-1","token":"tok-1","url":"","title":"","mode":"proxy","chrome_available":true}"""
        ))
        try {
            val session = api(server).createBrowserSession("m-1")
            assertNotNull(session)
            assertEquals("proxy", session!!.mode)
            server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS) // probe
            server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS) // POST
            val failedPatch = server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals("PATCH", failedPatch!!.method)
            assertTrue(failedPatch.body!!.utf8().contains("\"mode\":\"chrome\""))
            val reset = server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals("PATCH", reset!!.method)
            assertTrue(reset.body!!.utf8().contains("\"mode\":\"proxy\""))
        } finally {
            server.close()
        }
    }

    @Test
    fun browser_session_get_and_delete() = runTest {
        val server = server()
        server.enqueue(jsonRow("""{"name":"box"}""")) // prefix probe
        server.enqueue(jsonRow(
            """{"id":"b-1","token":"tok-1","url":"https://x.test","title":"X","mode":"proxy","chrome_available":false}"""
        ))
        server.enqueue(MockResponse.Builder().code(200).build()) // DELETE
        try {
            val api = api(server)
            val session = api.getBrowserSession("m-1", "b-1")
            assertNotNull(session)
            assertEquals("X", session!!.title)
            val probe = server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals("/api/v1/machines/", probe!!.url.encodedPath)
            val get = server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals("GET", get!!.method)
            assertEquals("/api/v1/machines/m-1/browser/sessions/b-1", get.url.encodedPath)
            assertTrue(api.deleteBrowserSession("m-1", "b-1"))
            val delete = server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals("DELETE", delete!!.method)
            assertEquals("/api/v1/machines/m-1/browser/sessions/b-1", delete.url.encodedPath)
        } finally {
            server.close()
        }
    }

    @Test
    fun patch_browser_session_returns_updated_row() = runTest {
        val server = server()
        server.enqueue(jsonRow("""{"name":"box"}""")) // prefix probe
        server.enqueue(jsonRow(
            """{"id":"b-1","token":"tok-1","url":"https://x.test","title":"New","mode":"proxy","chrome_available":false}"""
        ))
        try {
            val session = api(server).patchBrowserSession(
                "m-1", "b-1",
                kotlinx.serialization.json.buildJsonObject {
                    put("title", kotlinx.serialization.json.JsonPrimitive("New"))
                    put("active", kotlinx.serialization.json.JsonPrimitive(true))
                },
            )
            assertNotNull(session)
            assertEquals("New", session!!.title)
            server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS) // probe
            val patch = server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)
            assertEquals("PATCH", patch!!.method)
            val body = patch.body!!.utf8()
            assertTrue(body.contains("\"title\":\"New\""))
            assertTrue(body.contains("\"active\":true"))
        } finally {
            server.close()
        }
    }

    // ---- socket + view URLs (socket.ts:44-49, browser.ts:51-52) -----------

    @Test
    fun machine_socket_url_is_wss_and_single_slashed() = runTest {
        val server = server()
        server.enqueue(jsonRow("""{"name":"box"}""")) // prefix probe
        val url = api(server).machineSocketUrl("m 1", "desktop/stream")
        // machineSocketUrl flips the instance scheme (socket.ts:45-46).
        assertEquals(
            base(server).replaceFirst("http", "ws") + "/api/v1/machines/m%201/desktop/stream",
            url,
        )
        val probe = server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)
        assertEquals("/api/v1/machines/", probe!!.url.encodedPath)
    }

    @Test
    fun browser_view_url_carries_id_and_token_escaped() = runTest {
        val server = server()
        server.enqueue(jsonRow("""{"name":"box"}""")) // prefix probe
        val api = api(server)
        // browserViewUrl keeps the http(s) scheme (browser.ts:50-51 derives it
        // from target.baseUrl); the WebSocket constructor flips the scheme
        // (ChromeBrowser.svelte:196-198) — same for the frame proxy iframe.
        val url = api.browserViewUrl(
            "m-1",
            BrowserSession(id = "b/1", token = "t ok", url = "", title = "", mode = "proxy", chrome_available = false),
        )
        assertEquals(
            "${base(server)}/api/v1/machines/m-1/browser/view/b%2F1/t%20ok",
            url,
        )
    }

    @Test
    fun web_socket_url_flips_scheme() {
        assertEquals("wss://host/x", MachinesApi.webSocketUrl("https://host/x"))
        assertEquals("ws://host/x", MachinesApi.webSocketUrl("http://host/x"))
        assertEquals("wss://host/x", MachinesApi.webSocketUrl("wss://host/x"))
    }

    // ---- frame proxy (browser.ts:54-59) ------------------------------------

    @Test
    fun frame_url_encodes_authority_and_keeps_tail() {
        assertEquals(
            "https://view.test/frame/https/example.com%3A8443/path?q=1#h",
            MachinesApi.frameUrl("https://view.test/", "https://example.com:8443/path?q=1#h"),
        )
        // Bare host: URL semantics give pathname "/".
        assertEquals(
            "https://view.test/frame/http/example.com/",
            MachinesApi.frameUrl("https://view.test", "http://example.com"),
        )
        // Scheme slash stripped: https: → https (slice(0,-1)).
        assertNull(MachinesApi.frameUrl("https://view.test", "example.com/no-scheme"))
        assertNull(MachinesApi.frameUrl("https://view.test", "https:///path"))
    }

    @Test
    fun escape_percent_escapes_spaces_and_reserved() {
        val api = MachinesApi(okhttp3.OkHttpClient(), json, InstanceSource { "https://host" })
        assertEquals("a%20b", api.escape("a b"))
        assertEquals("a%2Fb", api.escape("a/b"))
    }
}