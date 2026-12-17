package dev.beacon.feature.surfaces

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.beacon.core.api.CalendarApis
import dev.beacon.core.api.CalendarEventRow
import dev.beacon.core.api.CalendarRow
import dev.beacon.core.api.OwuiApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.inject.Inject

/**
 * B5 calendar surface (gap-analysis): calendars + a month agenda behind
 * `calendar.enable` (routers/calendar.py:63-75). State-driven like the other
 * surfaces: goldens render without a VM. The virtual Scheduled Tasks row
 * (is_system, '__scheduled_tasks__') rides the calendars list when automations
 * are on (routers/calendar.py:186-199) and is filtered like any other.
 *
 * TIMESTAMP TRAP: start_at/end_at are epoch NANOSECONDS (models/
 * calendar.py:291, :508) — epochToMillis normalizes by magnitude.
 */
data class CalendarUi(
    val loading: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null,
    val calendars: List<CalendarRow> = emptyList(),
    /** Events for the displayed month (bare list from the wire, sorted here). */
    val events: List<CalendarEventRow> = emptyList(),
    /** Non-null while a search is active — flat results replace the agenda. */
    val searchResults: List<CalendarEventRow>? = null,
    val searchQuery: String = "",
    val searchActive: Boolean = false,
    /** year*12 + (month-1) for the displayed month. */
    val monthIndex: Int = 0,
    /** null = All calendars; otherwise a calendar id filter. */
    val selectedCalendarId: String? = null,
    val myUserId: String? = null,
    val openEventId: String? = null,
)

/** The owned edit set for the fields-set update (models/calendar.py:816-833). */
data class CalendarEventChanges(
    val title: String,
    val startDate: String,
    val startTime: String,
    val endDate: String,
    val endTime: String,
    val allDay: Boolean,
    val location: String,
    val description: String,
)

data class CalendarActions(
    val onBack: () -> Unit = {},
    val onPrevMonth: () -> Unit = {},
    val onNextMonth: () -> Unit = {},
    val onSelectCalendar: (String?) -> Unit = {},
    val onSearch: (String) -> Unit = {},
    val onClearSearch: () -> Unit = {},
    val onCreateEvent: (title: String, calendarId: String, startDate: String, startTime: String, allDay: Boolean, location: String) -> Unit =
        { _, _, _, _, _, _ -> },
    val onCreateCalendar: (name: String) -> Unit = {},
    val onSaveEvent: (eventId: String, changes: CalendarEventChanges) -> Unit = { _, _ -> },
    val onDeleteEvent: (String) -> Unit = {},
    val onRsvp: (String, String) -> Unit = { _, _ -> },
    val onOpen: (CalendarEventRow) -> Unit = {},
    val onClose: () -> Unit = {},
)

@HiltViewModel
class CalendarViewModel @Inject constructor(
    private val apis: CalendarApis,
    private val api: OwuiApi,
) : ViewModel() {
    private val _state = MutableStateFlow(CalendarUi())
    val state: StateFlow<CalendarUi> = _state

    fun refresh() {
        _state.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            // The month cursor starts at the local month of today.
            val today = calendarToday()
            _state.update { it.copy(monthIndex = today.year * 12 + today.monthValue - 1) }
            // RSVP needs the caller's id to find their own attendee row.
            val myId = runCatching { api.sessionUser().id }.getOrNull()
            _state.update { it.copy(myUserId = myId) }
            loadCalendars()
            loadEvents()
        }
    }

    fun prevMonth() {
        _state.update { it.copy(monthIndex = it.monthIndex - 1) }
        loadEvents()
    }

    fun nextMonth() {
        _state.update { it.copy(monthIndex = it.monthIndex + 1) }
        loadEvents()
    }

    fun selectCalendar(id: String?) {
        _state.update { it.copy(selectedCalendarId = id) }
        loadEvents()
    }

    fun search(query: String) {
        _state.update { it.copy(searchQuery = query, searchActive = query.isNotBlank()) }
        if (query.isBlank()) {
            _state.update { it.copy(searchResults = null) }
            loadEvents()
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val result = runCatching { apis.searchEvents(query) }
            _state.update {
                it.copy(
                    busy = false,
                    error = if (result.isSuccess) null else "Searching failed",
                    searchResults = result.getOrNull()?.items,
                )
            }
        }
    }

    fun clearSearch() {
        _state.update { it.copy(searchQuery = "", searchActive = false, searchResults = null) }
        loadEvents()
    }

    private fun loadCalendars() {
        viewModelScope.launch {
            val result = runCatching { apis.calendars() }
            _state.update {
                it.copy(calendars = result.getOrDefault(emptyList()), error = if (result.isSuccess) it.error else result.exceptionOrNull()?.message)
            }
        }
    }

    private fun loadEvents() {
        val s = _state.value
        val (start, end) = calendarMonthRangeIso(s.monthIndex)
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val result = runCatching { apis.events(start, end, s.selectedCalendarId?.let { listOf(it) }) }
            _state.update { st ->
                st.copy(
                    busy = false,
                    events = result.getOrDefault(emptyList()).sortedBy { it.start_at ?: Long.MAX_VALUE },
                    error = if (result.isSuccess) null else result.exceptionOrNull()?.message,
                )
            }
        }
    }

    fun open(row: CalendarEventRow) {
        _state.update { it.copy(openEventId = row.id) }
    }

    fun close() {
        _state.update { it.copy(openEventId = null) }
    }

    fun createEvent(title: String, calendarId: String, startDate: String, startTime: String, allDay: Boolean, location: String) {
        val startNs = parseEventStartNs(startDate, startTime, allDay) ?: return
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val form = buildJsonObject {
                put("calendar_id", calendarId)
                put("title", title.trim())
                put("start_at", startNs)
                put("all_day", allDay)
                if (location.isNotBlank()) put("location", location.trim())
            }
            val ok = runCatching { apis.createEvent(form) }.isSuccess
            _state.update { it.copy(busy = false, error = if (ok) null else "Creating the event failed") }
            if (ok) loadEvents()
        }
    }

    fun createCalendar(name: String) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val ok = runCatching {
                apis.createCalendar(buildJsonObject { put("name", name.trim()) })
            }.isSuccess
            _state.update { it.copy(busy = false, error = if (ok) null else "Creating the calendar failed") }
            if (ok) loadCalendars()
        }
    }

    /**
     * FIELDS-SET update (models/calendar.py:816-833): send ONLY the fields the
     * editor owns — data/meta/rrule/color/attendees are untouched and must NOT
     * ride the body (data/meta would merge, attendees would replace).
     */
    fun saveEvent(eventId: String, changes: CalendarEventChanges) {
        val startNs = parseEventStartNs(changes.startDate, changes.startTime, changes.allDay) ?: return
        val endNs = changes.endDate.takeIf { it.isNotBlank() }
            ?.let { parseEventStartNs(it, changes.endTime.ifBlank { "00:00" }, false) }
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val form = buildJsonObject {
                put("title", changes.title.trim())
                put("start_at", startNs)
                if (endNs != null) put("end_at", endNs)
                put("all_day", changes.allDay)
                put("location", changes.location.trim())
                put("description", changes.description)
            }
            val ok = runCatching { apis.updateEvent(eventId, form) }.isSuccess
            _state.update { it.copy(busy = false, error = if (ok) null else "Saving the event failed") }
            if (ok) {
                close()
                loadEvents()
            }
        }
    }

    fun deleteEvent(eventId: String) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val ok = runCatching { apis.deleteEvent(eventId) }.getOrDefault(false)
            _state.update { it.copy(busy = false, error = if (ok) null else "Deleting the event failed") }
            if (ok) {
                close()
                loadEvents()
            }
        }
    }

    fun rsvp(eventId: String, status: String) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val ok = runCatching { apis.rsvp(eventId, status) }.getOrDefault(false)
            _state.update { it.copy(busy = false, error = if (ok) null else "RSVP failed") }
            if (ok) loadEvents()
        }
    }
}

// ── Wire rules (proofs: docs/protocol-notes.md §Calendar) ────────────────────

/** Test hook: pins "today" so the month cursor is deterministic in goldens. */
internal var calendarTodayOverride: LocalDate? = null

internal fun calendarToday(): LocalDate =
    calendarTodayOverride ?: LocalDate.now(ZoneId.systemDefault())

private val calendarZone: ZoneId get() = ZoneId.systemDefault()
private val timeFormatter = DateTimeFormatter.ofPattern("h:mm a", Locale.US)
private val dayFormatter = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US)
private val monthFormatter = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.US)
private val dateInputFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.US)
private val timeInputFormatter = DateTimeFormatter.ofPattern("H:mm", Locale.US)

/**
 * The month range as ISO-8601 LOCAL strings (routers/calendar.py:370-377):
 * first-of-month 00:00 to first-of-next-month 00:00 — the wire wants
 * "2026-04-01T00:00:00", never epoch.
 */
internal fun calendarMonthRangeIso(monthIndex: Int): Pair<String, String> {
    val month = YearMonth.of(monthIndex / 12, monthIndex % 12 + 1)
    return "${month.atDay(1)}T00:00:00" to "${month.plusMonths(1).atDay(1)}T00:00:00"
}

internal fun calendarMonthLabel(monthIndex: Int): String {
    val month = YearMonth.of(monthIndex / 12, monthIndex % 12 + 1)
    return monthFormatter.format(month.atDay(1))
}

/** "All-day" for all_day events, else a localized short time (ns-normalized). */
internal fun calendarEventTimeLabel(startAt: Long?, allDay: Boolean): String {
    if (allDay) return "All-day"
    val millis = startAt?.let { epochToMillis(it) } ?: return "—"
    return timeFormatter.format(Instant.ofEpochMilli(millis).atZone(calendarZone))
}

internal fun calendarDayHeader(startAt: Long?): String {
    val millis = startAt?.let { epochToMillis(it) } ?: return "—"
    return dayFormatter.format(Instant.ofEpochMilli(millis).atZone(calendarZone))
}

internal fun calendarDayKey(startAt: Long?): LocalDate? =
    startAt?.let { Instant.ofEpochMilli(epochToMillis(it) ?: 0L).atZone(calendarZone).toLocalDate() }

/** The caller's attendee row, when present — gates the RSVP controls. */
internal fun calendarMyAttendee(event: CalendarEventRow, myUserId: String?): dev.beacon.core.api.CalendarAttendeeRow? =
    if (myUserId.isNullOrBlank()) null
    else event.attendees.firstOrNull { it.user_id == myUserId }

internal fun calendarRsvpLabel(status: String?): String = when (status) {
    "accepted" -> "Accepted"
    "declined" -> "Declined"
    "tentative" -> "Tentative"
    else -> "Pending"
}

/**
 * Parse "yyyy-MM-dd" + "H:mm" into epoch NANOSECONDS (the wire unit). An
 * all-day event anchors at 00:00 local. Null on unparseable input — callers
 * treat that as "don't send".
 */
internal fun parseEventStartNs(dateText: String, timeText: String, allDay: Boolean): Long? = runCatching {
    val date = LocalDate.parse(dateText.trim(), dateInputFormatter)
    val time = if (allDay || timeText.isBlank()) java.time.LocalTime.MIDNIGHT
    else java.time.LocalTime.parse(timeText.trim(), timeInputFormatter)
    LocalDateTime.of(date, time).atZone(calendarZone).toInstant().toEpochMilli() * 1_000_000L
}.getOrNull()

/** Event color: the event's own, else its calendar's, else neutral gray. */
internal fun calendarEventColorHex(event: CalendarEventRow, calendars: List<CalendarRow>): String =
    event.color?.takeIf { it.isNotBlank() }
        ?: calendars.firstOrNull { it.id == event.calendar_id }?.color?.takeIf { it.isNotBlank() }
        ?: "#9E9E9E"

/** True for the virtual Scheduled Tasks row (never deletable/editable name). */
internal fun isSystemCalendar(row: CalendarRow): Boolean = row.is_system

// ── Screen ──────────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CalendarScreen(
    ui: CalendarUi,
    actions: CalendarActions,
    modifier: Modifier = Modifier,
) {
    val open = ui.events.firstOrNull { it.id == ui.openEventId }
    var createOpen by remember { mutableStateOf(false) }
    var calendarDialogOpen by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize()) {
        Scaffold(
            modifier = modifier.semantics { testTag = "calendar_screen" },
            topBar = {
                TopAppBar(
                    title = { Text("Calendar", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = {
                        IconButton(onClick = actions.onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    },
                )
            },
            floatingActionButton = {
                FloatingActionButton(onClick = { createOpen = true }) {
                    Icon(Icons.Filled.Add, contentDescription = "New event")
                }
            },
        ) { padding ->
            Column(Modifier.padding(padding).fillMaxSize().fillMaxWidth()) {
                ui.error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp))
                }
                if (ui.loading && ui.calendars.isEmpty()) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
                // Month cursor (local month navigation; the wire range is ISO).
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                ) {
                    IconButton(onClick = actions.onPrevMonth) { Text("◀", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    Text(
                        calendarMonthLabel(ui.monthIndex),
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f).semantics { testTag = "calendar_month_label" },
                    )
                    IconButton(onClick = actions.onNextMonth) { Text("▶", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    TextButton(onClick = { calendarDialogOpen = true }) { Text("+ Calendar") }
                }
                HorizontalDivider()
                // Search replaces the agenda with flat results while active.
                OutlinedTextField(
                    value = ui.searchQuery,
                    onValueChange = actions.onSearch,
                    label = { Text("Search events") },
                    singleLine = true,
                    trailingIcon = {
                        if (ui.searchActive) {
                            IconButton(onClick = actions.onClearSearch) { Text("✕", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                )
                // Calendar filter chips: All + every calendar (system rows ride).
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = ui.selectedCalendarId == null,
                        onClick = { actions.onSelectCalendar(null) },
                        label = { Text("All") },
                    )
                    ui.calendars.forEach { cal ->
                        FilterChip(
                            selected = ui.selectedCalendarId == cal.id,
                            onClick = { actions.onSelectCalendar(cal.id) },
                            label = {
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    ColorDot(cal.color)
                                    Text(cal.name.ifBlank { "Untitled" }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            },
                        )
                    }
                }
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    if (ui.searchActive) {
                        items(ui.searchResults.orEmpty()) { row ->
                            CalendarEventRowRow(
                                row = row,
                                calendars = ui.calendars,
                                onClick = { actions.onOpen(row) },
                            )
                            HorizontalDivider()
                        }
                        if (ui.searchResults.isNullOrEmpty()) {
                            item {
                                Text(
                                    "No events match.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(16.dp),
                                )
                            }
                        }
                    } else {
                        // Group by local day; only days with events get a header.
                        val grouped = ui.events.groupBy { calendarDayKey(it.start_at) }
                        grouped.forEach { (day, rows) ->
                            item(key = "day_$day") {
                                Text(
                                    calendarDayHeader(rows.first().start_at),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier
                                        .padding(horizontal = 16.dp, vertical = 6.dp)
                                        .semantics { testTag = "calendar_day_$day" },
                                )
                            }
                            rows.forEach { row ->
                                item(key = row.id) {
                                    CalendarEventRowRow(row = row, calendars = ui.calendars, onClick = { actions.onOpen(row) })
                                    HorizontalDivider()
                                }
                            }
                        }
                        if (ui.events.isEmpty() && !ui.loading && ui.error == null) {
                            item {
                                Text(
                                    "No events this month.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(16.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        // The editor overlay stacks ABOVE the scaffold (the tasks/automations
        // pattern — material3 1.4.0 has no Dialog).
        if (open != null) {
            CalendarEventEditor(
                event = open,
                calendars = ui.calendars,
                myUserId = ui.myUserId,
                busy = ui.busy,
                onClose = actions.onClose,
                onSave = { changes -> actions.onSaveEvent(open.id, changes) },
                onDelete = { confirmDelete = true },
                onRsvp = { status -> actions.onRsvp(open.id, status) },
            )
        }
    }

    if (createOpen) {
        CreateEventDialog(
            calendars = ui.calendars,
            onDismiss = { createOpen = false },
            onCreate = { title, calendarId, startDate, startTime, allDay, location ->
                createOpen = false
                actions.onCreateEvent(title, calendarId, startDate, startTime, allDay, location)
            },
        )
    }

    if (calendarDialogOpen) {
        var name by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { calendarDialogOpen = false },
            title = { Text("New calendar") },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        calendarDialogOpen = false
                        actions.onCreateCalendar(name)
                    },
                    enabled = name.isNotBlank(),
                ) { Text("Create") }
            },
            dismissButton = { TextButton(onClick = { calendarDialogOpen = false }) { Text("Cancel") } },
        )
    }

    if (confirmDelete && open != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete event") },
            text = { Text("Delete \"${open.title}\"?") },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    actions.onDeleteEvent(open.id)
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

/** Color dot for a calendar chip / event row. */
@Composable
private fun ColorDot(hex: String?) {
    val color = runCatching { Color(android.graphics.Color.parseColor(hex ?: "")) }.getOrDefault(Color(0xFF9E9E9E))
    androidx.compose.foundation.Canvas(Modifier.size(10.dp)) { drawCircle(color = color) }
}

/** One agenda row: color dot · title · time-or-all-day · location. */
@Composable
private fun CalendarEventRowRow(row: CalendarEventRow, calendars: List<CalendarRow>, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 10.dp)
            .semantics { testTag = "calendar_event_" + row.id },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ColorDot(calendarEventColorHex(row, calendars))
        Column(Modifier.weight(1f)) {
            Text(
                row.title.ifBlank { "Untitled" },
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    calendarEventTimeLabel(row.start_at, row.all_day),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                row.location?.takeIf { it.isNotBlank() }?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/**
 * Full-screen event editor (the tasks/automations overlay pattern). Save sends
 * ONLY the owned fields — the update is fields-set with data/meta MERGE
 * (models/calendar.py:816-833), so untouched keys must not ride the body.
 * RSVP controls appear only when the caller has an attendee row.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CalendarEventEditor(
    event: CalendarEventRow,
    calendars: List<CalendarRow>,
    myUserId: String?,
    busy: Boolean,
    onClose: () -> Unit,
    onSave: (CalendarEventChanges) -> Unit,
    onDelete: () -> Unit,
    onRsvp: (String) -> Unit,
) {
    val myAttendee = calendarMyAttendee(event, myUserId)
    val startMillis = event.start_at?.let { epochToMillis(it) }
    val startLdt = startMillis?.let { LocalDateTime.ofInstant(Instant.ofEpochMilli(it), calendarZone) }
    var title by remember(event.id) { mutableStateOf(event.title) }
    var startDate by remember(event.id) {
        mutableStateOf(startLdt?.let { it.toLocalDate().format(dateInputFormatter) }.orEmpty())
    }
    var startTime by remember(event.id) {
        mutableStateOf(startLdt?.let { "${it.hour}:${it.minute.toString().padStart(2, '0')}" }.orEmpty())
    }
    var endDate by remember(event.id) {
        val endMillis = event.end_at?.let { epochToMillis(it) }
        mutableStateOf(
            endMillis?.let {
                Instant.ofEpochMilli(it).atZone(calendarZone).toLocalDate().format(dateInputFormatter)
            }.orEmpty(),
        )
    }
    var endTime by remember(event.id) {
        val endMillis = event.end_at?.let { epochToMillis(it) }
        mutableStateOf(
            endMillis?.let {
                val z = Instant.ofEpochMilli(it).atZone(calendarZone)
                "${z.hour}:${z.minute.toString().padStart(2, '0')}"
            }.orEmpty(),
        )
    }
    var allDay by remember(event.id) { mutableStateOf(event.all_day) }
    var location by remember(event.id) { mutableStateOf(event.location.orEmpty()) }
    var description by remember(event.id) { mutableStateOf(event.description.orEmpty()) }

    Surface(modifier = Modifier.fillMaxSize().semantics { testTag = "calendar_event_editor" }) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            TopAppBar(
                title = { Text(event.title.ifBlank { "Event" }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    TextButton(onClick = onDelete) { Text("Delete") }
                    TextButton(
                        onClick = {
                            onSave(
                                CalendarEventChanges(
                                    title = title,
                                    startDate = startDate,
                                    startTime = startTime,
                                    endDate = endDate,
                                    endTime = endTime,
                                    allDay = allDay,
                                    location = location,
                                    description = description,
                                ),
                            )
                            onClose()
                        },
                        enabled = !busy && title.isNotBlank() && startDate.isNotBlank(),
                    ) { Text("Save") }
                },
            )
            Column(Modifier.padding(horizontal = 16.dp)) {
                Text(
                    calendars.firstOrNull { it.id == event.calendar_id }?.name ?: "Calendar",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (myAttendee != null) {
                    Column(Modifier.padding(top = 10.dp)) {
                        Text(
                            "RSVP: ${calendarRsvpLabel(myAttendee.status)}",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(top = 6.dp),
                        ) {
                            OutlinedButton(onClick = { onRsvp("accepted") }, enabled = !busy) { Text("Accept") }
                            OutlinedButton(onClick = { onRsvp("tentative") }, enabled = !busy) { Text("Tentative") }
                            OutlinedButton(onClick = { onRsvp("declined") }, enabled = !busy) { Text("Decline") }
                        }
                    }
                }
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 10.dp)) {
                    OutlinedTextField(
                        value = startDate,
                        onValueChange = { startDate = it },
                        label = { Text("Start date") },
                        supportingText = { Text("yyyy-MM-dd") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = startTime,
                        onValueChange = { startTime = it },
                        label = { Text("Start time") },
                        supportingText = { Text("H:mm") },
                        singleLine = true,
                        enabled = !allDay,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(top = 8.dp),
                ) {
                    Text("All-day", Modifier.weight(1f))
                    Switch(checked = allDay, onCheckedChange = { allDay = it })
                }
                OutlinedTextField(
                    value = location,
                    onValueChange = { location = it },
                    label = { Text("Location") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Description") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                )
            }
        }
    }
}

/** Create: title + calendar + start date/time + all-day + location. */
@Composable
private fun CreateEventDialog(
    calendars: List<CalendarRow>,
    onDismiss: () -> Unit,
    onCreate: (title: String, calendarId: String, startDate: String, startTime: String, allDay: Boolean, location: String) -> Unit,
) {
    var title by remember { mutableStateOf("") }
    var calendarId by remember { mutableStateOf(calendars.firstOrNull { !it.is_system }?.id ?: calendars.firstOrNull()?.id.orEmpty()) }
    var startDate by remember { mutableStateOf("") }
    var startTime by remember { mutableStateOf("") }
    var allDay by remember { mutableStateOf(false) }
    var location by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New event") },
        text = {
            Column {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Title") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = calendars.firstOrNull { it.id == calendarId }?.name.orEmpty(),
                    onValueChange = {},
                    readOnly = true,
                    singleLine = true,
                    trailingIcon = {
                        Text("▾", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    },
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp).clickable {
                        // Cycle calendars — the dropdown menu pattern needs an
                        // anchor; cycling keeps the dialog deterministic.
                        val list = calendars.ifEmpty { return@clickable }
                        val idx = list.indexOfFirst { it.id == calendarId }
                        calendarId = list[(idx + 1) % list.size].id
                    },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 10.dp)) {
                    OutlinedTextField(
                        value = startDate,
                        onValueChange = { startDate = it },
                        label = { Text("Start date") },
                        supportingText = { Text("yyyy-MM-dd") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = startTime,
                        onValueChange = { startTime = it },
                        label = { Text("Start time") },
                        supportingText = { Text("H:mm") },
                        singleLine = true,
                        enabled = !allDay,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                    Text("All-day", Modifier.weight(1f))
                    Switch(checked = allDay, onCheckedChange = { allDay = it })
                }
                OutlinedTextField(
                    value = location,
                    onValueChange = { location = it },
                    label = { Text("Location") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onCreate(title, calendarId, startDate, startTime, allDay, location) },
                enabled = title.isNotBlank() && calendarId.isNotBlank() && startDate.isNotBlank(),
            ) { Text("Create") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}