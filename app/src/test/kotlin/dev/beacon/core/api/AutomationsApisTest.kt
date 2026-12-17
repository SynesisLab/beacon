package dev.beacon.core.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B4 automations wire fixtures (docs/protocol-notes.md §Automations — verified
 * against the open-webui clone 2026-12-17). The shapes are transcribed from
 * routers/automations.py + models/automations.py: GET /list returns a BARE
 * {items,total} dict (:312) with a FIXED 30/page (:54) and NO has_more;
 * AutomationResponse adds last_run/user/write_access (:220-226) and the
 * webhook token is null for non-owners (:306); timestamps are epoch
 * NANOSECONDS (models/automations.py:246, :387, :440) — NOT the chats/tasks
 * seconds. Update is a POST FULL-REPLACE (:401; models :356-389). Delete
 * returns a bare boolean (:648). Unknown keys must never break decode.
 */
class AutomationsApisTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    /** Full AutomationResponse row — every optional key present (:220-226). */
    private val fullRowJson = """
        {
          "id": "a-1", "user_id": "u-1", "folder_id": "f-1",
          "name": "Daily digest",
          "data": {
            "triggers": [
              {"type": "schedule", "rrule": "FREQ=DAILY;BYHOUR=7"},
              {"type": "webhook", "token": "tok-abc", "allow_get": true}
            ],
            "action": {
              "type": "prompt", "prompt": "Summarize my inbox", "model_id": "gpt-4o",
              "machine": {"server_id": "m-1", "cwd": "/srv"},
              "target": {"type": "chat", "channel_id": null, "new_chat": true,
                         "chat_id": null, "new_thread": true, "thread_id": null}
            }
          },
          "meta": {"owner_note": "keep"},
          "is_active": true,
          "last_run_at": 1765929600000000000,
          "next_run_at": 1766016000000000000,
          "expires_at": 1768000000000000000,
          "state": {"cursor": 42},
          "created_at": 1765843200000000000,
          "updated_at": 1765929600000000000,
          "last_run": {"id": "r-1", "automation_id": "a-1", "chat_id": "c-1",
                       "status": "success", "error": null, "output": "done",
                       "created_at": 1765929600000000000},
          "next_runs": [1766016000000000000],
          "user": {"id": "u-1", "name": "Tony", "role": "admin", "email": "t@x.io"},
          "write_access": true,
          "future_key": {"nested": [1, 2]}
        }
    """.trimIndent()

    /**
     * Minimal row — required AutomationModel fields only (id, user_id, name,
     * data, is_active, created_at, updated_at; models/automations.py:180-196).
     * Every optional key absent; decode must yield safe defaults, never crash.
     */
    private val minimalRowJson = """
        {"id": "a-2", "user_id": "u-1", "name": "Bare", "data": {},
         "is_active": false, "created_at": 1765843200000000000,
         "updated_at": 1765843200000000000}
    """.trimIndent()

    private fun jsonRows(body: String) = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "application/json")
        .body(body)
        .build()

    private fun serverApi(server: MockWebServer) = AutomationsApis(
        client = okhttp3.OkHttpClient(),
        json = json,
        source = InstanceSource { server.url("/").toString().trimEnd('/') },
    )

    @Test
    fun `list decodes the full AutomationResponse shape with epoch-nanosecond timestamps`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""{"items": [$fullRowJson], "total": 1}"""))
        server.start()
        try {
            val page = serverApi(server).list(page = 1)
            assertEquals(1, page.total)
            val row = page.items.single()
            assertEquals("a-1", row.id)
            assertEquals("Daily digest", row.name)
            assertEquals(true, row.is_active)
            // Timestamps arrive epoch NANOSECONDS (models/automations.py:246) —
            // the API layer must NOT rescale; epochToMillis does by magnitude.
            assertEquals(1765843200000000000L, row.created_at)
            assertEquals(1765929600000000000L, row.last_run_at)
            assertEquals(1768000000000000000L, row.expires_at)
            // data: both trigger kinds + the action.
            assertEquals("schedule", row.data?.triggers?.get(0)?.type)
            assertEquals("FREQ=DAILY;BYHOUR=7", row.data?.triggers?.get(0)?.rrule)
            assertEquals("webhook", row.data?.triggers?.get(1)?.type)
            assertEquals("tok-abc", row.data?.triggers?.get(1)?.token)
            assertEquals(true, row.data?.triggers?.get(1)?.allow_get)
            assertEquals("prompt", row.data?.action?.type)
            assertEquals("gpt-4o", row.data?.action?.model_id)
            assertEquals("m-1", row.data?.action?.machine?.server_id)
            assertEquals("chat", row.data?.action?.target?.type)
            // Response extras.
            assertEquals("success", row.last_run?.status)
            assertEquals("Tony", row.user?.name)
            assertEquals(true, row.write_access)
            // meta/state stay arbitrary JSON (JsonElement).
            assertEquals("{\"owner_note\":\"keep\"}", row.meta?.toString()?.replace(" ", ""))
            // Schema velocity: future_key must be ignored, not decoded.
        } finally {
            server.close()
        }
    }

    @Test
    fun `list tolerates a minimal automation row with absent optional keys`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""{"items": [$minimalRowJson], "total": 1}"""))
        server.start()
        try {
            val row = serverApi(server).list().items.single()
            assertEquals("a-2", row.id)
            assertEquals(null, row.folder_id)
            assertEquals(false, row.is_active)
            assertEquals(emptyList<AutomationTrigger>(), row.data?.triggers)
            assertEquals(null, row.data?.action)
            assertEquals(null, row.meta)
            assertEquals(null, row.state)
            assertEquals(null, row.last_run)
            assertEquals(null, row.user)
            assertEquals(null, row.write_access)
        } finally {
            server.close()
        }
    }

    @Test
    fun `list rides the page query param against the bare items-total body`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""{"items": [], "total": 61}"""))
        server.start()
        try {
            val page = serverApi(server).list(page = 3)
            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/api/v1/automations/list", recorded.url.encodedPath)
            assertEquals("3", recorded.url.queryParameter("page"))
            assertEquals(61, page.total)
            assertEquals(emptyList<AutomationRow>(), page.items)
        } finally {
            server.close()
        }
    }

    @Test
    fun `create posts the AutomationForm to the create route`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(fullRowJson))
        server.start()
        try {
            val form = buildJsonObject {
                put("name", "Daily digest")
                put("is_active", true)
            }
            serverApi(server).create(form)
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/automations/create", recorded.url.encodedPath)
            val body = recorded.body!!.utf8()
            assertTrue(body.contains("\"name\":\"Daily digest\""))
            assertTrue(body.contains("\"is_active\":true"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `update posts the FULL form to the id update route — not PATCH`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(fullRowJson))
        server.start()
        try {
            // Full replace (models/automations.py:356-389): the caller must send
            // the complete form — is_active explicit, meta echoed.
            val form = buildJsonObject {
                put("name", "Renamed")
                put("is_active", false)
            }
            serverApi(server).update("a-1", form)
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/automations/a-1/update", recorded.url.encodedPath)
            val body = recorded.body!!.utf8()
            assertTrue(body.contains("\"name\":\"Renamed\""))
            assertTrue(body.contains("\"is_active\":false"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `toggle and run post to their id routes`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(fullRowJson))
        server.enqueue(jsonRows(fullRowJson))
        server.start()
        try {
            serverApi(server).toggle("a-1")
            val toggle = server.takeRequest()
            assertEquals("POST", toggle.method)
            assertEquals("/api/v1/automations/a-1/toggle", toggle.url.encodedPath)
            // The route takes NO body param (routers/automations.py:471-476) —
            // an empty JSON object parses safely everywhere.
            assertEquals("{}", toggle.body!!.utf8())

            serverApi(server).run("a-1")
            val run = server.takeRequest()
            assertEquals("POST", run.method)
            assertEquals("/api/v1/automations/a-1/run", run.url.encodedPath)
            assertEquals("{}", run.body!!.utf8())
        } finally {
            server.close()
        }
    }

    @Test
    fun `delete issues DELETE and returns the bare boolean`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json")
                .body("true")
                .build(),
        )
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json")
                .body("false")
                .build(),
        )
        server.start()
        try {
            assertTrue(serverApi(server).delete("a-1"))
            val recorded = server.takeRequest()
            assertEquals("DELETE", recorded.method)
            assertEquals("/api/v1/automations/a-1/delete", recorded.url.encodedPath)
            // A false result must surface as false — the route returns a bare
            // boolean (routers/automations.py:648).
            assertFalse(serverApi(server).delete("a-1"))
        } finally {
            server.close()
        }
    }
}
