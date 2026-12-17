package dev.beacon.core.api

import dev.beacon.core.network.await
import dev.beacon.core.network.decodeJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okhttp3.OkHttpClient
import okhttp3.Request
import javax.inject.Inject
import javax.inject.Singleton

// ── B2 activity feed — wire proof in docs/protocol-notes.md §Activity
// (verified against the open-webui clone 2026-12-17) ──────────────────────────
// Mount: /api/v1/activity (main.py:807) — ALWAYS mounted, no config gate.
// GET /?limit=&show=&actor=&sort= → {items, more_waiting}
// (routers/activity.py:51-56 query params; :585 response). Items are
// {id, type ("<kind>.<verb>"), created_at, actor{type,id,name?}, object{type,
// id,title?,number?}, target (nullable), data{}, count} (:34-45). The actor
// dict starts bare ({type,id}, :47-48) — user names are filled at the END of
// the request (:575-578); model actors carry name inline (:132-133).
// TIMESTAMP NOTE: units are MIXED — comments/messages/notes/calendar events
// and runs are ns; everything else is seconds (:30-31, and the `// NS`
// divisions at :449, :459, :474) — epochToMillis normalizes by magnitude.

/** An actor: 'user' rows start bare and get `name` filled server-side at the
 *  end of the request (routers/activity.py:47-48, :575-578); model/app actors
 *  carry `name` inline (:132-133). */
@Serializable
data class ActivityActorRow(
    val type: String = "",
    val id: String? = null,
    val name: String? = null,
)

/** The acted-upon resource (object) or the referral target (target). */
@Serializable
data class ActivityObjectRow(
    val type: String = "",
    val id: String = "",
    val title: String? = null,
    val number: Int? = null,
)

@Serializable
data class ActivityItemRow(
    val id: String = "",
    /** "<kind>.<verb>" — kind one of chats/automations/tasks/channels/
     *  comments/notes/calendar/knowledge/workspace/teams (KINDS,
     *  routers/activity.py:17-28). */
    val type: String = "",
    /** Mixed ns/sec units — see the header note. */
    val created_at: Long? = null,
    val actor: ActivityActorRow? = null,
    val `object`: ActivityObjectRow? = null,
    val target: ActivityObjectRow? = null,
    val data: JsonElement? = null,
    /** Consecutive identical (type, actor, object) runs collapse into one
     *  row with count > 1 (:565-571). */
    val count: Int = 1,
)

/** routers/activity.py:585 — {items, more_waiting}. */
@Serializable
data class ActivityPage(
    val items: List<ActivityItemRow> = emptyList(),
    val more_waiting: Boolean = false,
)

@Singleton
class ActivityApis @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val source: InstanceSource,
) {
    private fun requireInstance(): String =
        source.instanceUrl() ?: throw OwuiApiException(0, null, "No connected instance")

    private fun url(path: String) = joinUrl(requireInstance(), path)

    /**
     * GET /api/v1/activity/?limit=&show=&actor=&sort= → {items, more_waiting}
     * (routers/activity.py:51-56). `show` is one of the KINDS keys; `actor`
     * one of me/people/agents; `sort=last_activity` collapses one row per
     * object (:555-563). limit is 1..50, server-default 5.
     */
    suspend fun list(
        limit: Int = 10,
        show: String? = null,
        actor: String? = null,
        lastActivity: Boolean = false,
    ): ActivityPage {
        val enc = { v: String -> java.net.URLEncoder.encode(v, "UTF-8") }
        var path = "/api/v1/activity/?limit=${limit.coerceIn(1, 50)}"
        if (!show.isNullOrBlank()) path += "&show=${enc(show)}"
        if (!actor.isNullOrBlank()) path += "&actor=${enc(actor)}"
        if (lastActivity) path += "&sort=last_activity"
        return withContext(Dispatchers.IO) {
            client.newCall(Request.Builder().url(url(path)).get().build())
                .await()
                .decodeJson(ActivityPage.serializer(), json)
        }
    }
}