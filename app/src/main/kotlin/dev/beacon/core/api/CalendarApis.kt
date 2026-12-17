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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

// ── B5 calendar surface — wire proof in docs/protocol-notes.md §Calendar
// (verified against the open-webui clone 2026-12-17) ──────────────────────────
// Mount: /api/v1/calendars (main.py:837). Per-request gate
// check_calendar_permission (routers/calendar.py:63-75): calendar.enable
// (config default TRUE, config.py:2160) + non-admins need the
// features.calendar permission (default TRUE, config.py:2017). The other
// three gates (calendar.subscriptions/publishing/caldav, config.py:2161-2163)
// gate sub-features the surface does not expose yet.
// Client flags: features.enable_calendar (main.py:2535) +
// enable_calendar_subscriptions/_publishing/_caldav (:2536-2538).
// GET / → a BARE list[CalendarAccessResponse] (routers/calendar.py:163-204;
// models/calendar.py:248-251: CalendarModel + user + write_access). When
// automations are available a VIRTUAL system calendar row "Scheduled Tasks"
// with id '__scheduled_tasks__' is appended (:60, :186-199) — clients must
// tolerate is_system rows and never offer delete on them.
// GET /events?start=&end=&calendar_ids= → a BARE list (routers/calendar.py:
// 352-511): start/end are ISO-8601 LOCAL datetime strings (e.g.
// 2026-04-01T00:00:00, :370-377); the server expands stored RRULEs AND
// synthesizes virtual events from automation runs (id "run_{id}",
// calendar_id '__scheduled_tasks__', :480-507). ({items,total} is the
// SEARCH response, not this one — models/calendar.py:256-258.)
// TIMESTAMP TRAP: start_at/end_at/created_at/updated_at are epoch
// NANOSECONDS (models/calendar.py:291, :508, :838) — same magnitude rule as
// automations; epochToMillis normalizes by magnitude.
// POST /events/create — CalendarEventForm{calendar_id*, title*, start_at*,
// description?, end_at?, all_day?, rrule?, color?, location?, data?, meta?,
// attendees?} (models/calendar.py:209-221); an invalid rrule → 422.
// POST /events/{id}/update — FIELDS-SET (models/calendar.py:816-833): only
// fields PRESENT in the body are applied (exclude_unset); data/meta MERGE
// (not replace); attendees present → replaces the list.
// DELETE /events/{id}/delete → {"status": true} (routers/calendar.py:623).
// POST /events/{id}/rsvp — RSVPForm{status: accepted|declined|tentative|
// pending} → {"status": true, "rsvp": status}; a non-attendee → 404
// (routers/calendar.py:625-649; models/calendar.py:240-241).

/** users.py:361-368 — the owner reference on calendar rows. */
@Serializable
data class CalendarUserRow(
    val id: String,
    val name: String? = null,
    val role: String? = null,
    val email: String? = null,
)

/**
 * CalendarAccessResponse (models/calendar.py:248-251). `is_system` marks the
 * virtual Scheduled Tasks row (routers/calendar.py:186-199); `write_access`
 * decides whether the editor may save. access_grants intentionally not
 * decoded (UI-irrelevant; ignoreUnknownKeys covers drift).
 */
@Serializable
data class CalendarRow(
    val id: String,
    val user_id: String = "",
    val name: String = "",
    val color: String? = null,
    val is_default: Boolean = false,
    val is_system: Boolean = false,
    val created_at: Long? = null,
    val updated_at: Long? = null,
    val user: CalendarUserRow? = null,
    val write_access: Boolean? = null,
)

/** models/calendar.py:148-158 — one attendee row; status is the RSVP value. */
@Serializable
data class CalendarAttendeeRow(
    val id: String,
    val event_id: String = "",
    val user_id: String = "",
    val status: String = "pending",
    val created_at: Long? = null,
    val updated_at: Long? = null,
)

/**
 * CalendarEventUserResponse (models/calendar.py:124-145 + :253-255). Virtual
 * automation-run events ride the same shape with id "run_{id}" and
 * meta{automation_id,run_id,chat_id,status} (routers/calendar.py:483-505) —
 * `meta` stays JsonElement so those keys survive untouched.
 */
@Serializable
data class CalendarEventRow(
    val id: String,
    val calendar_id: String = "",
    val user_id: String = "",
    val title: String = "",
    val description: String? = null,
    val start_at: Long? = null,
    val end_at: Long? = null,
    val all_day: Boolean = false,
    val rrule: String? = null,
    val color: String? = null,
    val location: String? = null,
    val data: JsonElement? = null,
    val meta: JsonElement? = null,
    val is_cancelled: Boolean = false,
    val attendees: List<CalendarAttendeeRow> = emptyList(),
    val user: CalendarUserRow? = null,
    val created_at: Long? = null,
    val updated_at: Long? = null,
)

/** models/calendar.py:256-258 — the SEARCH response only ({items,total}). */
@Serializable
data class CalendarEventListPage(
    val items: List<CalendarEventRow> = emptyList(),
    val total: Int = 0,
)

@Singleton
class CalendarApis @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val source: InstanceSource,
) {
    private fun requireInstance(): String =
        source.instanceUrl() ?: throw OwuiApiException(0, null, "No connected instance")

    private fun url(path: String) = joinUrl(requireInstance(), path)

    /**
     * GET /api/v1/calendars — a BARE list (routers/calendar.py:163); includes
     * the virtual Scheduled Tasks row when automations are on (:186-199).
     */
    suspend fun calendars(): List<CalendarRow> = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url("/api/v1/calendars/")).get().build())
            .await()
            .decodeJson(ListSerializer(CalendarRow.serializer()), json)
    }

    /** POST /create — CalendarForm{name*, color?, data?, meta?, access_grants?}. */
    suspend fun createCalendar(form: JsonObject): CalendarRow =
        postCalendar("/api/v1/calendars/create", form)

    /**
     * GET /api/v1/calendars/events?start=&end=[&calendar_ids=a,b] — a BARE
     * list; start/end are ISO-8601 LOCAL strings (routers/calendar.py:352-377).
     * Query params go through URLEncoder (the TasksApis pattern) — colons and
     * commas are percent-encoded and the server decodes them before
     * datetime.fromisoformat.
     */
    suspend fun events(startIso: String, endIso: String, calendarIds: List<String>? = null): List<CalendarEventRow> {
        val enc = { v: String -> java.net.URLEncoder.encode(v, "UTF-8") }
        var path = "/api/v1/calendars/events?start=${enc(startIso)}&end=${enc(endIso)}"
        if (!calendarIds.isNullOrEmpty()) path += "&calendar_ids=${enc(calendarIds.joinToString(","))}"
        return withContext(Dispatchers.IO) {
            client.newCall(Request.Builder().url(url(path)).get().build())
                .await()
                .decodeJson(ListSerializer(CalendarEventRow.serializer()), json)
        }
    }

    /**
     * GET /api/v1/calendars/events/search?query=&skip=&limit= → the wrapped
     * {items,total} (routers/calendar.py:538-547; limit default 30).
     */
    suspend fun searchEvents(query: String?, skip: Int = 0, limit: Int = 30): CalendarEventListPage {
        val enc = { v: String -> java.net.URLEncoder.encode(v, "UTF-8") }
        var path = "/api/v1/calendars/events/search?skip=$skip&limit=$limit"
        if (!query.isNullOrBlank()) path += "&query=${enc(query)}"
        return withContext(Dispatchers.IO) {
            client.newCall(Request.Builder().url(url(path)).get().build())
                .await()
                .decodeJson(CalendarEventListPage.serializer(), json)
        }
    }

    /** POST /events/create — CalendarEventForm (models/calendar.py:209-221). */
    suspend fun createEvent(form: JsonObject): CalendarEventRow =
        postEvent("/api/v1/calendars/events/create", form)

    /**
     * POST /events/{id}/update — FIELDS-SET (models/calendar.py:816-833): send
     * ONLY the edited fields; data/meta merge server-side, so omitting them
     * preserves the stored values.
     */
    suspend fun updateEvent(eventId: String, form: JsonObject): CalendarEventRow =
        postEvent("/api/v1/calendars/events/$eventId/update", form)

    /**
     * DELETE /events/{id}/delete → {"status": true} (routers/calendar.py:623) —
     * decode the body, never trust the status alone.
     */
    suspend fun deleteEvent(eventId: String): Boolean = withContext(Dispatchers.IO) {
        client.newCall(
            Request.Builder().url(url("/api/v1/calendars/events/$eventId/delete")).delete().build(),
        ).await().use { response ->
            if (!response.isSuccessful) return@use false
            runCatching {
                response.body?.string()?.let { json.parseToJsonElement(it).jsonObject }
                    ?.get("status")?.jsonPrimitive?.boolean == true
            }.getOrDefault(false)
        }
    }

    /**
     * POST /events/{id}/rsvp {status} → {"status": true, "rsvp": status};
     * 404 when the user is not an attendee (routers/calendar.py:625-649).
     */
    suspend fun rsvp(eventId: String, status: String): Boolean = withContext(Dispatchers.IO) {
        val body = buildJsonObject { put("status", status) }
        client.newCall(
            Request.Builder().url(url("/api/v1/calendars/events/$eventId/rsvp"))
                .post(body.encode().toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull()))
                .build(),
        ).await().use { response ->
            if (!response.isSuccessful) return@use false
            runCatching {
                response.body?.string()?.let { json.parseToJsonElement(it).jsonObject }
                    ?.get("status")?.jsonPrimitive?.boolean == true
            }.getOrDefault(false)
        }
    }

    private suspend fun postCalendar(path: String, body: JsonObject): CalendarRow =
        postFor(path, body, CalendarRow.serializer())

    private suspend fun postEvent(path: String, body: JsonObject): CalendarEventRow =
        postFor(path, body, CalendarEventRow.serializer())

    private suspend fun <T> postFor(
        path: String,
        body: JsonObject,
        serializer: KSerializer<T>,
    ): T = withContext(Dispatchers.IO) {
        client.newCall(
            Request.Builder().url(url(path))
                .post(body.encode().toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull()))
                .build(),
        ).await().decodeJson(serializer, json)
    }

    private fun JsonObject.encode(): String = json.encodeToString(JsonObject.serializer(), this)
}