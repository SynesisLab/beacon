package dev.beacon.core.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B10 external-apps wire fixtures (docs/protocol-notes.md §Apps — verified
 * against the open-webui clone 2026-12-17). Every route returns a BARE body
 * and 404s while the gate is off (routers/apps.py:47-48). The api_key never
 * rides the wire back (Field(exclude=True), models/apps.py:38) — `configured`
 * is the only client-visible trace (utils/apps.py:229). Timestamps are ns.
 * POST/PATCH bodies are asserted field-by-field because the server validates
 * strictly (SecretStr for keys, scope subsets, xor action enforcement).
 */
class AppsApisTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    /** An installed app row (AppResponse, models/apps.py:248-257): the data
     *  blob carries url + manifest + granted_scopes + settings; the api_key
     *  is EXCLUDED — `configured` reflects it (utils/apps.py:229). */
    private val appJson = """
        {
          "connection_status": "connected",
          "id": "a1",
          "slug": "weather-bot",
          "name": "Weather Bot",
          "is_active": true,
          "configured": true,
          "data": {
            "url": "https://apps.example.com/weather",
            "manifest": {"id": "wb", "name": "Weather Bot", "description": "Live weather lookups", "public_key": "MCow", "requested_scopes": ["channels:messages:read", "channels:messages:write"]},
            "granted_scopes": ["channels:messages:read", "channels:messages:write"],
            "settings": {}
          },
          "created_at": 1765843200000000000,
          "updated_at": 1765843260000000000
        }
    """.trimIndent()

    private fun jsonRows(body: String) = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "application/json")
        .body(body)
        .build()

    private fun serverApi(server: MockWebServer) = AppsApis(
        client = okhttp3.OkHttpClient(),
        json = json,
        source = InstanceSource { server.url("/").toString().trimEnd('/') },
    )

    private fun JsonObject.str(key: String): String? =
        (this[key] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { p -> p !is kotlinx.serialization.json.JsonNull }?.content

    @Test
    fun `list decodes the bare app list with the data blob`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""[$appJson]"""))
        server.start()
        try {
            val rows = serverApi(server).list()
            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/api/v1/apps", recorded.url.encodedPath)
            assertEquals(1, rows.size)
            val row = rows[0]
            assertEquals("a1", row.id)
            assertEquals("weather-bot", row.slug)
            assertEquals("Weather Bot", row.name)
            assertTrue(row.is_active)
            assertTrue(row.configured)
            assertEquals("connected", row.connection_status)
            assertEquals(1765843200000000000L, row.created_at)
            // data blob survives raw for the rules to read.
            assertEquals("https://apps.example.com/weather", row.data?.str("url"))
            val manifest = row.data?.get("manifest") as? JsonObject
            assertEquals("Live weather lookups", manifest?.str("description"))
            assertEquals("MCow", manifest?.str("public_key"))
            // The api_key is NOT in the response — configured is the trace.
            assertNull(row.data?.str("api_key"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `list tolerates an app without a data blob`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""[{"id":"a2","slug":"x","name":"X","is_active":false,"configured":false,"data":null,"connection_status":"disconnected"}]"""))
        server.start()
        try {
            val rows = serverApi(server).list()
            assertNull(rows[0].data)
            assertEquals("disconnected", rows[0].connection_status)
        } finally {
            server.close()
        }
    }

    @Test
    fun `details decodes the admin access grants`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            jsonRows(
                """{"id":"a1","slug":"weather-bot","name":"Weather Bot","is_active":true,"configured":true,"data":{},"created_at":1765843200000000000,"updated_at":1765843260000000000,"connection_status":"connected","access_grants":[{"principal_type":"user","principal_id":"*","permission":"read"},{"principal_type":"group","principal_id":"g1","permission":"write"}]}""",
            ),
        )
        server.start()
        try {
            val row = serverApi(server).details("a1")
            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/api/v1/apps/a1", recorded.url.encodedPath)
            assertEquals(2, row.access_grants.size)
            assertEquals("user", row.access_grants[0].principal_type)
            assertEquals("*", row.access_grants[0].principal_id)
            assertEquals("group", row.access_grants[1].principal_type)
            assertEquals("write", row.access_grants[1].permission)
        } finally {
            server.close()
        }
    }

    @Test
    fun `previewManifest posts the form and decodes the manifest`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            jsonRows(
                """{"id":"wb","name":"Weather Bot","description":"Live weather lookups","profile_image_url":"https://apps.example.com/icon.png","public_key":"MCow","requested_scopes":["channels:messages:read","channels:messages:write"]}""",
            ),
        )
        server.start()
        try {
            val manifest = serverApi(server).previewManifest(
                appUrl = "https://apps.example.com/weather",
                apiKey = "secret-key",
                appId = "a1",
            )
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/apps/manifest/preview", recorded.url.encodedPath)
            val body = Json.parseToJsonElement(recorded.body!!.utf8()) as JsonObject
            assertEquals("https://apps.example.com/weather", body.str("url"))
            assertEquals("secret-key", body.str("api_key"))
            assertEquals("a1", body.str("app_id"))
            assertEquals("Weather Bot", manifest.name)
            assertEquals("https://apps.example.com/icon.png", manifest.profile_image_url)
            assertEquals(listOf("channels:messages:read", "channels:messages:write"), manifest.requested_scopes)
        } finally {
            server.close()
        }
    }

    @Test
    fun `previewManifest omits absent optional fields`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            jsonRows(
                """{"id":"wb","name":"X","description":"","public_key":"MCow","requested_scopes":[]}""",
            ),
        )
        server.start()
        try {
            serverApi(server).previewManifest(appUrl = "https://apps.example.com/x")
            val recorded = server.takeRequest()
            val body = Json.parseToJsonElement(recorded.body!!.utf8()) as JsonObject
            assertEquals("https://apps.example.com/x", body.str("url"))
            assertNull(body.str("api_key"))
            assertNull(body.str("app_id"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `create posts the full registration form`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(appJson))
        server.start()
        try {
            val row = serverApi(server).create(
                appUrl = "https://apps.example.com/weather",
                apiKey = "secret-key",
                slug = "weather-bot",
                manifest = AppManifestRow(
                    id = "wb",
                    name = "Weather Bot",
                    description = "Live weather lookups",
                    profile_image_url = null,
                    public_key = "MCow",
                    requested_scopes = listOf("channels:messages:read", "channels:messages:write"),
                ),
                grantedScopes = listOf("channels:messages:read", "channels:messages:write"),
            )
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/apps", recorded.url.encodedPath)
            val body = Json.parseToJsonElement(recorded.body!!.utf8()) as JsonObject
            assertEquals("https://apps.example.com/weather", body.str("url"))
            assertEquals("secret-key", body.str("api_key"))
            assertEquals("weather-bot", body.str("slug"))
            val manifest = body.get("manifest") as? JsonObject
            assertNotNull(manifest)
            assertEquals("wb", manifest?.str("id"))
            assertEquals("MCow", manifest?.str("public_key"))
            val scopes = (body["granted_scopes"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull {
                (it as? kotlinx.serialization.json.JsonPrimitive)?.content
            }
            assertEquals(listOf("channels:messages:read", "channels:messages:write"), scopes)
            // Default access grants: everyone can read (AppForm default,
            // models/apps.py:223-224).
            val grants = (body["access_grants"] as? kotlinx.serialization.json.JsonArray)
            assertNotNull(grants)
            assertEquals(1, grants?.size)
            val grant = grants?.get(0) as? JsonObject
            assertEquals("user", grant?.str("principal_type"))
            assertEquals("*", grant?.str("principal_id"))
            assertEquals("read", grant?.str("permission"))
            assertEquals("a1", row.id)
        } finally {
            server.close()
        }
    }

    @Test
    fun `update patches only the provided fields`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(appJson))
        server.start()
        try {
            serverApi(server).update(
                appId = "a1",
                isActive = false,
                name = "Weather Bot v2",
            )
            val recorded = server.takeRequest()
            assertEquals("PATCH", recorded.method)
            assertEquals("/api/v1/apps/a1", recorded.url.encodedPath)
            val body = Json.parseToJsonElement(recorded.body!!.utf8()) as JsonObject
            assertEquals("false", body.str("is_active"))
            assertEquals("Weather Bot v2", body.str("name"))
            assertNull(body.str("settings"))
            assertNull(body.str("manifest"))
            assertNull(body.str("granted_scopes"))
            assertNull(body.str("access_grants"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `connect posts the key form and decodes the connected row`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            jsonRows(
                """{"id":"a1","slug":"weather-bot","name":"Weather Bot","is_active":true,"configured":true,"data":{},"created_at":1765843200000000000,"updated_at":1765843300000000000,"connection_status":"connected"}""",
            ),
        )
        server.start()
        try {
            val row = serverApi(server).connect("a1", apiKey = "new-key")
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/apps/a1/connect", recorded.url.encodedPath)
            val body = Json.parseToJsonElement(recorded.body!!.utf8()) as JsonObject
            assertEquals("new-key", body.str("api_key"))
            assertEquals("connected", row.connection_status)
        } finally {
            server.close()
        }
    }

    @Test
    fun `interact posts the pair and decodes the reply with a message`() = runTest {
        val server = MockWebServer()
        server.enqueue(
            jsonRows(
                """{"type":"message","visibility":"channel","title":"","filename":"","content":"","actions":[],"embeds":[],"reply_to_id":null,"parent_id":null,"message":{"id":"m2","app_id":"a1","channel_id":"c1","content":"Forecast: sunny","data":null,"created_at":1765843400000000000,"updated_at":1765843400000000000}}""",
            ),
        )
        server.start()
        try {
            val result = serverApi(server).interact("a1", "m1", "act-1")
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/apps/a1/interactions", recorded.url.encodedPath)
            val body = Json.parseToJsonElement(recorded.body!!.utf8()) as JsonObject
            assertEquals("m1", body.str("message_id"))
            assertEquals("act-1", body.str("action_id"))
            assertEquals("message", result.type)
            assertEquals("channel", result.visibility)
            assertNotNull(result.message)
            assertEquals("m2", result.message?.str("id"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `interact decodes a plain ack`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""{"type":"ack"}"""))
        server.start()
        try {
            val result = serverApi(server).interact("a1", "m1", "act-1")
            assertEquals("ack", result.type)
            assertNull(result.message)
        } finally {
            server.close()
        }
    }

    @Test
    fun `uninstall deletes and returns the final row`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(appJson))
        server.start()
        try {
            serverApi(server).uninstall("a1")
            val recorded = server.takeRequest()
            assertEquals("DELETE", recorded.method)
            assertEquals("/api/v1/apps/a1", recorded.url.encodedPath)
        } finally {
            server.close()
        }
    }
}