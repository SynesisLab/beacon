package dev.beacon.ui

import androidx.compose.runtime.Composable
import dev.beacon.core.api.CalendarAttendeeRow
import dev.beacon.core.api.CalendarEventRow
import dev.beacon.core.api.CalendarRow
import dev.beacon.core.api.CalendarUserRow
import dev.beacon.feature.surfaces.CalendarActions
import dev.beacon.feature.surfaces.CalendarScreen
import dev.beacon.feature.surfaces.CalendarUi
import dev.beacon.ui.theme.BeaconTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * B5 calendar surface goldens (gap-analysis §B5). State-driven like the other
 * surface tests — no VM, fixed fixtures. All timestamps are ABSOLUTE epoch
 * NANOSECONDS anchored to January 2027 in the system zone, so the month label,
 * day headers and row times are host-deterministic without a clock override.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class CalendarScreensScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    private val zone = ZoneId.systemDefault()

    /** 2027-01-04 09:30 local as epoch NANOSECONDS (the wire unit). */
    private fun ns(date: LocalDate, hour: Int = 0, minute: Int = 0): Long =
        LocalDateTime.of(date, java.time.LocalTime.of(hour, minute))
            .atZone(zone)
            .toInstant()
            .toEpochMilli() * 1_000_000L

    private val calendars = listOf(
        CalendarRow(
            id = "cal1",
            user_id = "u1",
            name = "Work",
            color = "#3B82F6",
            is_default = true,
            is_system = false,
            created_at = ns(LocalDate.of(2027, 1, 1)),
            updated_at = ns(LocalDate.of(2027, 1, 1)),
            user = CalendarUserRow("u1", "Tony", "admin", "t@x.io"),
            write_access = true,
        ),
        CalendarRow(
            id = "cal2",
            user_id = "u2",
            name = "Home",
            color = "#10B981",
            created_at = ns(LocalDate.of(2027, 1, 1)),
            updated_at = ns(LocalDate.of(2027, 1, 1)),
            user = CalendarUserRow("u2", "Sam"),
            write_access = false,
        ),
    )

    private val events = listOf(
        CalendarEventRow(
            id = "ev1",
            calendar_id = "cal1",
            user_id = "u1",
            title = "Standup",
            start_at = ns(LocalDate.of(2027, 1, 4), 9, 30),
            end_at = ns(LocalDate.of(2027, 1, 4), 9, 45),
            location = "Room 4",
            attendees = listOf(CalendarAttendeeRow("at1", "ev1", "u1", "accepted")),
            created_at = ns(LocalDate.of(2027, 1, 2)),
            updated_at = ns(LocalDate.of(2027, 1, 2)),
        ),
        CalendarEventRow(
            id = "ev2",
            calendar_id = "cal2",
            user_id = "u2",
            title = "Dentist",
            all_day = true,
            start_at = ns(LocalDate.of(2027, 1, 11)),
            created_at = ns(LocalDate.of(2027, 1, 3)),
            updated_at = ns(LocalDate.of(2027, 1, 3)),
        ),
    )

    @Test
    fun calendar_list_light() {
        render {
            CalendarScreen(
                ui = CalendarUi(
                    loading = false,
                    busy = false,
                    calendars = calendars,
                    events = events,
                    monthIndex = 2027 * 12 + 0,
                    myUserId = "u1",
                ),
                actions = CalendarActions(),
            )
        }
        capture("Calendar/calendar_list_light")
    }

    @Test
    fun calendar_detail_light() {
        // The open-event editor overlay: RSVP row (caller is an accepted
        // attendee), title/date/time/all-day/location/description fields.
        render {
            CalendarScreen(
                ui = CalendarUi(
                    loading = false,
                    busy = false,
                    calendars = calendars,
                    events = events,
                    monthIndex = 2027 * 12 + 0,
                    myUserId = "u1",
                    openEventId = "ev1",
                ),
                actions = CalendarActions(),
            )
        }
        capture("Calendar/calendar_detail_light")
    }

    @Test
    fun calendar_empty_light() {
        render {
            CalendarScreen(
                ui = CalendarUi(
                    loading = false,
                    busy = false,
                    calendars = calendars.take(1),
                    events = emptyList(),
                    monthIndex = 2027 * 12 + 0,
                    myUserId = "u1",
                ),
                actions = CalendarActions(),
            )
        }
        capture("Calendar/calendar_empty_light")
    }

    private fun render(content: @Composable () -> Unit) {
        composeRule.setContent { BeaconTheme { content() } }
    }

    private fun capture(name: String) {
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}