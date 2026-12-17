package dev.beacon.core.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B5 calendar wire fixtures (docs/protocol-notes.md §Calendar — verified
 * against the open-webui clone 2026-12-17). The shapes are transcribed from
 * routers/calendar.py + models/calendar.py: GET / returns a BARE
 * list[CalendarAccessResponse] (:163-204) that can include the VIRTUAL
 * Scheduled Tasks system row (id '__scheduled_tasks__', :60, :186-199);
 * GET /events?start=&end= returns a BARE list (:352-511) whose stored
 * timestamps are epoch NANOSECONDS (models/calendar.py:291, :508) and whose
 * automation-run rows carry id "run_{id}" (:483-505); ONLY the search route
 * wraps {items,total} (models/calendar.py:256-258). Update is FIELDS-SET
 * (models/calendar.py:816-833); delete returns {"status": bool} (:623).
 */
class CalendarApisTest {

    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    /** Full CalendarAccessResponse — CalendarModel fields (:105-121) + the
     *  access extras (:248-251): user + write_access. */
    private val fullCalendarJson = """
        {
          "id": "cal-1", "user_id": "u-1", "name": "Work",
          "color": "#3B82F6", "is_default": true, "is_system": false,
          "data": {"note": "keep"}, "meta": {"owner_note": "keep"},
          "access_grants": [{"user_id": "u-2", "access": "write"}],
          "created_at": 1765843200000000000,
          "updated_at": 1765843200000000000,
          "user": {"id": "u-1", "name": "Tony", "role": "admin", "email": "t@x.io"},
          "write_access": true,
          "future_key": {"nested": [1, 2]}
        }
    """.trimIndent()

    /** The virtual Scheduled Tasks row (routers/calendar.py:186-199): is_system
     *  TRUE, owner reference absent (no user key on virtual rows). */
    private val systemCalendarJson = """
        {"id": "__scheduled_tasks__", "user_id": "u-1", "name": "Scheduled Tasks",
         "is_default": false, "is_system": true, "created_at": 1765843200000000000,
         "updated_at": 1765843200000000000, "write_access": true}
    """.trimIndent()

    /** Full CalendarEventUserResponse — every optional key present
     *  (models/calendar.py:124-158 + :253-255). */
    private val fullEventJson = """
        {
          "id": "ev-1", "calendar_id": "cal-1", "user_id": "u-1",
          "title": "Standup", "description": "Daily sync",
          "start_at": 1767225600000000000, "end_at": 1767229200000000000,
          "all_day": false, "rrule": "FREQ=DAILY", "color": "#EF4444",
          "location": "Room 4", "data": {"keep": true}, "meta": {"owner_note": "keep"},
          "is_cancelled": false,
          "attendees": [
            {"id": "at-1", "event_id": "ev-1", "user_id": "u-1", "status": "accepted",
             "created_at": 1767139200000000000, "updated_at": 1767139200000000000}
          ],
          "user": {"id": "u-1", "name": "Tony", "role": "admin", "email": "t@x.io"},
          "created_at": 1767139200000000000,
          "updated_at": 1767139200000000000,
          "future_key": {"nested": [1, 2]}
        }
    """.trimIndent()

    /**
     * Virtual automation-run event (routers/calendar.py:483-505): id
     * "run_{id}", calendar_id the system calendar, meta carries the automation
     * linkage — the client must keep meta keys untouched (JsonElement).
     */
    private val runEventJson = """
        {
          "id": "run_r-1", "calendar_id": "__scheduled_tasks__", "user_id": "u-1",
          "title": "Daily digest", "description": "", "start_at": 1767225600000000000,
          "end_at": null, "all_day": false, "color": null, "location": null,
          "data": null,
          "meta": {"automation_id": "a-1", "run_id": "r-1", "chat_id": "c-1",
                   "status": "success"},
          "is_cancelled": false, "attendees": [],
          "created_at": 1767225600000000000,
          "updated_at": 1767225600000000000
        }
    """.trimIndent()

    /** Minimal event — required fields only; optional keys absent. */
    private val minimalEventJson = """
        {"id": "ev-2", "calendar_id": "cal-1", "user_id": "u-1", "title": "Bare",
         "start_at": 1767225600000000000, "all_day": true, "is_cancelled": false,
         "attendees": [], "created_at": 1767139200000000000,
         "updated_at": 1767139200000000000}
    """.trimIndent()

    private fun jsonRows(body: String) = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "application/json")
        .body(body)
        .build()

    private fun serverApi(server: MockWebServer) = CalendarApis(
        client = okhttp3.OkHttpClient(),
        json = json,
        source = InstanceSource { server.url("/").toString().trimEnd('/') },
    )

    @Test
    fun `calendars decodes the BARE list with the virtual system row`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""[$fullCalendarJson, $systemCalendarJson]"""))
        server.start()
        try {
            val rows = serverApi(server).calendars()
            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/api/v1/calendars/", recorded.url.encodedPath)
            assertEquals(2, rows.size)
            val cal = rows[0]
            assertEquals("cal-1", cal.id)
            assertEquals("#3B82F6", cal.color)
            assertEquals(true, cal.is_default)
            assertEquals(false, cal.is_system)
            // Timestamps arrive epoch NANOSECONDS (models/calendar.py:291) —
            // the API layer must NOT rescale; epochToMillis does by magnitude.
            assertEquals(1765843200000000000L, cal.created_at)
            assertEquals("Tony", cal.user?.name)
            assertEquals(true, cal.write_access)
            // The virtual row must decode with is_system true and no owner.
            val sys = rows[1]
            assertEquals("__scheduled_tasks__", sys.id)
            assertEquals(true, sys.is_system)
            assertEquals(null, sys.user)
            // Schema velocity: access_grants + future_key ignored, never crash.
        } finally {
            server.close()
        }
    }

    @Test
    fun `events decodes the BARE list — NOT items-total — with ns timestamps`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""[$fullEventJson, $runEventJson, $minimalEventJson]"""))
        server.start()
        try {
            val rows = serverApi(server).events("2027-01-01T00:00:00", "2027-02-01T00:00:00")
            assertEquals(3, rows.size)
            val full = rows[0]
            assertEquals("Standup", full.title)
            assertEquals("FREQ=DAILY", full.rrule)
            assertEquals(1767225600000000000L, full.start_at)
            assertEquals(1767229200000000000L, full.end_at)
            assertEquals("accepted", full.attendees.single().status)
            assertEquals("Tony", full.user?.name)
            assertEquals("{\"keep\":true}", full.data?.toString()?.replace(" ", ""))
            // Virtual automation-run rows ride the same bare list (:483-505).
            val run = rows[1]
            assertEquals("run_r-1", run.id)
            assertEquals("__scheduled_tasks__", run.calendar_id)
            assertEquals("{\"automation_id\":\"a-1\",\"run_id\":\"r-1\",\"chat_id\":\"c-1\",\"status\":\"success\"}",
                run.meta?.toString()?.replace(" ", ""))
            // Minimal row: absent optionals decode to safe defaults.
            val bare = rows[2]
            assertEquals(null, bare.description)
            assertEquals(null, bare.end_at)
            assertEquals(true, bare.all_day)
            assertEquals(emptyList<CalendarAttendeeRow>(), bare.attendees)
            assertEquals(null, bare.user)
        } finally {
            server.close()
        }
    }

    @Test
    fun `events rides ISO start-end and optional calendar_ids query params`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("[]"))
        server.start()
        try {
            serverApi(server).events("2027-01-01T00:00:00", "2027-02-01T00:00:00", listOf("cal-1", "cal-2"))
            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/api/v1/calendars/events", recorded.url.encodedPath)
            // The wire wants ISO-8601 LOCAL strings (routers/calendar.py:370-377),
            // percent-encoded by URLEncoder — the server decodes before parsing.
            assertEquals("2027-01-01T00:00:00", recorded.url.queryParameter("start"))
            assertEquals("2027-02-01T00:00:00", recorded.url.queryParameter("end"))
            assertEquals("cal-1,cal-2", recorded.url.queryParameter("calendar_ids"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `search decodes the WRAPPED items-total and rides its params`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""{"items": [$minimalEventJson], "total": 41}"""))
        server.start()
        try {
            val page = serverApi(server).searchEvents("standup", skip = 30, limit = 10)
            val recorded = server.takeRequest()
            assertEquals("GET", recorded.method)
            assertEquals("/api/v1/calendars/events/search", recorded.url.encodedPath)
            assertEquals("standup", recorded.url.queryParameter("query"))
            assertEquals("30", recorded.url.queryParameter("skip"))
            assertEquals("10", recorded.url.queryParameter("limit"))
            // ONLY search wraps {items,total} (models/calendar.py:256-258).
            assertEquals(41, page.total)
            assertEquals(1, page.items.size)
        } finally {
            server.close()
        }
    }

    @Test
    fun `createEvent posts the CalendarEventForm to the create route`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(fullEventJson))
        server.start()
        try {
            val form = buildJsonObject {
                put("calendar_id", "cal-1")
                put("title", "Standup")
                put("start_at", 1767225600000000000L)
                put("all_day", false)
            }
            serverApi(server).createEvent(form)
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/calendars/events/create", recorded.url.encodedPath)
            val body = recorded.body!!.utf8()
            assertTrue(body.contains("\"calendar_id\":\"cal-1\""))
            assertTrue(body.contains("\"start_at\":1767225600000000000"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `updateEvent posts ONLY the edited fields — fields-set, not replace`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows(fullEventJson))
        server.start()
        try {
            // Fields-set semantics (models/calendar.py:816-833): data/meta MERGE
            // server-side and attendees REPLACE — so untouched keys must be ABSENT
            // from the body, not echoed.
            val form = buildJsonObject {
                put("title", "Renamed")
                put("start_at", 1767312000000000000L)
            }
            serverApi(server).updateEvent("ev-1", form)
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/calendars/events/ev-1/update", recorded.url.encodedPath)
            val body = recorded.body!!.utf8()
            assertTrue(body.contains("\"title\":\"Renamed\""))
            assertFalse(body.contains("\"data\""))
            assertFalse(body.contains("\"meta\""))
            assertFalse(body.contains("\"attendees\""))
        } finally {
            server.close()
        }
    }

    @Test
    fun `deleteEvent issues DELETE and decodes the status boolean body`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""{"status": true}"""))
        server.enqueue(jsonRows("""{"status": false}"""))
        server.start()
        try {
            assertTrue(serverApi(server).deleteEvent("ev-1"))
            val recorded = server.takeRequest()
            assertEquals("DELETE", recorded.method)
            assertEquals("/api/v1/calendars/events/ev-1/delete", recorded.url.encodedPath)
            // A false status must surface as false — never trust isSuccessful
            // alone (routers/calendar.py:623).
            assertFalse(serverApi(server).deleteEvent("ev-1"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `rsvp posts the status form and decodes the status body`() = runTest {
        val server = MockWebServer()
        server.enqueue(jsonRows("""{"status": true, "rsvp": "accepted"}"""))
        server.start()
        try {
            assertTrue(serverApi(server).rsvp("ev-1", "accepted"))
            val recorded = server.takeRequest()
            assertEquals("POST", recorded.method)
            assertEquals("/api/v1/calendars/events/ev-1/rsvp", recorded.url.encodedPath)
            assertTrue(recorded.body!!.utf8().contains("\"status\":\"accepted\""))
        } finally {
            server.close()
        }
    }
}