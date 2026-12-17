package dev.beacon.feature.surfaces

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.beacon.core.api.OwuiApi
import dev.beacon.core.api.TeamMemberPage
import dev.beacon.core.api.TeamMemberUserRow
import dev.beacon.core.api.TeamRow
import dev.beacon.core.api.TeamSearchUserRow
import dev.beacon.core.api.TeamUserSearchPage
import dev.beacon.core.api.TeamsApis
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import javax.inject.Inject

/**
 * B6 teams surface (gap-analysis): my teams + members behind `teams.enable`
 * (routers/teams.py:37-40 — note the gate raises 404, never 403). State-driven
 * like the other surfaces: goldens render without a VM.
 *
 * TIMESTAMP NOTE: created_at/updated_at are epoch SECONDS (models/teams.py:344)
 * — epochToMillis normalizes by magnitude.
 */
data class TeamsUi(
    val loading: Boolean = false,
    val busy: Boolean = false,
    val error: String? = null,
    val teams: List<TeamRow> = emptyList(),
    /** Public teams the caller may join (GET /joinable). */
    val joinable: List<TeamRow> = emptyList(),
    val myUserId: String? = null,
    val openTeamId: String? = null,
    /** Members of the OPEN team (the wrapped {items,total} response). */
    val members: List<TeamMemberUserRow> = emptyList(),
    /** Non-null while the add-member picker is searching. */
    val memberSearch: List<TeamSearchUserRow>? = null,
) {
    val openTeam: TeamRow? get() = teams.firstOrNull { it.id == openTeamId }
}

data class TeamsActions(
    val onBack: () -> Unit = {},
    val onOpen: (TeamRow) -> Unit = {},
    val onClose: () -> Unit = {},
    val onCreate: (name: String, identifier: String, description: String, isPrivate: Boolean) -> Unit =
        { _, _, _, _ -> },
    val onAddMembers: (List<String>) -> Unit = {},
    val onSearchMembers: (String) -> Unit = {},
    val onCloseSearch: () -> Unit = {},
    val onRemoveMember: (TeamMemberUserRow) -> Unit = {},
    val onSetRole: (TeamMemberUserRow, String) -> Unit = { _, _ -> },
    val onJoin: (TeamRow) -> Unit = {},
)

@HiltViewModel
class TeamsViewModel @Inject constructor(
    private val apis: TeamsApis,
    private val api: OwuiApi,
) : ViewModel() {
    private val _state = MutableStateFlow(TeamsUi())
    val state: StateFlow<TeamsUi> = _state

    fun refresh() {
        _state.update { it.copy(loading = true, error = null) }
        viewModelScope.launch {
            val myId = runCatching { api.sessionUser().id }.getOrNull()
            _state.update { it.copy(myUserId = myId) }
            loadTeams()
            loadJoinable()
        }
    }

    private fun loadTeams() {
        viewModelScope.launch {
            val result = runCatching { apis.teams() }
            _state.update {
                it.copy(
                    teams = result.getOrDefault(emptyList()),
                    loading = false,
                    error = if (result.isSuccess) null else result.exceptionOrNull()?.message,
                )
            }
        }
    }

    private fun loadJoinable() {
        viewModelScope.launch {
            val result = runCatching { apis.joinable() }
            // Empty on failure — joinable is an enhancement, not an error path.
            _state.update { it.copy(joinable = result.getOrDefault(emptyList())) }
        }
    }

    fun open(team: TeamRow) {
        _state.update { it.copy(openTeamId = team.id, members = emptyList(), memberSearch = null) }
        loadMembers(team.id)
    }

    fun close() {
        _state.update { it.copy(openTeamId = null, members = emptyList(), memberSearch = null) }
    }

    private fun loadMembers(teamId: String) {
        viewModelScope.launch {
            val result = runCatching { apis.members(teamId) }
            _state.update { st ->
                st.copy(
                    members = result.getOrDefault(TeamMemberPage()).items,
                    error = if (result.isSuccess) null else result.exceptionOrNull()?.message,
                )
            }
        }
    }

    fun create(name: String, identifier: String, description: String, isPrivate: Boolean) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val result = runCatching {
                apis.create(
                    buildJsonObject {
                        put("name", name.trim())
                        put("is_private", isPrivate)
                        if (identifier.isNotBlank()) put("identifier", identifier.trim().uppercase())
                        if (description.isNotBlank()) put("description", description.trim())
                    },
                )
            }
            _state.update { it.copy(busy = false, error = if (result.isSuccess) null else "Creating the team failed") }
            if (result.isSuccess) loadTeams()
        }
    }

    fun addMembers(userIds: List<String>) {
        val teamId = _state.value.openTeamId ?: return
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val result = runCatching { apis.addMembers(teamId, userIds) }
            _state.update {
                it.copy(busy = false, error = if (result.isSuccess) null else "Adding members failed", memberSearch = null)
            }
            if (result.isSuccess) {
                loadMembers(teamId)
                loadTeams()
            }
        }
    }

    fun searchMembers(query: String) {
        viewModelScope.launch {
            val result = runCatching { apis.searchUsers(query) }
            _state.update {
                it.copy(
                    memberSearch = result.getOrDefault(TeamUserSearchPage()).users,
                    error = if (result.isSuccess) null else "Searching users failed",
                )
            }
        }
    }

    fun closeSearch() {
        _state.update { it.copy(memberSearch = null) }
    }

    fun removeMember(member: TeamMemberUserRow) {
        val teamId = _state.value.openTeamId ?: return
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            // removeMembers returns Optional[TeamResponse]; ANY successful body
            // (null included) means the route accepted the removal (:264-289).
            val result = runCatching { apis.removeMembers(teamId, listOf(member.id)) }
            val ok = result.isSuccess
            _state.update { it.copy(busy = false, error = if (ok) null else "Removing the member failed") }
            if (ok) {
                // Removing myself = leaving; close the overlay (models/teams.py:273-275).
                if (member.id == _state.value.myUserId) close() else loadMembers(teamId)
                loadTeams()
            }
        }
    }

    fun setRole(member: TeamMemberUserRow, role: String) {
        val teamId = _state.value.openTeamId ?: return
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val ok = runCatching { apis.setMemberRole(teamId, listOf(member.id), role) }.isSuccess
            _state.update { it.copy(busy = false, error = if (ok) null else "Updating the role failed") }
            if (ok) {
                loadMembers(teamId)
                loadTeams()
            }
        }
    }

    fun join(team: TeamRow) {
        viewModelScope.launch {
            _state.update { it.copy(busy = true, error = null) }
            val ok = runCatching { apis.join(team.id) }.isSuccess
            _state.update { it.copy(busy = false, error = if (ok) null else "Joining the team failed") }
            if (ok) {
                loadTeams()
                loadJoinable()
            }
        }
    }
}

// ── Rules (proofs: docs/protocol-notes.md §Teams) ───────────────────────────

/** The caller's role label; null role = not a member (models/teams.py:204). */
internal fun teamsRoleLabel(role: String?): String = when (role) {
    "owner" -> "Owner"
    "member" -> "Member"
    else -> "—"
}

/** Member-row role label — same map, members always carry one (:217). */
internal fun teamsMemberRoleLabel(role: String): String = if (role == "owner") "Owner" else "Member"

/** Identifier chip text (uppercase pattern enforced server-side, models/
 *  teams.py:147-149); null hides the chip. */
internal fun teamsIdentifierLabel(identifier: String?): String? = identifier?.takeIf { it.isNotBlank() }

/** True when the caller may open member management on the team
 *  (TeamResponse.role == 'owner' covers ancestor owners, routers/teams.py:
 *  42-59). */
internal fun teamsIsOwner(team: TeamRow): Boolean = team.role == "owner"

/** The demotion/promotion target for a member row's role button. */
internal fun teamsOppositeRole(role: String): String = if (role == "owner") "member" else "owner"

// ── Screen ──────────────────────────────────────────────────────────────────

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TeamsScreen(
    ui: TeamsUi,
    actions: TeamsActions,
    modifier: Modifier = Modifier,
) {
    val open = ui.openTeam
    var createOpen by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize()) {
        Scaffold(
            modifier = modifier.semantics { testTag = "teams_screen" },
            topBar = {
                TopAppBar(
                    title = { Text("Teams", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    navigationIcon = {
                        IconButton(onClick = actions.onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    },
                )
            },
            floatingActionButton = {
                FloatingActionButton(onClick = { createOpen = true }) {
                    Icon(Icons.Filled.Add, contentDescription = "New team")
                }
            },
        ) { padding ->
            Column(Modifier.padding(padding).fillMaxSize().fillMaxWidth()) {
                ui.error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp))
                }
                if (ui.loading && ui.teams.isEmpty()) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
                LazyColumn(modifier = Modifier.fillMaxSize()) {
                    items(ui.teams, key = { it.id }) { team ->
                        TeamListRow(team = team, onClick = { actions.onOpen(team) })
                        HorizontalDivider()
                    }
                    if (ui.joinable.isNotEmpty()) {
                        item(key = "joinable_header") {
                            Text(
                                "Joinable",
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .padding(horizontal = 16.dp, vertical = 6.dp)
                                    .semantics { testTag = "teams_joinable_header" },
                            )
                        }
                        items(ui.joinable, key = { "join_${it.id}" }) { team ->
                            JoinableRow(team = team, busy = ui.busy, onJoin = { actions.onJoin(team) })
                            HorizontalDivider()
                        }
                    }
                    if (ui.teams.isEmpty() && ui.joinable.isEmpty() && !ui.loading && ui.error == null) {
                        item {
                            Text(
                                "No teams yet.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(16.dp),
                            )
                        }
                    }
                }
            }
        }

        // The detail overlay stacks ABOVE the scaffold (the calendar/tasks
        // pattern — material3 1.4.0 has no Dialog).
        if (open != null) {
            TeamDetailOverlay(
                team = open,
                members = ui.members,
                memberSearch = ui.memberSearch,
                myUserId = ui.myUserId,
                busy = ui.busy,
                onClose = actions.onClose,
                onAddMembers = actions.onAddMembers,
                onSearchMembers = actions.onSearchMembers,
                onCloseSearch = actions.onCloseSearch,
                onRemoveMember = actions.onRemoveMember,
                onSetRole = actions.onSetRole,
            )
        }
    }

    if (createOpen) {
        CreateTeamDialog(
            busy = ui.busy,
            onDismiss = { createOpen = false },
            onCreate = { name, identifier, description, isPrivate ->
                createOpen = false
                actions.onCreate(name, identifier, description, isPrivate)
            },
        )
    }
}

/** List row: name + identifier chip + member count + my role. */
@Composable
private fun TeamListRow(team: TeamRow, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp)
            .semantics { testTag = "team_row_" + team.id },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(team.name.ifBlank { "Untitled" }, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                teamsIdentifierLabel(team.identifier)?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                    )
                }
            }
            Text(
                "${team.member_count ?: 0} members",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            teamsRoleLabel(team.role),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { testTag = "team_role_${team.id}" },
        )
    }
}

/** Joinable row: name + Join button. */
@Composable
private fun JoinableRow(team: TeamRow, busy: Boolean, onJoin: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp)
            .semantics { testTag = "joinable_row_" + team.id },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(team.name.ifBlank { "Untitled" }, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                team.description?.takeIf { it.isNotBlank() } ?: "Public team",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        OutlinedButton(onClick = onJoin, enabled = !busy) { Text("Join") }
    }
}

/**
 * Full-screen team detail (the calendar/tasks overlay pattern): member list
 * with role labels, add-member search picker (rides /users/search — every
 * verified user, routers/users.py:170-177), owner-only role toggles and
 * remove/leave.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TeamDetailOverlay(
    team: TeamRow,
    members: List<TeamMemberUserRow>,
    memberSearch: List<TeamSearchUserRow>?,
    myUserId: String?,
    busy: Boolean,
    onClose: () -> Unit,
    onAddMembers: (List<String>) -> Unit,
    onSearchMembers: (String) -> Unit,
    onCloseSearch: () -> Unit,
    onRemoveMember: (TeamMemberUserRow) -> Unit,
    onSetRole: (TeamMemberUserRow, String) -> Unit,
) {
    var searchQuery by remember(team.id) { mutableStateOf("") }
    val isOwner = teamsIsOwner(team)

    Surface(modifier = Modifier.fillMaxSize().semantics { testTag = "team_detail_overlay" }) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            TopAppBar(
                title = { Text(team.name.ifBlank { "Team" }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
            )
            Column(Modifier.padding(horizontal = 16.dp)) {
                team.description?.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 10.dp)) {
                    Text("Members", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = { onSearchMembers(""); }, enabled = !busy) { Text("Add") }
                }
                if (memberSearch != null) {
                    // The add-member picker: query field + results; tapping a
                    // result adds that user and closes the picker.
                    OutlinedTextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it; onSearchMembers(it) },
                        label = { Text("Search users") },
                        singleLine = true,
                        trailingIcon = {
                            IconButton(onClick = onCloseSearch) { Text("✕", color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    memberSearch.forEach { user ->
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                            Column(Modifier.weight(1f)) {
                                Text(user.name.ifBlank { user.email }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    user.email,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            TextButton(onClick = { onAddMembers(listOf(user.id)) }, enabled = !busy) { Text("Add") }
                        }
                    }
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                }
                members.forEach { member ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp)
                            .semantics { testTag = "team_member_${member.id}" },
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(member.name.ifBlank { member.email }, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                member.email,
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            teamsMemberRoleLabel(member.role),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(end = 8.dp),
                        )
                        if (isOwner) {
                            TextButton(
                                onClick = { onSetRole(member, teamsOppositeRole(member.role)) },
                                enabled = !busy,
                            ) {
                                Text(if (member.role == "owner") "Demote" else "Promote")
                            }
                        }
                        if (member.id == myUserId || isOwner) {
                            TextButton(onClick = { onRemoveMember(member) }, enabled = !busy) {
                                Text(if (member.id == myUserId) "Leave" else "Remove")
                            }
                        }
                    }
                    HorizontalDivider()
                }
                if (members.isEmpty()) {
                    Text(
                        "No members.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                }
            }
        }
    }
}

/** Create: name* + identifier + description + private switch (TeamForm,
 *  models/teams.py:151-199). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CreateTeamDialog(
    busy: Boolean,
    onDismiss: () -> Unit,
    onCreate: (name: String, identifier: String, description: String, isPrivate: Boolean) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var identifier by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var isPrivate by remember { mutableStateOf(true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New team") },
        text = {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = identifier,
                    onValueChange = { identifier = it },
                    label = { Text("Identifier") },
                    supportingText = { Text("A-Z0-9_, 2-10 chars") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Description") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp),
                )
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
                    Text("Private", Modifier.weight(1f))
                    Switch(checked = isPrivate, onCheckedChange = { isPrivate = it })
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onCreate(name, identifier, description, isPrivate) },
                enabled = !busy && name.isNotBlank(),
            ) { Text("Create") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}