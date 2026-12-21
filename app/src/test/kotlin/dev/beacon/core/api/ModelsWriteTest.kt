package dev.beacon.core.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C4 · models presets write wire fixtures (docs/protocol-notes.md §Models
 * write). ModelForm = {id, base_model_id?, name, meta, params, …}
 * (models/models.py:252-266); create (models.py:355) and update (:1188) answer
 * ModelModel | None — a refused write (no workspace.models permission) is a
 * 401 → null, never a crash. Toggle (:1139) takes the id as a QUERY param;
 * delete (:1344) is a POST with {id} in the body (NOT a DELETE).
 */
class ModelsWriteTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    private fun serverApi(server: MockWebServer) = WorkspaceApis(
        client = okhttp3.OkHttpClient(),
        json = json,
        source = InstanceSource { server.url("/").toString().trimEnd('/') },
    )

    private fun modelJson(id: String, name: String) =
        MockResponse.Builder()
            .code(200)
            .addHeader("Content-Type", "application/json")
            .body("""{"id": "$id", "name": "$name", "is_active": true, "write_access": true}""")
            .build()

    @Test
    fun `createModel posts the ModelForm and returns the new row`() = runTest {
        val server = MockWebServer()
        server.enqueue(modelJson("my-model", "My Model"))
        server.start()
        try {
            val row = serverApi(server).createModel("my-model", "gpt-4o", "My Model", "A preset")
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/models/create", recorded.url.encodedPath)
            val body = Json.parseToJsonElement(recorded.body!!.utf8()) as kotlinx.serialization.json.JsonObject
            assertEquals("my-model", (body["id"] as? kotlinx.serialization.json.JsonPrimitive)?.content)
            assertEquals("gpt-4o", (body["base_model_id"] as? kotlinx.serialization.json.JsonPrimitive)?.content)
            assertEquals("My Model", (body["name"] as? kotlinx.serialization.json.JsonPrimitive)?.content)
            // meta + params are REQUIRED by ModelForm (models.py:262-263).
            val meta = body["meta"] as? kotlinx.serialization.json.JsonObject
            assertEquals("A preset", (meta?.get("description") as? kotlinx.serialization.json.JsonPrimitive)?.content)
            assertTrue(body["params"] is kotlinx.serialization.json.JsonObject)
            assertEquals("my-model", row?.id)
            assertEquals(true, row?.is_active)
            assertEquals(true, row?.write_access)
        } finally {
            server.close()
        }
    }

    @Test
    fun `createModel omits base_model_id when null (admin-style create)`() = runTest {
        val server = MockWebServer()
        server.enqueue(modelJson("standalone", "Standalone"))
        server.start()
        try {
            serverApi(server).createModel("standalone", null, "Standalone", "")
            val recorded = server.takeRequest()
            val body = Json.parseToJsonElement(recorded.body!!.utf8()) as kotlinx.serialization.json.JsonObject
            assertNull(body["base_model_id"])
        } finally {
            server.close()
        }
    }

    @Test
    fun `updateModel posts to the model update route with the id in the body`() = runTest {
        val server = MockWebServer()
        server.enqueue(modelJson("my-model", "Renamed"))
        server.start()
        try {
            val row = serverApi(server).updateModel("my-model", "gpt-4o", "Renamed", "updated")
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/models/model/update", recorded.url.encodedPath)
            val body = Json.parseToJsonElement(recorded.body!!.utf8()) as kotlinx.serialization.json.JsonObject
            assertEquals("my-model", (body["id"] as? kotlinx.serialization.json.JsonPrimitive)?.content)
            assertEquals("Renamed", row?.name)
        } finally {
            server.close()
        }
    }

    @Test
    fun `toggleModel sends the id as an encoded query param`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse.Builder().code(200).body("""{"id": "org/model", "name": "X"}""").build())
        server.start()
        try {
            assertTrue(serverApi(server).toggleModel("org/model"))
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/models/model/toggle", recorded.url.encodedPath)
            // The id may contain `/` and `&` — the web encodes it
            // (apis/models.ts:294-297); queryParameter decodes back.
            assertEquals("org/model", recorded.url.queryParameter("id"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `deleteModel is a POST with the id in the body returning bool`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse.Builder().code(200).body("true").build())
        server.start()
        try {
            assertTrue(serverApi(server).deleteModel("my-model"))
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/models/model/delete", recorded.url.encodedPath)
            val body = Json.parseToJsonElement(recorded.body!!.utf8()) as kotlinx.serialization.json.JsonObject
            assertEquals("my-model", (body["id"] as? kotlinx.serialization.json.JsonPrimitive)?.content)
        } finally {
            server.close()
        }
    }

    @Test
    fun `refused create returns null (401, no workspace models permission)`() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse.Builder().code(401).body("{}").build())
        server.start()
        try {
            assertNull(serverApi(server).createModel("x", "b", "X", ""))
        } finally {
            server.close()
        }
    }

    @Test
    fun `workspaceModels decodes the list envelope with is_active and write_access`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            MockResponse.Builder()
                .code(200)
                .addHeader("Content-Type", "application/json")
                .body(
                    """{"items": [{"id": "m1", "name": "M1", "base_model_id": "gpt-4o", """ +
                        """"is_active": false, "write_access": true}], "total": 1}""",
                )
                .build(),
        )
        server.start()
        try {
            val rows = serverApi(server).workspaceModels()
            val recorded = server.takeRequest()
            assertEquals("/api/v1/models/list", recorded.url.encodedPath)
            assertEquals("1", recorded.url.queryParameter("page"))
            assertEquals(1, rows.size)
            assertEquals("m1", rows[0].id)
            assertEquals("gpt-4o", rows[0].base_model_id)
            assertEquals(false, rows[0].is_active)
            assertEquals(true, rows[0].write_access)
        } finally {
            server.close()
        }
    }
}