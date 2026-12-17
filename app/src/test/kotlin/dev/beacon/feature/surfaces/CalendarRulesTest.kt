package dev.beacon.feature.surfaces

import dev.beacon.core.api.CalendarAttendeeRow
import dev.beacon.core.api.CalendarEventRow
import dev.beacon.core.api.CalendarRow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/**
 * B5 calendar rule tests — the pure wire/label rules from CalendarScreen.kt:
 * ISO month ranges (routers/calendar.py:370-377), epoch-NANOSECOND
 * normalization (models/calendar.py:291), the fields-set editor set, the RSVP
 * label map (models/calendar.py:240-241) and the attendee self-match.
 */
class CalendarRulesTest {

    private val zone = ZoneId.systemDefault()

    @After
    fun resetOverrides() {
        calendarTodayOverride = null
    }

    @Test
    fun `month range emits ISO local strings for the whole month`() {
        // monthIndex = year*12 + (month-1) (CalendarUi).
        val (start, end) = calendarMonthRangeIso(2027 * 12 + 0) // Jan 2027
        assertEquals("2027-01-01T00:00:00", start)
        assertEquals("2027-02-01T00:00:00", end)
        // December rolls into the next year.
        val (decStart, decEnd) = calendarMonthRangeIso(2027 * 12 + 11)
        assertEquals("2027-12-01T00:00:00", decStart)
        assertEquals("2028-01-01T00:00:00", decEnd)
        // January of the previous year (monthIndex -1 from Jan 0).
        val (prevStart, _) = calendarMonthRangeIso(2026 * 12 + 11)
        assertEquals("2026-12-01T00:00:00", prevStart)
    }

    @Test
    fun `month label formats the displayed month`() {
        assertEquals("January 2027", calendarMonthLabel(2027 * 12 + 0))
        assertEquals("December 2027", calendarMonthLabel(2027 * 12 + 11))
    }

    @Test
    fun `event time label normalizes nanosecond timestamps`() {
        // 2027-01-01 09:30 local, in epoch NANOSECONDS.
        val startNs = LocalDate.of(2027, 1, 1)
            .atTime(9, 30)
            .atZone(zone)
            .toInstant()
            .toEpochMilli() * 1_000_000L
        assertEquals("9:30 AM", calendarEventTimeLabel(startNs, false))
        // All-day events never show a clock.
        assertEquals("All-day", calendarEventTimeLabel(startNs, true))
        assertEquals("—", calendarEventTimeLabel(null, false))
    }

    @Test
    fun `parse event start produces epoch nanoseconds for the wire`() {
        val ns = parseEventStartNs("2027-01-01", "9:30", false)
        assertEquals(
            LocalDate.of(2027, 1, 1)
                .atTime(9, 30)
                .atZone(zone)
                .toInstant()
                .toEpochMilli() * 1_000_000L,
            ns,
        )
        // All-day anchors at local midnight regardless of the time text.
        val allDay = parseEventStartNs("2027-01-01", "9:30", true)
        assertEquals(
            LocalDate.of(2027, 1, 1)
                .atStartOfDay(zone)
                .toInstant()
                .toEpochMilli() * 1_000_000L,
            allDay,
        )
        // Unparseable input yields null — callers skip the send.
        assertNull(parseEventStartNs("not-a-date", "9:30", false))
        assertNull(parseEventStartNs("", "9:30", false))
    }

    @Test
    fun `day header and key group by local day`() {
        val startNs = LocalDate.of(2027, 1, 1)
            .atTime(14, 0)
            .atZone(zone)
            .toInstant()
            .toEpochMilli() * 1_000_000L
        assertEquals(LocalDate.of(2027, 1, 1), calendarDayKey(startNs))
        assertEquals("Fri, Jan 1", calendarDayHeader(startNs))
        assertEquals("—", calendarDayHeader(null))
        assertNull(calendarDayKey(null))
    }

    @Test
    fun `rsvp labels map the wire status strings`() {
        assertEquals("Accepted", calendarRsvpLabel("accepted"))
        assertEquals("Declined", calendarRsvpLabel("declined"))
        assertEquals("Tentative", calendarRsvpLabel("tentative"))
        assertEquals("Pending", calendarRsvpLabel("pending"))
        assertEquals("Pending", calendarRsvpLabel(null))
        // Schema velocity: unknown statuses degrade to Pending.
        assertEquals("Pending", calendarRsvpLabel("maybe"))
    }

    @Test
    fun `my attendee matches the caller's user id only`() {
        val event = CalendarEventRow(
            id = "ev-1",
            attendees = listOf(
                CalendarAttendeeRow(id = "at-1", user_id = "u-1", status = "accepted"),
                CalendarAttendeeRow(id = "at-2", user_id = "u-2", status = "declined"),
            ),
        )
        assertEquals("at-2", calendarMyAttendee(event, "u-2")?.id)
        assertNull(calendarMyAttendee(event, "u-9"))
        assertNull(calendarMyAttendee(event, null))
    }

    @Test
    fun `event color falls back event then calendar then neutral`() {
        val calendars = listOf(
            CalendarRow(id = "cal-1", name = "Work", color = "#3B82F6"),
            CalendarRow(id = "cal-2", name = "Home"),
        )
        val own = CalendarEventRow(id = "ev-1", calendar_id = "cal-1", color = "#EF4444")
        val fromCalendar = CalendarEventRow(id = "ev-2", calendar_id = "cal-1")
        val neutral = CalendarEventRow(id = "ev-3", calendar_id = "cal-9")
        assertEquals("#EF4444", calendarEventColorHex(own, calendars))
        assertEquals("#3B82F6", calendarEventColorHex(fromCalendar, calendars))
        assertEquals("#9E9E9E", calendarEventColorHex(neutral, calendars))
    }

    @Test
    fun `today override pins the month cursor deterministically`() {
        calendarTodayOverride = LocalDate.of(2027, 3, 15)
        assertEquals(LocalDate.of(2027, 3, 15), calendarToday())
    }
}