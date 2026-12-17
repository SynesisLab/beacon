package dev.beacon.core.api

import dev.beacon.core.network.await
import dev.beacon.core.network.decodeJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

// ── B8 comments — wire proof in docs/protocol-notes.md §Comments
// (verified against the open-webui clone 2026-12-17) ──────────────────────────
// Mount: /api/v1/comments (main.py:811); gate `comments.enable`
// (config.py:2196, default FALSE) surfaced as features.enable_comments
// (main.py:2423, :2542). resource_type is one of model/knowledge/prompt/
// skill/tool/note/chat/task (models/comments.py:12).
// RESPONSE SHAPE: every route returns BARE bodies (no {data} wrapper). The
// list route answers {items, next_cursor, total} (routers/comments.py:146-170);
// the replies route answers {items, next_cursor} (:233-246). A comment row is
// every Comment column + etag(str) + user + reply_count + latest_reply_at +
// reactions[] + can_edit + can_delete (models/comments.py:89-138).
// OPTIMISTIC CONCURRENCY: edit takes etag = str(updated_at) in the FORM body;
// delete/reactions take etag/name as QUERY params; a stale etag 409s
// (:326-327, :365-366). DELETE answers a bare bool (:353-388).
// TIMESTAMP NOTE: created_at/updated_at/deleted_at/latest_reply_at are ALL
// NANoseconds (time.time_ns(), :182, :276, :363) — epochToMillis normalizes.

/** The comment author (models/comments.py:92-95); null after a delete
 *  (user_id is nulled, :373). */
@Serializable
data class CommentUserRow(
    val id: String = "",
    val name: String = "",
    val profile_image_url: String? = null,
)

/** One emoji aggregate: reacted = the CALLER reacted (models/comments.py:120-127). */
@Serializable
data class CommentReactionRow(
    val name: String = "",
    val count: Int = 0,
    val reacted: Boolean = false,
)

/** A comment (thread root or reply). `etag` is the edit/delete concurrency
 *  token — send it back verbatim (models/comments.py:117). */
@Serializable
data class CommentRow(
    val id: String = "",
    /** Null after a delete — the text and author are wiped, the row survives
     *  to keep replies and quotes intact (routers/comments.py:369-377). */
    val user_id: String? = null,
    val resource_type: String = "",
    val resource_id: String = "",
    /** Null on thread roots; the starting comment id on replies (:275). */
    val parent_id: String? = null,
    /** The quoted comment, if the reply quotes one (:277). */
    val reply_to_id: String? = null,
    val content: String = "",
    val target_type: String? = null,
    val target_id: String? = null,
    val meta: JsonElement? = null,
    /** ALL ns — see the header note. */
    val created_at: Long? = null,
    val updated_at: Long? = null,
    val deleted_at: Long? = null,
    /** str(updated_at) — the etag for edit/delete (:117). */
    val etag: String = "",
    val user: CommentUserRow? = null,
    val reply_count: Int = 0,
    val latest_reply_at: Long? = null,
    val reactions: List<CommentReactionRow> = emptyList(),
    val can_edit: Boolean = false,
    val can_delete: Boolean = false,
)

/** GET / and GET /{id}/replies → {items, next_cursor} (+ total on the root
 *  list, routers/comments.py:139-144, :159-169). next_cursor is
 *  "<created_at>:<id>", present only when more rows follow (:143-144). */
@Serializable
data class CommentPage(
    val items: List<CommentRow> = emptyList(),
    val next_cursor: String? = null,
    val total: Int? = null,
)

/** GET /context → {resource_type, resource_id, title} (routers/comments.py:
 *  :74-83; utils/comments.py:98-104 — title falls back to name then the id). */
@Serializable
data class CommentContextRow(
    val resource_type: String = "",
    val resource_id: String = "",
    val title: String = "",
)

/** GET /mentions → BARE list of {id, name}, capped at 20 (routers/comments.py:
 *  :85-119) — candidates are user/admin rows matching the query, each still
 *  checked for resource visibility. */
@Serializable
data class MentionRow(
    val id: String = "",
    val name: String = "",
)

@Singleton
class CommentsApis @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val source: InstanceSource,
) {
    private fun requireInstance(): String =
        source.instanceUrl() ?: throw OwuiApiException(0, null, "No connected instance")

    private fun url(path: String) = joinUrl(requireInstance(), path)

    private fun enc(v: String) = java.net.URLEncoder.encode(v, "UTF-8")

    private fun jsonBody(form: JsonObject): okhttp3.RequestBody =
        json.encodeToString(JsonObject.serializer(), form).toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull())

    /**
     * GET /?resource_type=&resource_id=&cursor=&limit=&anchored= →
     * {items, next_cursor, total} (routers/comments.py:146-170). limit 1..50
     * (server-default 20); the cursor is opaque "<created_at_ns>:<id>".
     */
    suspend fun list(
        resourceType: String,
        resourceId: String,
        cursor: String? = null,
        limit: Int = 20,
    ): CommentPage {
        var path = "/api/v1/comments/?resource_type=${enc(resourceType)}&resource_id=${enc(resourceId)}" +
            "&limit=${limit.coerceIn(1, 50)}"
        if (!cursor.isNullOrBlank()) path += "&cursor=${enc(cursor)}"
        return withContext(Dispatchers.IO) {
            client.newCall(Request.Builder().url(url(path)).get().build())
                .await()
                .decodeJson(CommentPage.serializer(), json)
        }
    }

    /** GET /context → {resource_type, resource_id, title} (:74-83). */
    suspend fun context(resourceType: String, resourceId: String): CommentContextRow =
        withContext(Dispatchers.IO) {
            client.newCall(
                Request.Builder()
                    .url(url("/api/v1/comments/context?resource_type=${enc(resourceType)}&resource_id=${enc(resourceId)}"))
                    .get().build(),
            ).await().decodeJson(CommentContextRow.serializer(), json)
        }

    /** GET /mentions?resource_type=&resource_id=&query= → BARE [{id,name}]
     *  (:85-119) — a BARE LIST, not a wrapped page. */
    suspend fun mentions(resourceType: String, resourceId: String, query: String): List<MentionRow> =
        withContext(Dispatchers.IO) {
            client.newCall(
                Request.Builder()
                    .url(
                        url(
                            "/api/v1/comments/mentions?resource_type=${enc(resourceType)}" +
                                "&resource_id=${enc(resourceId)}&query=${enc(query)}",
                        ),
                    ).get().build(),
            ).await().decodeJson(MentionListSerializer, json)
        }

    /**
     * POST / — CommentForm{content*, temp_id?, resource_type*, resource_id*,
     * target_type?, target_id?, anchor?} → the comment (:171-222). temp_id is
     * a UUID the server echoes as the id and de-duplicates on (:180, :194-206);
     * rate-limited 30/60 (:33-37).
     */
    suspend fun create(resourceType: String, resourceId: String, content: String, tempId: String? = null): CommentRow {
        val form = buildJsonObject {
            put("resource_type", resourceType)
            put("resource_id", resourceId)
            put("content", content)
            if (!tempId.isNullOrBlank()) put("temp_id", tempId)
        }
        return withContext(Dispatchers.IO) {
            client.newCall(Request.Builder().url(url("/api/v1/comments/")).post(jsonBody(form)).build())
                .await()
                .decodeJson(CommentRow.serializer(), json)
        }
    }

    /** GET /{id}/replies?cursor=&limit= → {items, next_cursor} (:233-246);
     *  limit ≤100 (default 50); 422 when the id is itself a reply (:241-242). */
    suspend fun replies(commentId: String, cursor: String? = null, limit: Int = 50): CommentPage {
        var path = "/api/v1/comments/$commentId/replies?limit=${limit.coerceIn(1, 100)}"
        if (!cursor.isNullOrBlank()) path += "&cursor=${enc(cursor)}"
        return withContext(Dispatchers.IO) {
            client.newCall(Request.Builder().url(url(path)).get().build())
                .await()
                .decodeJson(CommentPage.serializer(), json)
        }
    }

    /**
     * POST /{id}/replies — CommentReplyForm{content*, temp_id?, reply_to_id?}
     * → the reply (:248-306). reply_to_id must reference the starting comment
     * or one of its replies, else 422 (:279-281).
     */
    suspend fun reply(commentId: String, content: String, replyToId: String? = null, tempId: String? = null): CommentRow {
        val form = buildJsonObject {
            put("content", content)
            if (!replyToId.isNullOrBlank()) put("reply_to_id", replyToId)
            if (!tempId.isNullOrBlank()) put("temp_id", tempId)
        }
        return withContext(Dispatchers.IO) {
            client.newCall(
                Request.Builder().url(url("/api/v1/comments/$commentId/replies")).post(jsonBody(form)).build(),
            ).await().decodeJson(CommentRow.serializer(), json)
        }
    }

    /**
     * PATCH /{id} — CommentUpdateForm{content*, etag*} → the comment
     * (:308-351). Author-only (403 otherwise); a stale etag 409s (:326-327).
     * OkHttp PATCH carries the body the same way POST does.
     */
    suspend fun edit(commentId: String, content: String, etag: String): CommentRow =
        withContext(Dispatchers.IO) {
            val form = buildJsonObject {
                put("content", content)
                put("etag", etag)
            }
            client.newCall(
                Request.Builder().url(url("/api/v1/comments/$commentId")).patch(jsonBody(form)).build(),
            ).await().decodeJson(CommentRow.serializer(), json)
        }

    /** DELETE /{id}?etag= → bare bool (:353-388) — author, resource owner or
     *  admin only (403); stale etag 409 (:365-366). Soft-deletes: text and
     *  author are wiped, reactions and notifications go with it (:373-378). */
    suspend fun remove(commentId: String, etag: String): Boolean = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url("/api/v1/comments/$commentId?etag=${enc(etag)}")).delete().build())
            .await()
            .decodeJson<Boolean>(json)
    }

    /** PUT /{id}/reactions — ReactionForm{name} → bare bool (:390-422);
     *  re-reacting the same name is idempotent (:404-409). */
    suspend fun react(commentId: String, name: String): Boolean = withContext(Dispatchers.IO) {
        val form = buildJsonObject { put("name", name) }
        client.newCall(
            Request.Builder().url(url("/api/v1/comments/$commentId/reactions")).put(jsonBody(form)).build(),
        ).await().decodeJson<Boolean>(json)
    }

    /** DELETE /{id}/reactions?name= → bare bool (:424-441) — DELETES with a
     *  QUERY param, no body. */
    suspend fun unreact(commentId: String, name: String): Boolean = withContext(Dispatchers.IO) {
        client.newCall(
            Request.Builder().url(url("/api/v1/comments/$commentId/reactions?name=${enc(name)}")).delete().build(),
        ).await().decodeJson<Boolean>(json)
    }
}

/** List<MentionRow> serializer — kotlinx needs it explicitly for decodeJson. */
private val MentionListSerializer = kotlinx.serialization.builtins.ListSerializer(MentionRow.serializer())