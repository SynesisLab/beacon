package dev.beacon.core.api

import dev.beacon.core.network.await
import dev.beacon.core.network.decodeJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

// ── B6 teams surface — wire proof in docs/protocol-notes.md §Teams
// (verified against the open-webui clone 2026-12-17) ──────────────────────────
// Mount: /api/v1/teams (main.py:827). Gate check_teams_enabled (routers/
// teams.py:37-40) raises 404 — NOT 403 — unless teams.enable (config default
// FALSE, config.py:2150). Non-admins additionally need the features.teams
// permission to CREATE (default False, config.py:2003 → 401 UNAUTHORIZED,
// routers/teams.py:97-101). Client flag: features.enable_teams (main.py:2531).
// GET / → a BARE list[TeamResponse] with an `archived` query (routers/teams.py:
// 84-89); TeamResponse = TeamModel + member_count + role, where role is
// 'owner' also when the caller owns an ancestor team and null when not a
// member (models/teams.py:202-205). GET /joinable → BARE list of public teams
// (:117-120). ONLY members wraps: {items,total} of {id,name,email,role}
// (:135-142; models/teams.py:214-223).
// TIMESTAMP NOTE: created_at/updated_at are epoch SECONDS (`int(time.time())`,
// models/teams.py:344 etc.) — NOT the ns unit of automations/calendar;
// epochToMillis normalizes by magnitude.
// POST /create — TeamForm{name*, identifier?, description?, parent_id?,
// is_private? (default True), permissions?, data?, meta?} (models/teams.py:
// 151-199); identifier pattern [A-Z][A-Z0-9_]{1,9} (:147-149).
// POST /id/{id}/update — TeamForm FIELDS-SET (models/teams.py:625+:
// model_fields_set — only sent fields apply); a non-owner may change only
// what owners opened via permissions (manage_team/manage_pins/manage_members,
// models/teams.py:133-146; routers/teams.py:211-227 → 401 otherwise).
// POST /id/{id}/members/add + /members/remove — UserIdsForm{user_ids: []}
// (routers/teams.py:76-78); remove → Optional[TeamResponse] (:264-289) — a
// member may remove THEMSELVES (leave) without manage_members (:273-275).
// POST /id/{id}/members/role — MemberRoleForm{user_ids*, role: member|owner}
// (:80-82); owner-only (:297).
// POST /id/{id}/join — NO body; anyone who can see a public team joins it,
// and joining also joins the teams above it (:253-262).
// Member picking rides GET /api/v1/users/search?query=&page= — available to
// EVERY verified user (routers/users.py:170-177) → {users,total} of
// UserInfoResponse (models/users.py:351-353, :327-337); the admin-only
// GET /api/v1/users?query= (routers/users.py:88-96) is NOT usable by owners.

/** models/teams.py:214-219 — a member row on the members list. */
@Serializable
data class TeamMemberUserRow(
    val id: String,
    val name: String = "",
    val email: String = "",
    val role: String = "member",
)

/** models/teams.py:202-205 — a member-list page; the ONLY wrapped response. */
@Serializable
data class TeamMemberPage(
    val items: List<TeamMemberUserRow> = emptyList(),
    val total: Int = 0,
)

/**
 * TeamResponse (models/teams.py:64-86 + :202-205). `role` is the CALLER's
 * role on this team ('member'|'owner', owner also via an ancestor) or null
 * when they are not a member; `permissions` opens capabilities to members
 * (models/teams.py:133-146). Timestamps are epoch SECONDS.
 */
@Serializable
data class TeamRow(
    val id: String,
    val parent_id: String? = null,
    val user_id: String = "",
    val name: String = "",
    val identifier: String? = null,
    val description: String? = null,
    val is_private: Boolean = true,
    val permissions: JsonElement? = null,
    val data: JsonElement? = null,
    val meta: JsonElement? = null,
    val created_at: Long? = null,
    val updated_at: Long? = null,
    val archived_at: Long? = null,
    val archived_by: String? = null,
    val member_count: Int? = null,
    val role: String? = null,
)

/** models/users.py:327-337 — the caller-searchable user row (users/search). */
@Serializable
data class TeamSearchUserRow(
    val id: String,
    val name: String = "",
    val email: String = "",
    val role: String = "",
)

/** models/users.py:351-353 — {users,total} from /users/search. */
@Serializable
data class TeamUserSearchPage(
    val users: List<TeamSearchUserRow> = emptyList(),
    val total: Int = 0,
)

@Singleton
class TeamsApis @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val source: InstanceSource,
) {
    private fun requireInstance(): String =
        source.instanceUrl() ?: throw OwuiApiException(0, null, "No connected instance")

    private fun url(path: String) = joinUrl(requireInstance(), path)

    /**
     * GET /api/v1/teams/ — a BARE list of the caller's teams (routers/teams.py:
     * 84-89); archived=true swaps in the archived set (:315-329).
     */
    suspend fun teams(archived: Boolean = false): List<TeamRow> {
        val path = if (archived) "/api/v1/teams/?archived=true" else "/api/v1/teams/"
        return withContext(Dispatchers.IO) {
            client.newCall(Request.Builder().url(url(path)).get().build())
                .await()
                .decodeJson(ListSerializer(TeamRow.serializer()), json)
        }
    }

    /** GET /api/v1/teams/joinable — public teams the caller may join (:117-120). */
    suspend fun joinable(): List<TeamRow> = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url("/api/v1/teams/joinable")).get().build())
            .await()
            .decodeJson(ListSerializer(TeamRow.serializer()), json)
    }

    /**
     * GET /api/v1/teams/id/{id}/members?query=&page= → the WRAPPED {items,total}
     * (routers/teams.py:135-142).
     */
    suspend fun members(teamId: String, query: String = "", page: Int = 1): TeamMemberPage {
        val enc = { v: String -> java.net.URLEncoder.encode(v, "UTF-8") }
        var path = "/api/v1/teams/id/$teamId/members?page=$page"
        if (query.isNotBlank()) path += "&query=${enc(query)}"
        return withContext(Dispatchers.IO) {
            client.newCall(Request.Builder().url(url(path)).get().build())
                .await()
                .decodeJson(TeamMemberPage.serializer(), json)
        }
    }

    /** POST /create — TeamForm (models/teams.py:151-199). */
    suspend fun create(form: JsonObject): TeamRow = postFor("/api/v1/teams/create", form)

    /**
     * POST /id/{id}/update — TeamForm FIELDS-SET (models/teams.py:625+): send
     * ONLY the edited fields; permissions sent replace ONLY those keys
     * (routers/teams.py:211-227 — non-owners may send manage_* openings).
     */
    suspend fun update(teamId: String, form: JsonObject): TeamRow =
        postFor("/api/v1/teams/id/$teamId/update", form)

    /**
     * POST /id/{id}/members/add {user_ids} → TeamResponse (routers/teams.py:
     * 238-251). Invited rows never count until joined (models/teams.py:105-107).
     */
    suspend fun addMembers(teamId: String, userIds: List<String>): TeamRow =
        postFor("/api/v1/teams/id/$teamId/members/add", userIdsForm(userIds))

    /**
     * POST /id/{id}/members/remove {user_ids} → OPTIONAL TeamResponse
     * (routers/teams.py:264-289) — decode null-tolerant; a member may remove
     * themselves (leave) without manage_members (:273-275).
     */
    suspend fun removeMembers(teamId: String, userIds: List<String>): TeamRow? =
        postForOrNull("/api/v1/teams/id/$teamId/members/remove", userIdsForm(userIds))

    /**
     * POST /id/{id}/members/role {user_ids, role: member|owner} → TeamResponse;
     * owner-only (routers/teams.py:291-313).
     */
    suspend fun setMemberRole(teamId: String, userIds: List<String>, role: String): TeamRow =
        postFor("/api/v1/teams/id/$teamId/members/role", buildJsonObject {
            put("user_ids", buildJsonArray { userIds.forEach { add(JsonPrimitive(it)) } })
            put("role", role)
        })

    /** POST /id/{id}/join — NO body (routers/teams.py:253-262). */
    suspend fun join(teamId: String): TeamRow =
        postFor("/api/v1/teams/id/$teamId/join", buildJsonObject { })

    /**
     * GET /api/v1/users/search?query=&page= — EVERY verified user (routers/
     * users.py:170-177) → {users,total}; the member picker rides this.
     */
    suspend fun searchUsers(query: String, page: Int = 1): TeamUserSearchPage {
        val enc = { v: String -> java.net.URLEncoder.encode(v, "UTF-8") }
        var path = "/api/v1/users/search?page=$page"
        if (query.isNotBlank()) path += "&query=${enc(query)}"
        return withContext(Dispatchers.IO) {
            client.newCall(Request.Builder().url(url(path)).get().build())
                .await()
                .decodeJson(TeamUserSearchPage.serializer(), json)
        }
    }

    private fun userIdsForm(userIds: List<String>): JsonObject = buildJsonObject {
        put("user_ids", buildJsonArray { userIds.forEach { add(JsonPrimitive(it)) } })
    }

    private suspend fun postFor(path: String, body: JsonObject): TeamRow =
        postForImpl(path, body, TeamRow.serializer())

    private suspend fun postForOrNull(path: String, body: JsonObject): TeamRow? {
        // The route may answer a BARE `null` body (FastAPI Optional[TeamResponse]);
        // decode the element first and map null instead of trusting the serializer.
        val element = postForImpl(path, body, JsonElement.serializer())
        return if (element is JsonNull) null else json.decodeFromJsonElement(TeamRow.serializer(), element)
    }

    private suspend fun <T> postForImpl(path: String, body: JsonObject, serializer: KSerializer<T>): T =
        withContext(Dispatchers.IO) {
            client.newCall(
                Request.Builder().url(url(path))
                    .post(body.encode().toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull()))
                    .build(),
            ).await().decodeJson(serializer, json)
        }

    private fun JsonObject.encode(): String = json.encodeToString(JsonObject.serializer(), this)
}