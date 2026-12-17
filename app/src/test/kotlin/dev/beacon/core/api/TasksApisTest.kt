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
 * B3 tasks wire fixtures (docs/protocol-notes.md §Tasks — verified against
 * the open-webui clone 2026-12-17). The shapes below are transcribed from
 * routers/tasks.py + models/tasks.py: TaskListResponse{tasks,total,has_more}
 * (:59-62), TaskResponse adds folder/user/assignee/chat_count/write_access/
 * tags (:49-56), TaskModel timestamps are epoch SECONDS (models/tasks.py:151-176).
 * Update is a POST with fields-set semantics (:404) — only present fields count.
 * The tag DELETE carries a JSON BODY {name} (:364-374). Assignees is a BARE
 * list (:236-259). Unknown keys must never break decode (schema velocity).
 */
class TasksApisTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    /** Full TaskResponse row — every optional key present (routers/tasks.py:49-56). */
    private val fullTaskJson = """
        {
          "id": "t-1", "folder_id": "f-1", "number": 3, "user_id": "u-1",
          "title": "Ship Beacon", "description": "B3 surface",
          "status": "in_progress", "priority": "high",
          "assignee_id": "u-2", "due_date": "2026-12-31",
          "status_at": 1765929600, "status_durations": null,
          "started_at": 1765929600, "completed_at": null, "canceled_at": null,
          "data": null, "meta": null,
          "created_at": 1765843200, "updated_at": 1765929600,
          "folder": {"id": "f-1", "user_id": "u-1", "name": "Work", "icon": null,
            "statuses": [{"id": "todo", "name": "To do", "glyph": "todo", "color": "gray"}]},
          "user": {"id": "u-1", "name": "Tony"},
          "assignee": {"id": "u-2", "name": "Sam"},
          "chat_count": 2, "write_access": true,
          "tags": [{"id": "tag-1", "name": "mobile", "color": "blue"}],
          "future_key": {"nested": [1, 2]}
        }
    """.trimIndent()

    /**
     * Minimal row — required TaskModel fields only (id, folder_id, number,
     * user_id, title, status, status_at, created_at, updated_at). Every
     * optional key absent; decode must yield safe defaults, never a crash.
     */
    private val minimalTaskJson = """
        {"id": "t-2", "folder_id": "f-1", "number": 4, "user_id": "u-1",
         "title": "Bare", "status": "todo", "status_at": 1765929600,
         "created_at": 1765929600, "updated_at": 1765929600}
    """.trimIndent()

    private fun jsonRows(body: String) = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "application/json")
        .body(body)
        .build()

    private fun serverApi(server: MockWebServer) = TasksApis(
        client = okhttp3.OkHttpClient(),
        json = json,
        source = InstanceSource { server.url("/").toString().trimEnd('/') },
    )

    @Test
    fun `list decodes the full TaskResponse shape with epoch-second timestamps`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            jsonRows("""{"tasks": [$fullTaskJson], "total": 1, "has_more": false}"""),
        )
        server.start()
        try {
            val page = serverApi(server).tasks(page = 1)
            assertEquals(1, page.total)
            assertEquals(false, page.has_more)
            val task = page.tasks.single()
            assertEquals("t-1", task.id)
            assertEquals("Ship Beacon", task.title)
            assertEquals("in_progress", task.status)
            assertEquals("high", task.priority)
            // Timestamps arrive epoch SECONDS (models/tasks.py:151-176) — the
            // API layer must NOT rescale; SurfaceWriteScreens.epochToMillis does.
            assertEquals(1765843200L, task.created_at)
            assertEquals(1765929600L, task.updated_at)
            // TaskResponse extras.
            assertEquals("Work", task.folder?.name)
            assertEquals("todo", task.folder?.statuses?.single()?.id)
            assertEquals("todo", task.folder?.statuses?.single()?.glyph)
            assertEquals("Sam", task.assignee?.name)
            assertEquals(2, task.chat_count)
            assertEquals(true, task.write_access)
            assertEquals("mobile", task.tags.single().name)
            // Schema velocity: future_key must be ignored, not decoded.
        } finally {
            server.close()
        }
    }

    @Test
    fun `list tolerates a minimal task row with absent optional keys`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            jsonRows("""{"tasks": [$minimalTaskJson], "total": 1, "has_more": false}"""),
        )
        server.start()
        try {
            val task = serverApi(server).tasks().tasks.single()
            assertEquals("t-2", task.id)
            assertEquals("", task.description.orEmpty())
            assertEquals(null, task.priority)
            assertEquals(null, task.assignee_id)
            assertEquals(null, task.due_date)
            assertEquals(null, task.folder)
            assertEquals(0, task.chat_count)
            assertEquals(emptyList<TaskTagRow>(), task.tags)
        } finally {
            server.close()
        }
    }

    @Test
    fun `createTask posts only folder_id and title when description is absent`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(fullTaskJson))
        server.start()
        try {
            serverApi(server).createTask("f-1", "Ship Beacon", null)
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/tasks/create", recorded.url.encodedPath)
            val body = recorded.body!!.utf8()
            assertTrue(body.contains("\"folder_id\":\"f-1\""))
            assertTrue(body.contains("\"title\":\"Ship Beacon\""))
            // An omitted description must NOT be sent as null — TaskForm only
            // considers present fields (models/tasks.py:193-213).
            assertFalse(body.contains("description"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `updateTask posts only the present fields to the id update route`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(fullTaskJson))
        server.start()
        try {
            val body = buildJsonObject { put("status", "done") }
            serverApi(server).updateTask("t-1", body)
            val recorded = server.takeRequest()
            // NOT PATCH — the route is a POST (routers/tasks.py:395).
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/tasks/id/t-1/update", recorded.url.encodedPath)
            val sent = recorded.body!!.utf8()
            assertTrue(sent.contains("\"status\":\"done\""))
            // Fields-set semantics: absent keys must stay absent (a null would
            // CLEAR the field server-side, routers/tasks.py:404).
            assertFalse(sent.contains("assignee_id"))
            assertFalse(sent.contains("priority"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `deleteTask issues DELETE and returns the bare true`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json")
                .body("true")
                .build(),
        )
        server.start()
        try {
            assertTrue(serverApi(server).deleteTask("t-1"))
            val recorded = server.takeRequest()
            assertEquals("DELETE", recorded.method)
            assertEquals("/api/v1/tasks/id/t-1/delete", recorded.url.encodedPath)
        } finally {
            server.close()
        }
    }

    @Test
    fun `removeTag carries a JSON body with the tag name`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            jsonRows("""[{"id": "tag-2", "name": "backend", "color": "amber"}]"""),
        )
        server.start()
        try {
            val tags = serverApi(server).removeTag("t-1", "mobile")
            val recorded = server.takeRequest()
            assertEquals("DELETE", recorded.method)
            assertEquals("/api/v1/tasks/id/t-1/tags", recorded.url.encodedPath)
            // The DELETE has a BODY (routers/tasks.py:364-374) — native clients
            // must not skip it or the server sees no name.
            assertEquals("""{"name":"mobile"}""", recorded.body!!.utf8())
            assertEquals("backend", tags.single().name)
        } finally {
            server.close()
        }
    }

    @Test
    fun `addTag posts the name and decodes the refreshed bare list`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            jsonRows("""[{"id": "tag-1", "name": "mobile", "color": null}]"""),
        )
        server.start()
        try {
            val tags = serverApi(server).addTag("t-1", "mobile")
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/tasks/id/t-1/tags", recorded.url.encodedPath)
            assertTrue(recorded.body!!.utf8().contains("\"name\":\"mobile\""))
            assertEquals("mobile", tags.single().name)
            assertEquals(null, tags.single().color)
        } finally {
            server.close()
        }
    }

    @Test
    fun `assignees decodes the bare list shape`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            jsonRows("""[{"id": "u-2", "name": "Sam"}, {"id": "u-3", "name": null, "extra": 1}]"""),
        )
        server.start()
        try {
            val assignees = serverApi(server).assignees("f-1")
            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertTrue(recorded.url.encodedPath.startsWith("/api/v1/tasks/assignees"))
            assertEquals("f-1", recorded.url.queryParameter("folder_id"))
            assertEquals(2, assignees.size)
            assertEquals("Sam", assignees[0].name)
            assertEquals(null, assignees[1].name)
        } finally {
            server.close()
        }
    }
}