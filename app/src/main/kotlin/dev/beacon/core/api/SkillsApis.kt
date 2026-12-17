package dev.beacon.core.api

import dev.beacon.core.network.await
import dev.beacon.core.network.decodeJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

// ── B7 skills surface — wire proof in docs/protocol-notes.md §Skills
// (verified against the open-webui clone 2026-12-17) ──────────────────────────
// Mount: /api/v1/skills (main.py:822). NO global gate — the router is mounted
// unconditionally; access is per-user: the workspace permission `skills`
// (USER_PERMISSIONS_WORKSPACE_SKILLS_ACCESS, config default FALSE,
// config.py:1814-1815) — the web gates its Workspace tab with
// `role === 'admin' || permissions.workspace.skills` (Workspace.svelte:56),
// and the session payload carries `permissions` (auths.py:256; the nested
// dict is built by get_permissions, access_control/__init__.py:47-67).
// CREATE additionally accepts `workspace.skills_import` (routers/skills.py:219-226).
// GET / → BARE list[SkillUserResponse], query filter is CLIENT-side
// (routers/skills.py:55-75). GET /list → the WRAPPED SkillAccessListResponse
// {items,total} with `write_access` per row (30/page, :77-135).
// GET /id/{id} → Optional[SkillDetailResponse] = the list row + `content`
// (:289-333). POST /create + /id/{id}/update → SkillForm; create SLUGS the id
// server-side (lowercase, spaces→'-', `[a-z0-9_-]+` enforced, :230-236) and
// 401s without the permission (:219-226). POST /id/{id}/toggle — NO body →
// Optional[SkillModel] (:457-507). DELETE /id/{id}/delete → bool body
// (:508-549). GET /id/{id}/files → {version_id, files:[{path,size,encoding}]}
// (:550-563; utils/skill_files.py:345-346).
// TIMESTAMP NOTE: created_at/updated_at are epoch SECONDS (models/skills.py:198-199)
// — epochToMillis normalizes by magnitude.

/** models/skills.py:84-87 — the owner reference on list rows. */
@Serializable
data class SkillOwnerRow(
    val id: String = "",
    val name: String = "",
)

/**
 * SkillAccessResponse (models/skills.py:90-92 over :71-82): the list row.
 * NO content here — detail rides GET /id/{id}. `write_access` gates the
 * edit/toggle/delete controls; `meta` keeps i18n/tags raw (SkillMeta :41-43).
 */
@Serializable
data class SkillRow(
    val id: String,
    val user_id: String = "",
    val name: String = "",
    val description: String? = null,
    val meta: JsonElement? = null,
    val is_active: Boolean = true,
    val updated_at: Long? = null,
    val created_at: Long? = null,
    val user: SkillOwnerRow? = null,
    val write_access: Boolean? = null,
)

/** models/skills.py:94-96 — GET /id/{id} adds the content body. */
@Serializable
data class SkillDetailRow(
    val id: String,
    val user_id: String = "",
    val name: String = "",
    val description: String? = null,
    val content: String = "",
    val meta: JsonElement? = null,
    val is_active: Boolean = true,
    val updated_at: Long? = null,
    val created_at: Long? = null,
    val user: SkillOwnerRow? = null,
    val write_access: Boolean? = null,
)

/** utils/skill_files.py:345-346 — a file summary row. */
@Serializable
data class SkillFileSummary(
    val path: String = "",
    val size: Long? = null,
    val encoding: String? = null,
)

/** routers/skills.py:558-562 — the files response wrapper. */
@Serializable
data class SkillFilesResponse(
    val version_id: String? = null,
    val files: List<SkillFileSummary> = emptyList(),
)

/** models/skills.py:118-125 — the ONLY wrapped list response. */
@Serializable
data class SkillListPage(
    val items: List<SkillRow> = emptyList(),
    val total: Int = 0,
)

@Singleton
class SkillsApis @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val source: InstanceSource,
) {
    private fun requireInstance(): String =
        source.instanceUrl() ?: throw OwuiApiException(0, null, "No connected instance")

    private fun url(path: String) = joinUrl(requireInstance(), path)

    /**
     * GET /api/v1/skills/list?query=&page= → the WRAPPED {items,total} with
     * write_access (routers/skills.py:77-135). The BARE GET / (:55) filters
     * client-side and carries no write_access — the list route is the one to
     * ride.
     */
    suspend fun list(query: String = "", page: Int = 1): SkillListPage {
        val enc = { v: String -> java.net.URLEncoder.encode(v, "UTF-8") }
        var path = "/api/v1/skills/list?page=$page"
        if (query.isNotBlank()) path += "&query=${enc(query)}"
        return withContext(Dispatchers.IO) {
            client.newCall(Request.Builder().url(url(path)).get().build())
                .await()
                .decodeJson(SkillListPage.serializer(), json)
        }
    }

    /** GET /api/v1/skills/id/{id} → Optional[SkillDetailResponse] (:289-333). */
    suspend fun detail(skillId: String): SkillDetailRow? {
        val element = withContext(Dispatchers.IO) {
            client.newCall(Request.Builder().url(url("/api/v1/skills/id/$skillId")).get().build())
                .await()
                .decodeJson(JsonElement.serializer(), json)
        }
        return if (element is kotlinx.serialization.json.JsonNull) null
        else json.decodeFromJsonElement(SkillDetailRow.serializer(), element)
    }

    /** GET /api/v1/skills/id/{id}/files → {version_id, files[]} (:550-563). */
    suspend fun files(skillId: String): SkillFilesResponse = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url("/api/v1/skills/id/$skillId/files")).get().build())
            .await()
            .decodeJson(SkillFilesResponse.serializer(), json)
    }

    /**
     * POST /create — SkillForm{id*, name*, description?, content?}; the server
     * slugs the id (routers/skills.py:230-236) and 401s without
     * workspace.skills / workspace.skills_import (:219-226).
     */
    suspend fun create(form: JsonObject): SkillRow = postFor("/api/v1/skills/create", form)

    /**
     * POST /id/{id}/update — SkillForm again (id included in the body,
     * models/skills.py:103-116); write access or admin (routers/skills.py:349-360).
     */
    suspend fun update(skillId: String, form: JsonObject): SkillRow =
        postFor("/api/v1/skills/id/$skillId/update", form)

    /** POST /id/{id}/toggle — NO body (the route takes no form_data,
     *  routers/skills.py:457-461) → Optional[SkillModel]. OkHttp requires a
     *  RequestBody on POST — an empty one, never a guessed payload. */
    suspend fun toggle(skillId: String): SkillRow = postFor("/api/v1/skills/id/$skillId/toggle", null)

    /**
     * DELETE /id/{id}/delete → bool body (routers/skills.py:508-549) — decode
     * the body, never trust the 200 alone.
     */
    suspend fun delete(skillId: String): Boolean = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url("/api/v1/skills/id/$skillId/delete")).delete().build())
            .await()
            .decodeJson<Boolean>(json)
    }

    private suspend fun postFor(path: String, body: JsonObject?): SkillRow =
        withContext(Dispatchers.IO) {
            client.newCall(
                Request.Builder().url(url(path))
                    .post(
                        (body?.encode() ?: "")
                            .toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull()),
                    )
                    .build(),
            ).await().decodeJson(SkillRow.serializer(), json)
        }

    private fun JsonObject.encode(): String = json.encodeToString(JsonObject.serializer(), this)
}