package dev.beacon.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dev.beacon.core.data.AuthMethod
import dev.beacon.core.data.SessionStore
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val session: SessionStore,
    private val api: dev.beacon.core.api.OwuiApi,
) : ViewModel() {

    data class UiState(
        val serverUrl: String = "",
        val serverVersion: String? = null,
        val authMethod: AuthMethod = AuthMethod.None,
        val customHeaders: Map<String, String> = emptyMap(),
        val trustUserCa: Boolean = false,
        val signedInEmail: String? = null,
        val signingOut: Boolean = false,
        val themeMode: dev.beacon.core.data.ThemeMode = dev.beacon.core.data.ThemeMode.System,
        /** Sidebar NAV rows the user toggled off (Settings → Sidebar). */
        val hiddenNavRows: Set<String> = emptySet(),
        /** Role badge on the account row (sessionUser().role, cached). */
        val userRole: String? = null,
        /** App lock (biometric/device-credential gate at app open). */
        val appLock: Boolean = false,
        /** ui.enable_password_change_form (main.py:2516; server default TRUE
         *  config.py:1727) — gates the Change-password row. Pre-0.14 servers
         *  omit the key (schema velocity → null → row hidden). */
        val passwordChangeGate: Boolean = false,
        /** B18 · GET /api/usage (main.py:2835-2856) — the active-user count +
         *  running model ids. Null = gated off (403) or fetch failed → row hidden. */
        val serverUsage: dev.beacon.core.api.dto.ServerUsage? = null,
    )

    // The password-change gate is a CONFIG flag (not a session setting): read
    // it from /api/config into a separate flow and fold it into the state.
    private val _passwordChangeGate = MutableStateFlow(false)
    /** B18 · the server usage row (active-user count + running models). */
    private val _serverUsage = MutableStateFlow<dev.beacon.core.api.dto.ServerUsage?>(null)

    // Headers live in SecureStore (Keystore), not the settings DataStore — the
    // two flows combine for display only (names/count never enter settings.json).
    val state: StateFlow<UiState> = combine(session.settings, session.customHeaders, _passwordChangeGate, _serverUsage) { settings, headers, gate, usage ->
        UiState(
            serverUrl = settings.serverUrl,
            serverVersion = settings.serverVersion,
            authMethod = settings.authMethod,
            customHeaders = headers,
            trustUserCa = settings.trustUserCa,
            signedInEmail = settings.signedInEmail,
            themeMode = settings.themeMode,
            hiddenNavRows = settings.hiddenNavRowsSet,
            userRole = settings.userRole,
            appLock = settings.appLock,
            passwordChangeGate = gate,
            serverUsage = usage,
        )
    }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), UiState())

    init {
        viewModelScope.launch {
            runCatching { api.config() }.getOrNull()?.let { config ->
                _passwordChangeGate.value = config.features?.enable_password_change_form == true
            }
            // B18 · the usage endpoint 403s when enable_public_active_users_count
            // is off AND the user is not an admin (main.py:2841-2846); usage()
            // returns null on any failure, so the row hides itself (hide, don't
            // crash). Fetch unconditionally — the server owns the gate.
            _serverUsage.value = runCatching { api.usage() }.getOrNull()
        }
    }

    /** Force light/dark or follow the system (applies instantly via the theme collect). */
    fun setThemeMode(mode: dev.beacon.core.data.ThemeMode) {
        viewModelScope.launch {
            session.update { it.copy(themeMode = mode) }
        }
    }

    /** Settings → App lock: the credential gate applies on the next app open. */
    fun setAppLock(enabled: Boolean) {
        viewModelScope.launch {
            session.update { it.copy(appLock = enabled) }
        }
    }

    /** Sidebar row visibility (user request 2026-11-06) — [rowKey] per SidebarState NAV keys. */
    fun setNavRowHidden(rowKey: String, hidden: Boolean) {
        viewModelScope.launch {
            session.update { current ->
                val next = current.hiddenNavRowsSet.let { set ->
                    if (hidden) set + rowKey else set - rowKey
                }
                current.copy(hiddenNavRows = next.sorted().ifEmpty { null } ?: next.toList())
            }
        }
    }

    /** Clears Keystore secrets + settings; the nav host returns to onboarding. */
    fun signOut() {
        viewModelScope.launch {
            session.signOut()
        }
    }

    /**
     * Settings → Change password: POST /auths/update/password (auths.py:330).
     * On success the issued session is stale — sign out (web parity
     * UpdatePassword.svelte: "Password updated. Please sign in again.").
     * [onResult] receives null on success or a friendly error message.
     */
    fun changePassword(current: String, new: String, onResult: (String?) -> Unit) {
        viewModelScope.launch {
            runCatching { api.updatePassword(current, new) }
                .onSuccess { ok ->
                    if (ok) {
                        session.signOut()
                        onResult(null)
                    } else {
                        onResult("Password not updated. Check your current password.")
                    }
                }
                .onFailure { e -> onResult(e.message ?: "Password not updated.") }
        }
    }
}