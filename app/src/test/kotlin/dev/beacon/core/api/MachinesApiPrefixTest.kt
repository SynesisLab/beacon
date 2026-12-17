package dev.beacon.core.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * v0.14.0 renamed the REST surface terminals → machines:
 * `machines.router` is mounted at `/api/v1/machines` (main.py:835) and the old
 * `/api/v1/terminals/` prefix is NOT mounted — it falls into the SPA history
 * fallback and answers **200 HTML** (device evidence 2026-11-03, kept in
 * docs/protocol-notes.md). Pre-0.14 servers are the mirror image. The probe
 * must therefore key on Content-Type, never on status, and the machine list
 * rows decode with the NEW v0.14.0 fields (template_id/scope/config —
 * machines.py:545-557) as well as the old three-field shape.
 */
class MachinesApiPrefixTest {

    private val json = Json { ignoreUnknownKeys = true }

    /** v0.14.0 rows: {id,url,name,template_id,scope,config} (machines.py:545-557). */
    private val machinesJson = """
        [
          {"id":"m-1","url":"https://box.local:8080","name":"workshop",
           "template_id":null,"scope":"user","config":{"chat_uploads":true}},
          {"id":"m-2","url":"","name":"home-managed","template_id":"tpl-9",
           "scope":"group","config":{"chat_uploads":false}}
        ]
    """.trimIndent()

    /** Pre-0.14 rows: {id,url,name} only — the old terminals list shape. */
    private val legacyMachinesJson = """
        [{"id":"ts-1","url":"","name":"legacy-box"}]
    """.trimIndent()

    private val spaHtml = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "text/html; charset=utf-8")
        .body("<!doctype html><html><body><div id=\"app\"></div></body></html>")
        .build()

    private fun jsonRows(body: String) = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "application/json")
        .body(body)
        .build()

    @Test
    fun `v014 server resolves the machines prefix and decodes new rows`() = runTest {
        val server = MockWebServer()
        // TWO responses for /api/v1/machines/: the probe (prefix resolution)
        // AND the list call itself. The fallback response must NOT be reached.
        server.enqueue(jsonRows(machinesJson)) // probe /api/v1/machines/
        server.enqueue(jsonRows(machinesJson)) // list /api/v1/machines/
        server.enqueue(jsonRows(legacyMachinesJson)) // unreachable on v0.14
        server.start()
        try {
            val api = MachinesApi(
                client = okhttp3.OkHttpClient(),
                json = json,
                source = InstanceSource { server.url("/").toString().trimEnd('/') },
            )
            val machines = api.servers()
            assertEquals(2, machines.size)
            assertEquals("m-1", machines[0].id)
            assertEquals("user", machines[0].scope)
            assertEquals(true, machines[0].config?.get("chat_uploads")?.let { (it as kotlinx.serialization.json.JsonPrimitive).content.toBoolean() })
            // Owned machine: url is "" — never assume a direct URL.
            assertEquals("", machines[1].url)
            assertEquals("tpl-9", machines[1].template_id)
            // SINGLE slash: the bare prefix, no trailing "//" (SPA-fallback trap).
            val firstPath = server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)!!.url.encodedPath
            assertEquals("/api/v1/machines/", firstPath)
        } finally {
            server.close()
        }
    }

    @Test
    fun `pre-014 server falls back to the terminals prefix on HTML SPA response`() = runTest {
        val server = MockWebServer()
        // Probe machines/ → 200 HTML (SPA fallback, NOT mounted) → probe
        // terminals/ → JSON → cached → list terminals/.
        server.enqueue(spaHtml) // /api/v1/machines/ → 200 HTML (NOT mounted)
        server.enqueue(jsonRows(legacyMachinesJson)) // probe /api/v1/terminals/
        server.enqueue(jsonRows(legacyMachinesJson)) // list /api/v1/terminals/
        server.start()
        try {
            val api = MachinesApi(
                client = okhttp3.OkHttpClient(),
                json = json,
                source = InstanceSource { server.url("/").toString().trimEnd('/') },
            )
            val machines = api.servers()
            assertEquals(1, machines.size)
            assertEquals("ts-1", machines[0].id)
            val paths = listOf(
                server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)!!.url.encodedPath,
                server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)!!.url.encodedPath,
            )
            assertEquals(listOf("/api/v1/machines/", "/api/v1/terminals/"), paths)
        } finally {
            server.close()
        }
    }

    @Test
    fun `resolved prefix is cached — later calls hit the same router once`() = runTest {
        val server = MockWebServer()
        // Probe + list both hit /api/v1/machines/; the cwd call must reuse the
        // cached prefix WITHOUT a second probe (no extra request).
        server.enqueue(jsonRows(machinesJson)) // probe /api/v1/machines/
        server.enqueue(jsonRows(machinesJson)) // list /api/v1/machines/
        server.enqueue(jsonRows("""{"cwd":"/home/user"}""")) // files/cwd
        server.start()
        try {
            val api = MachinesApi(
                client = okhttp3.OkHttpClient(),
                json = json,
                source = InstanceSource { server.url("/").toString().trimEnd('/') },
            )
            api.servers()
            val cwd = api.cwd("m-1")
            assertEquals("/home/user", cwd)
            val paths = (1..3).map {
                server.takeRequest(5, java.util.concurrent.TimeUnit.SECONDS)!!.url.encodedPath
            }
            // Exactly three requests: probe, list, cwd — no re-probe in between.
            assertEquals(listOf("/api/v1/machines/", "/api/v1/machines/", "/api/v1/machines/m-1/files/cwd"), paths)
        } finally {
            server.close()
        }
    }
}