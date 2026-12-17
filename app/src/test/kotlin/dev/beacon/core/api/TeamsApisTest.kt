package dev.beacon.core.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B6 teams wire fixtures (docs/protocol-notes.md §Teams — verified against
 * the open-webui clone 2026-12-17). GET /api/v1/teams/ returns a BARE
 * list[TeamResponse] (routers/teams.py:84-89) whose `role` is the CALLER's
 * role ('owner' via an ancestor team, or null when not a member —
 * models/teams.py:202-205); timestamps are epoch SECONDS (models/teams.py:344).
 * ONLY members wraps: {items,total} (routers/teams.py:135-142). Members
 * add/remove/role ride UserIdsForm{user_ids} (:76-82); remove answers an
 * OPTIONAL TeamResponse — a bare `null` body is legitimate (:264-289).
 * Member picking rides GET /api/v1/users/search → {users,total}
 * (routers/users.py:170-177).
 */
class TeamsApisTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    /** Full TeamResponse — TeamModel fields (models/teams.py:64-86) + the
     *  access extras member_count + role (:202-205). Timestamps epoch SECONDS. */
    private val fullTeamJson = """
        {
          "id": "t-1", "parent_id": null, "user_id": "u-1", "name": "Core team",
          "identifier": "CORE", "description": "The main team",
          "is_private": false,
          "permissions": {"manage_team": "owner", "manage_members": "owner", "manage_pins": "owner"},
          "data": {"keep": true}, "meta": {"owner_note": "keep"},
          "created_at": 1765843200, "updated_at": 1765843200,
          "archived_at": null, "archived_by": null,
          "member_count": 3, "role": "owner",
          "future_key": {"nested": [1, 2]}
        }
    """.trimIndent()

    /** Minimal TeamResponse — a team the caller is NOT a member of: role
     *  absent/null, member_count absent (models/teams.py:204). */
    private val nonMemberTeamJson = """
        {"id": "t-2", "user_id": "u-9", "name": "Public team", "is_private": false,
         "created_at": 1765843200, "updated_at": 1765843200}
    """.trimIndent()

    private fun jsonRows(body: String) = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "application/json")
        .body(body)
        .build()

    private fun serverApi(server: MockWebServer) = TeamsApis(
        client = okhttp3.OkHttpClient(),
        json = json,
        source = InstanceSource { server.url("/").toString().trimEnd('/') },
    )

    @Test
    fun `teams decodes the BARE list with role and member count`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""[$fullTeamJson, $nonMemberTeamJson]"""))
        server.start()
        try {
            val rows = serverApi(server).teams()
            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/api/v1/teams/", recorded.url.encodedPath)
            assertEquals(2, rows.size)
            val full = rows[0]
            assertEquals("t-1", full.id)
            assertEquals("CORE", full.identifier)
            assertEquals(false, full.is_private)
            assertEquals(3, full.member_count)
            assertEquals("owner", full.role)
            // Timestamps arrive epoch SECONDS (models/teams.py:344) — the API
            // layer keeps them raw; epochToMillis rescales by magnitude.
            assertEquals(1765843200L, full.created_at)
            // Schema velocity: permissions/data/meta survive as JsonElement,
            // future_key ignored, never crash.
            assertEquals("{\"keep\":true}", full.data?.toString()?.replace(" ", ""))
            // Non-member row: role null, member_count null, no crash.
            val bare = rows[1]
            assertEquals("t-2", bare.id)
            assertNull(bare.role)
            assertNull(bare.member_count)
            assertNull(bare.identifier)
        } finally {
            server.close()
        }
    }

    @Test
    fun `teams archived swaps the query flag`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("[]"))
        server.start()
        try {
            serverApi(server).teams(archived = true)
            val recorded = server.takeRequest()
            assertEquals("/api/v1/teams/", recorded.url.encodedPath)
            assertEquals("true", recorded.url.queryParameter("archived"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `joinable decodes the BARE list`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""[$nonMemberTeamJson]"""))
        server.start()
        try {
            val rows = serverApi(server).joinable()
            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/api/v1/teams/joinable", recorded.url.encodedPath)
            assertEquals(1, rows.size)
            assertEquals("Public team", rows[0].name)
        } finally {
            server.close()
        }
    }

    @Test
    fun `members decodes the wrapped items-total with query params`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(
            """{"items": [{"id": "u-1", "name": "Tony", "email": "t@x.io", "role": "owner"},
                          {"id": "u-2", "name": "Sam", "email": "s@x.io", "role": "member"}],
               "total": 2}"""
        ))
        server.start()
        try {
            val page = serverApi(server).members("t-1", query = "ton", page = 2)
            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/api/v1/teams/id/t-1/members", recorded.url.encodedPath)
            assertEquals("2", recorded.url.queryParameter("page"))
            assertEquals("ton", recorded.url.queryParameter("query"))
            assertEquals(2, page.total)
            assertEquals("Tony", page.items[0].name)
            assertEquals("owner", page.items[0].role)
            assertEquals("member", page.items[1].role)
        } finally {
            server.close()
        }
    }

    @Test
    fun `create sends the TeamForm body`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(fullTeamJson))
        server.start()
        try {
            val api = serverApi(server)
            api.create(
                buildJsonObject {
                    put("name", "Core team")
                    put("is_private", false)
                    put("identifier", "CORE")
                },
            )
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/teams/create", recorded.url.encodedPath)
            val body = recorded.body!!.utf8()
            assertEquals("{\"name\":\"Core team\",\"is_private\":false,\"identifier\":\"CORE\"}", body)
        } finally {
            server.close()
        }
    }

    @Test
    fun `addMembers sends the user_ids form`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(fullTeamJson))
        server.start()
        try {
            serverApi(server).addMembers("t-1", listOf("u-2", "u-3"))
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/teams/id/t-1/members/add", recorded.url.encodedPath)
            assertEquals("{\"user_ids\":[\"u-2\",\"u-3\"]}", recorded.body!!.utf8())
        } finally {
            server.close()
        }
    }

    @Test
    fun `removeMembers decodes a bare null body`() = runTest {
        val server = MockWebServer()
        // FastAPI Optional[TeamResponse] can serialize a BARE null (:264-289).
        server.enqueue(jsonRows("null"))
        server.start()
        try {
            val result = serverApi(server).removeMembers("t-1", listOf("u-1"))
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/teams/id/t-1/members/remove", recorded.url.encodedPath)
            assertEquals("{\"user_ids\":[\"u-1\"]}", recorded.body!!.utf8())
            assertNull(result)
        } finally {
            server.close()
        }
    }

    @Test
    fun `removeMembers decodes the team body when present`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(nonMemberTeamJson))
        server.start()
        try {
            val result = serverApi(server).removeMembers("t-1", listOf("u-2"))
            assertEquals("t-2", result?.id)
        } finally {
            server.close()
        }
    }

    @Test
    fun `setMemberRole sends user_ids plus role`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(fullTeamJson))
        server.start()
        try {
            serverApi(server).setMemberRole("t-1", listOf("u-2"), "owner")
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/teams/id/t-1/members/role", recorded.url.encodedPath)
            val body = recorded.body!!.utf8()
            assertEquals("{\"user_ids\":[\"u-2\"],\"role\":\"owner\"}", body)
        } finally {
            server.close()
        }
    }

    @Test
    fun `join posts an empty body`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(fullTeamJson))
        server.start()
        try {
            val row = serverApi(server).join("t-2")
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/teams/id/t-2/join", recorded.url.encodedPath)
            assertEquals("{}", recorded.body!!.utf8())
            assertEquals("t-1", row.id)
        } finally {
            server.close()
        }
    }

    @Test
    fun `searchUsers decodes the wrapped users-total`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(
            """{"users": [{"id": "u-2", "name": "Sam", "email": "s@x.io", "role": "user"},
                          {"id": "u-3", "name": "Lee", "email": "l@x.io", "role": "admin"}],
               "total": 2}"""
        ))
        server.start()
        try {
            val page = serverApi(server).searchUsers("sa")
            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/api/v1/users/search", recorded.url.encodedPath)
            assertEquals("sa", recorded.url.queryParameter("query"))
            assertEquals(2, page.total)
            assertEquals("Sam", page.users[0].name)
            assertTrue(page.users[1].role == "admin")
        } finally {
            server.close()
        }
    }
}