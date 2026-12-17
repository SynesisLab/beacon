package dev.beacon.core.api

import dev.beacon.core.network.await
import dev.beacon.core.network.decodeJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

// ── B9 notifications inbox — wire proof in docs/protocol-notes.md §Notifications
// (verified against the open-webui clone 2026-12-17) ──────────────────────────
// Mount: /api/v1/notifications (main.py:817); gate `notifications.enable`
// (config.py:2197, default TRUE) surfaced as features.enable_notifications
// (main.py:2424, :2543). Every route 404s while the gate is off
// (routers/notifications.py:35-37). BARE bodies, no {data} wrapper.
// TIMESTAMPS: hydrate() stringifies every epoch field — created_at/
// updated_at/seen_at/read_at are STRINGS of NANoseconds so JS cursors stay
// exact (utils/inbox.py:364-368); next_cursor is the raw "{created_at}:{id}"
// (routers/notifications.py:66). Parse, never trust the wire type.

/** The actor of a notification: 'user' rows resolve to {id, name} or null
 *  (utils/inbox.py:358-360); actor_type distinguishes system rows. */
@Serializable
data class NotificationActorRow(
    val id: String = "",
    val name: String = "",
)

/** One inbox row: every Notification column (models/notifications.py:15-27)
 *  PLUS actor{...}, title, preview and STRING timestamps (utils/inbox.py:
 *  :358-368). `is_new` rides ONLY on the POST /open answer (:117-118).
 *  `data` is variant-typed: {message} for announcements, {model_name} for
 *  chat mentions, {number} for task assignments, {start_at} for calendar
 *  alerts (models/notifications.py:53-81). */
@Serializable
data class NotificationRow(
    val id: String = "",
    /** One of 10 event types (models/notifications.py:66-80) — the label
     *  map in NotificationsScreen.kt covers exactly these. */
    val event_type: String = "",
    val event_key: String = "",
    /** 'user' or 'system' (CHECK constraint, models/notifications.py:41). */
    val actor_type: String = "",
    val actor_id: String? = null,
    val actor: NotificationActorRow? = null,
    val resource_type: String? = null,
    val resource_id: String? = null,
    val object_type: String? = null,
    val object_id: String? = null,
    val data: JsonObject? = null,
    /** Resource title (server-joined) — empty when the resource is gone. */
    val title: String = "",
    /** ≤300-char content preview for comment/message/chat_message rows
     *  (utils/inbox.py:342-346); empty otherwise. */
    val preview: String = "",
    /** ALL stringified ns — parse with toLongOrNull, see the header note. */
    val created_at: String? = null,
    val updated_at: String? = null,
    val seen_at: String? = null,
    val read_at: String? = null,
    /** POST /open only (:117-118). */
    val is_new: Boolean? = null,
)

/** GET /inbox → {items, next_cursor} (routers/notifications.py:64-67);
 *  next_cursor is "{created_at}:{id}", null when the page is the last. */
@Serializable
data class NotificationPage(
    val items: List<NotificationRow> = emptyList(),
    val next_cursor: String? = null,
)

/** GET /inbox/count → {count} — UNSEEN count only (seen_at IS NULL,
 *  routers/notifications.py:88-90). */
@Serializable
data class NotificationCountRow(
    val count: Int = 0,
)

/** POST /inbox/open → the page PLUS acknowledged_count/acknowledged_at/
 *  count and an is_new flag on freshly-acknowledged rows
 *  (routers/notifications.py:110-122). acknowledged_at is the stringified
 *  ns stamp the server just wrote. */
@Serializable
data class InboxOpenPage(
    val items: List<NotificationRow> = emptyList(),
    val next_cursor: String? = null,
    val count: Int? = null,
    val acknowledged_count: Int? = null,
    val acknowledged_at: String? = null,
)

@Singleton
class NotificationsApis @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val source: InstanceSource,
) {
    private fun requireInstance(): String =
        source.instanceUrl() ?: throw OwuiApiException(0, null, "No connected instance")

    private fun url(path: String) = joinUrl(requireInstance(), path)

    private val emptyBody: okhttp3.RequestBody
        get() = "".toRequestBody(null)

    /**
     * GET /api/v1/notifications/inbox?cursor=&limit= → {items, next_cursor}
     * (routers/notifications.py:70-79). limit 1..50 (default 20); cursor is
     * the opaque "{created_at}:{id}" from the previous page (:52-63) — an
     * unparseable cursor 422s (:57-58). Newest first.
     */
    suspend fun inbox(cursor: String? = null, limit: Int = 20): NotificationPage {
        var path = "/api/v1/notifications/inbox?limit=${limit.coerceIn(1, 50)}"
        if (!cursor.isNullOrBlank()) {
            path += "&cursor=${java.net.URLEncoder.encode(cursor, "UTF-8")}"
        }
        return withContext(Dispatchers.IO) {
            client.newCall(Request.Builder().url(url(path)).get().build())
                .await()
                .decodeJson(NotificationPage.serializer(), json)
        }
    }

    /** GET /inbox/count → {count}; unseen rows only (seen_at IS NULL,
     *  :81-90). */
    suspend fun count(): Int = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url("/api/v1/notifications/inbox/count")).get().build())
            .await()
            .decodeJson(NotificationCountRow.serializer(), json)
            .count
    }

    /**
     * POST /inbox/open → the page + acknowledged_count/acknowledged_at/
     * count (:93-122). One UPDATE stamps seen_at=now on every currently-
     * unseen visible row — there is NO timestamp watermark, so a late commit
     * with an older created_at stays unseen (:101-103). No form: OkHttp
     * still needs a body, hence the empty one.
     */
    suspend fun open(): InboxOpenPage = withContext(Dispatchers.IO) {
        client.newCall(
            Request.Builder().url(url("/api/v1/notifications/inbox/open")).post(emptyBody).build(),
        ).await().decodeJson(InboxOpenPage.serializer(), json)
    }

    /** PATCH /inbox/{id} → the hydrated row; coalesces seen_at AND read_at
     *  (already-read rows keep their stamps, :124-146). 404 when the row is
     *  not visible to the caller. */
    suspend fun read(id: String): NotificationRow = withContext(Dispatchers.IO) {
        client.newCall(
            Request.Builder().url(url("/api/v1/notifications/inbox/$id")).patch(emptyBody).build(),
        ).await().decodeJson(NotificationRow.serializer(), json)
    }
}