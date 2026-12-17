package dev.beacon.core.api

import dev.beacon.core.network.await
import dev.beacon.core.network.decodeJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

// ── B3 tasks surface — wire proof in docs/protocol-notes.md §Tasks (verified
// against the open-webui clone 2026-12-17) ─────────────────────────────────
// Mount: /api/v1/tasks (main.py:828). EVERY route gated by tasks.enable via
// check_tasks_enabled (routers/tasks.py:42-46; config.py:2152 ENABLE_TASKS,
// default False) AND folder read permission.
// GET / → TaskListResponse {tasks, total, has_more} (routers/tasks.py:59-62);
// page-based, page>=1, fixed TASK_PAGE_SIZE=50 (models/tasks.py:53); default
// sort updated_at desc (routers/tasks.py:201-203).
// TaskModel (models/tasks.py:151-176): id, folder_id, number, user_id, title,
// description?, status, priority?, assignee_id?, due_date?, status_at,
// created_at, updated_at — timestamps epoch SECONDS. TaskResponse adds
// folder{id,user_id,name,icon,statuses[{id,name,glyph,color}]}, user{id,name},
// assignee{id,name}, chat_count, write_access?, tags[{id,name,color}]
// (routers/tasks.py:49-56, 74-113; tags.py:210-217). folder.statuses is the
// RAW folder meta list — empty means the server applies DEFAULT_TASK_STATUSES
// (models/tasks.py:44-51), which clients must mirror.
// POST /create — TaskForm{folder_id*, title*, description?, status?,
// priority?, assignee_id?, due_date?, tags?} (models/tasks.py:193-213); an
// omitted status defaults server-side (models/tasks.py:373 + :79-81).
// POST /id/{id}/update — TaskUpdateForm, ALL optional; only fields present in
// the body are considered (model_fields_set, routers/tasks.py:404) and each
// unchanged value is a no-op (models/tasks.py:496-498); null CLEARS except
// title/status (400, routers/tasks.py:405-408).
// DELETE /id/{id}/delete → bare true (routers/tasks.py:449-471).
// GET /assignees?folder_id=&query= → BARE list[{id,name}] (routers/tasks.py:236-259).
// POST /id/{id}/tags + DELETE /id/{id}/tags both carry JSON {name}; the DELETE
// has a BODY (routers/tasks.py:346-374) — native clients must not skip it.

/** routers/tasks.py:86,257 — user references are {id, name} only. */
@Serializable
data class TaskUserRow(val id: String, val name: String? = null)

/** models/tags.py:210-217 — a task tag as list rows show it. */
@Serializable
data class TaskTagRow(val id: String, val name: String, val color: String? = null)

/**
 * One entry of a folder's task workflow. routers/tasks.py:95-105 ships the
 * RAW folder meta list — an empty list means the server falls back to
 * DEFAULT_TASK_STATUSES (models/tasks.py:44-51), so clients mirror that
 * fallback rather than treating "no statuses" as "no valid statuses".
 */
@Serializable
data class TaskStatusDef(
    val id: String,
    val name: String? = null,
    val glyph: String? = null,
    val color: String? = null,
)

@Serializable
data class TaskFolderRow(
    val id: String,
    val name: String,
    val icon: String? = null,
    val statuses: List<TaskStatusDef> = emptyList(),
)

/** TaskModel (models/tasks.py:151-176) + TaskResponse extras (routers/tasks.py:49-56). */
@Serializable
data class TaskRow(
    val id: String,
    val folder_id: String = "",
    val number: Int? = null,
    val user_id: String? = null,
    val title: String = "",
    val description: String? = null,
    val status: String = "",
    val priority: String? = null,
    val assignee_id: String? = null,
    val due_date: String? = null,
    val created_at: Long? = null,
    val updated_at: Long? = null,
    val folder: TaskFolderRow? = null,
    val user: TaskUserRow? = null,
    val assignee: TaskUserRow? = null,
    val chat_count: Int = 0,
    val write_access: Boolean? = null,
    val tags: List<TaskTagRow> = emptyList(),
)

/** TaskListResponse (routers/tasks.py:59-62). */
@Serializable
data class TaskListPage(
    val tasks: List<TaskRow> = emptyList(),
    val total: Int = 0,
    val has_more: Boolean = false,
)

@Singleton
class TasksApis @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val source: InstanceSource,
) {
    private fun requireInstance(): String =
        source.instanceUrl() ?: throw OwuiApiException(0, null, "No connected instance")

    private fun url(path: String) = joinUrl(requireInstance(), path)

    private fun get(path: String) = Request.Builder().url(url(path)).get().build()

    /**
     * GET /api/v1/tasks/?page=N — page-based (fixed 50/page server-side);
     * default sort updated_at desc. Page 1 = the freshest tasks.
     */
    suspend fun tasks(page: Int = 1): TaskListPage = withContext(Dispatchers.IO) {
        client.newCall(get("/api/v1/tasks/?page=$page")).await()
            .decodeJson(TaskListPage.serializer(), json)
    }

    /** POST /create (models/tasks.py:193-213); status omitted → server default. */
    suspend fun createTask(folderId: String, title: String, description: String?): TaskRow =
        withContext(Dispatchers.IO) {
            val body = buildJsonObject {
                put("folder_id", folderId)
                put("title", title)
                if (description != null) put("description", description)
            }
            postFor("/api/v1/tasks/create", body)
        }

    /**
     * POST /id/{id}/update — TaskUpdateForm partial semantics: only fields in
     * the body are considered; unchanged values are no-ops (models/tasks.py:
     * 496-498); a null value CLEARS (except title/status → 400).
     */
    suspend fun updateTask(taskId: String, changes: JsonObject): TaskRow =
        withContext(Dispatchers.IO) {
            postFor("/api/v1/tasks/id/$taskId/update", changes)
        }

    /** DELETE /id/{id}/delete → bare true (routers/tasks.py:449-471). */
    suspend fun deleteTask(taskId: String): Boolean = withContext(Dispatchers.IO) {
        client.newCall(
            Request.Builder().url(url("/api/v1/tasks/id/$taskId/delete")).delete().build(),
        ).await().use { it.isSuccessful }
    }

    /** GET /assignees?folder_id= — BARE list[{id,name}] (routers/tasks.py:236-259). */
    suspend fun assignees(folderId: String): List<TaskUserRow> = withContext(Dispatchers.IO) {
        client.newCall(
            get("/api/v1/tasks/assignees?folder_id=${java.net.URLEncoder.encode(folderId, "UTF-8")}"),
        ).await().decodeJson(
            kotlinx.serialization.builtins.ListSerializer(TaskUserRow.serializer()), json,
        )
    }

    /** POST /id/{id}/tags {name} → the refreshed tag list (routers/tasks.py:346-361). */
    suspend fun addTag(taskId: String, name: String): List<TaskTagRow> = withContext(Dispatchers.IO) {
        val body = buildJsonObject { put("name", name) }
        client.newCall(
            Request.Builder().url(url("/api/v1/tasks/id/$taskId/tags"))
                .post(body.encode().toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull()))
                .build(),
        ).await().decodeJson(kotlinx.serialization.builtins.ListSerializer(TaskTagRow.serializer()), json)
    }

    /** DELETE /id/{id}/tags WITH a JSON body {name} (routers/tasks.py:364-374). */
    suspend fun removeTag(taskId: String, name: String): List<TaskTagRow> = withContext(Dispatchers.IO) {
        val body = buildJsonObject { put("name", name) }
        client.newCall(
            Request.Builder().url(url("/api/v1/tasks/id/$taskId/tags"))
                .delete(body.encode().toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull()))
                .build(),
        ).await().decodeJson(kotlinx.serialization.builtins.ListSerializer(TaskTagRow.serializer()), json)
    }

    private suspend fun postFor(path: String, body: JsonObject): TaskRow = withContext(Dispatchers.IO) {
        client.newCall(
            Request.Builder().url(url(path))
                .post(body.encode().toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull()))
                .build(),
        ).await().decodeJson(TaskRow.serializer(), json)
    }

    private fun JsonObject.encode(): String = json.encodeToString(JsonObject.serializer(), this)
}
