package dev.beacon.core.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B7 skills wire fixtures (docs/protocol-notes.md §Skills — verified against
 * the open-webui clone 2026-12-17). GET /api/v1/skills/list → the WRAPPED
 * SkillAccessListResponse {items,total} with `write_access` per row
 * (routers/skills.py:77-135; models/skills.py:90-96). GET /id/{id} →
 * Optional[SkillDetailResponse] — the row + `content` (:289-333). Toggle sends
 * NO body (:457-507); DELETE answers a bare bool (:508-549). Timestamps are
 * epoch SECONDS (models/skills.py:198-199) and stay raw at the API layer.
 */
class SkillsApisTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    /** Full SkillAccessResponse (models/skills.py:90-92 over :71-82): list row
     *  WITHOUT content; timestamps epoch SECONDS; user owner reference. */
    private val fullSkillJson = """
        {
          "id": "s-1", "user_id": "u-1", "name": "Research helper",
          "description": "Summarizes sources",
          "meta": {"tags": ["research"], "i18n": null},
          "is_active": true,
          "access_grants": [{"principal_id": "g-1", "principal_type": "group", "permission": "write"}],
          "created_at": 1765843200, "updated_at": 1765843200,
          "version_id": "v-9",
          "user": {"id": "u-1", "name": "Ann", "email": "ann@example.com"},
          "write_access": true
        }
    """.trimIndent()

    /** Minimal row — no user, no write_access (absent → gate hides controls). */
    private val minimalSkillJson = """
        {"id": "s-2", "user_id": "u-2", "name": "Other skill", "is_active": false,
         "created_at": 1765843200, "updated_at": 1765843200}
    """.trimIndent()

    private fun jsonRows(body: String) = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "application/json")
        .body(body)
        .build()

    private fun serverApi(server: MockWebServer) = SkillsApis(
        client = okhttp3.OkHttpClient(),
        json = json,
        source = InstanceSource { server.url("/").toString().trimEnd('/') },
    )

    @Test
    fun `list decodes the wrapped page with write_access`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""{"items": [$fullSkillJson, $minimalSkillJson], "total": 2}"""))
        server.start()
        try {
            val page = serverApi(server).list()
            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/api/v1/skills/list", recorded.url.encodedPath)
            assertEquals("1", recorded.url.queryParameter("page"))
            assertEquals(2, page.items.size)
            assertEquals(2, page.total)
            val full = page.items[0]
            assertEquals("s-1", full.id)
            assertEquals("Research helper", full.name)
            assertEquals(true, full.is_active)
            assertEquals(true, full.write_access)
            assertEquals("Ann", full.user?.name)
            // Timestamps epoch SECONDS (models/skills.py:198-199) — raw.
            assertEquals(1765843200L, full.created_at)
            val minimal = page.items[1]
            // write_access absent → the UI gate (skillsCanWrite) hides controls.
            assertNull(minimal.write_access)
            assertNull(minimal.user)
            assertEquals(false, minimal.is_active)
        } finally {
            server.close()
        }
    }

    @Test
    fun `list forwards the query parameter`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""{"items": [], "total": 0}"""))
        server.start()
        try {
            serverApi(server).list(query = "research notes")
            val recorded = server.takeRequest()
            assertEquals("research notes", recorded.url.queryParameter("query"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `detail decodes the row plus content`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            jsonRows(
                """
                {"id": "s-1", "user_id": "u-1", "name": "Research helper",
                 "description": "Summarizes sources", "content": "# Instructions",
                 "meta": null, "is_active": true,
                 "created_at": 1765843200, "updated_at": 1765843200,
                 "write_access": true}
                """.trimIndent(),
            ),
        )
        server.start()
        try {
            val detail = serverApi(server).detail("s-1")
            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/api/v1/skills/id/s-1", recorded.url.encodedPath)
            assertEquals("s-1", detail?.id)
            assertEquals("# Instructions", detail?.content)
            assertEquals(true, detail?.write_access)
        } finally {
            server.close()
        }
    }

    @Test
    fun `detail maps a bare null body to null`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("null"))
        server.start()
        try {
            assertNull(serverApi(server).detail("missing"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `files decodes the summary wrapper`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            jsonRows(
                """
                {"version_id": "v-9",
                 "files": [{"path": "SKILL.md", "size": 128, "encoding": null},
                           {"path": "data/notes.md", "size": 512, "encoding": null}]}
                """.trimIndent(),
            ),
        )
        server.start()
        try {
            val files = serverApi(server).files("s-1")
            val recorded = server.takeRequest()
            assertEquals("/api/v1/skills/id/s-1/files", recorded.url.encodedPath)
            assertEquals("v-9", files.version_id)
            assertEquals(2, files.files.size)
            assertEquals("SKILL.md", files.files[0].path)
            assertEquals(128L, files.files[0].size)
        } finally {
            server.close()
        }
    }

    @Test
    fun `create posts the slugged SkillForm`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(fullSkillJson))
        server.start()
        try {
            val form = buildJsonObject {
                put("id", "research-helper")
                put("name", "Research Helper")
                put("description", "Summarizes sources")
                put("content", "# Instructions")
            }
            val row = serverApi(server).create(form)
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/skills/create", recorded.url.encodedPath)
            // The RESPONSE carries the stored id; the SENT body carries our
            // client-side slug (asserted below).
            assertEquals("s-1", row.id)
            val body = recorded.body!!.utf8()
            assertTrue(body.contains("\"id\":\"research-helper\""))
            assertTrue(body.contains("\"name\":\"Research Helper\""))
            assertTrue(body.contains("\"content\":\"# Instructions\""))
        } finally {
            server.close()
        }
    }

    @Test
    fun `update posts the full SkillForm to the id route`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(fullSkillJson))
        server.start()
        try {
            val form = buildJsonObject {
                put("id", "s-1")
                put("name", "Research helper")
                put("content", "# Updated")
            }
            serverApi(server).update("s-1", form)
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/skills/id/s-1/update", recorded.url.encodedPath)
            val body = recorded.body!!.utf8()
            assertTrue(body.contains("\"content\":\"# Updated\""))
        } finally {
            server.close()
        }
    }

    @Test
    fun `toggle posts an EMPTY body`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(fullSkillJson))
        server.start()
        try {
            serverApi(server).toggle("s-1")
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/skills/id/s-1/toggle", recorded.url.encodedPath)
            // The route takes no form_data (routers/skills.py:457-461) — the
            // body is empty JSON, never a guessed payload.
            assertEquals("", recorded.body!!.utf8())
        } finally {
            server.close()
        }
    }

    @Test
    fun `delete decodes the bare bool body`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("true"))
        server.start()
        try {
            assertTrue(serverApi(server).delete("s-1"))
            val recorded = server.takeRequest()
            assertEquals("DELETE", recorded.method)
            assertEquals("/api/v1/skills/id/s-1/delete", recorded.url.encodedPath)
        } finally {
            server.close()
        }
    }

    @Test
    fun `delete decodes a false body as false`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("false"))
        server.start()
        try {
            assertFalse(serverApi(server).delete("s-1"))
        } finally {
            server.close()
        }
    }
}