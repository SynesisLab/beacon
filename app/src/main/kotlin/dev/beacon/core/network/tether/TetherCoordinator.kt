package dev.beacon.core.network.tether

import android.os.Build
import dev.beacon.core.api.OwuiApi
import dev.beacon.core.data.AuthMethod
import dev.beacon.core.data.ServerSettings
import dev.beacon.core.data.SessionStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * B16 tether lifecycle (gap-analysis): keeps the tether feed connected while
 * the session allows it, and nothing otherwise (self-starting, like
 * SessionStore — injected once by BeaconApp so it lives for the process).
 *
 * Gate: `features.tether` (main.py:2498) AND a renewable human session — the
 * hello token must carry `sid` + `typ: session` (tether.py:53-57), so an
 * API-key session never connects (hide, don't crash). While connected, the
 * server lists the device as a machine (`tether:<connection_id>`,
 * utils/tether.py:558-583) and refreshes the model cache for the user
 * (tether.py:25-31 changed()).
 *
 * Retry policy: transient drops (transport failure — no code — or 1000/1011)
 * retry after [RETRY_DELAY_MS]; 4001 is the server's single error close for
 * BOTH handshake rejection and expired session (tether.py:173, :100, :119) —
 * the credentials are dead, so the coordinator raises the same signal as the
 * M4 401 path (`session.markAuthExpired`) and the re-auth banner drives the
 * reconnect (adoptCredentials clears authExpired → this re-evaluates).
 */
@Singleton
class TetherCoordinator @Inject constructor(
    private val session: SessionStore,
    private val api: OwuiApi,
    private val tether: TetherClient,
) {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    /** True while the feed should be connected (signed in + gated). */
    private var wantConnected = false
    private var gate = false
    private var gateUrl: String? = null
    private var retryJob: Job? = null
    private var connectInFlight = false

    /** Internal knob so tests can shrink the retry delay (no DI churn). */
    internal var retryDelayMs: Long = RETRY_DELAY_MS

    init {
        scope.launch {
            combine(session.settings, session.authExpired) { settings, expired -> settings to expired }
                .collect { (settings, expired) -> onSettings(settings, expired) }
        }
        scope.launch {
            // drops (not presence alone) is the change trigger: a transport
            // failure before `ready` leaves presence false→false, so combine
            // on presence alone would not re-emit. lastCloseCode rides along
            // for the retry policy (4001 = credentials dead).
            combine(tether.presence, tether.drops, tether.lastCloseCode) { presence, _, code ->
                presence.connected to code
            }.collect { (connected, code) -> onFeedChange(connected, code) }
        }
    }

    private fun onSettings(settings: ServerSettings, expired: Boolean) {
        val signedIn = settings.serverUrl.isNotBlank() && settings.authMethod == AuthMethod.Password && !expired
        if (!signedIn) {
            wantConnected = false
            retryJob?.cancel(null)
            tether.disconnect()
            gate = false
            gateUrl = null
            connectInFlight = false
            return
        }
        if (gateUrl != settings.serverUrl) {
            // New origin (or first sign-in): fetch the gate once per origin.
            // A failed fetch keeps the feed off (hide, don't crash).
            gateUrl = settings.serverUrl
            gate = false
            val origin = settings.serverUrl
            scope.launch {
                val gated = runCatching { api.config() }.getOrNull()?.features?.tether == true
                if (gateUrl != origin) return@launch // stale fetch — a newer origin won
                gate = gated
                if (gated) ensureConnected()
            }
            return
        }
        if (gate) ensureConnected()
    }

    private fun ensureConnected() {
        wantConnected = true
        if (connectInFlight || tether.presence.value.connected) return
        connectInFlight = true
        // false = no session credential yet (nothing opened): leave
        // connectInFlight clear so the next settings emit retries.
        if (!tether.connect(deviceName())) connectInFlight = false
    }

    /** Fires on every feed-state change; only drops/ready reach it while
     *  wantConnected (presence false→false is not an emission). */
    private fun onFeedChange(connected: Boolean, code: Int?) {
        if (connected) {
            connectInFlight = false
            return
        }
        if (!wantConnected) return
        if (code == 4001) {
            connectInFlight = false
            session.markAuthExpired()
            return
        }
        scheduleRetry()
    }

    private fun scheduleRetry() {
        retryJob?.cancel(null)
        retryJob = scope.launch {
            delay(retryDelayMs)
            if (wantConnected && gate && !tether.presence.value.connected) {
                connectInFlight = true
                if (!tether.connect(deviceName())) connectInFlight = false
            } else {
                connectInFlight = false
            }
        }
    }

    /** The presence name for the hello (tetherDeviceName — pure, testable). */
    internal fun deviceName(): String = tetherDeviceName(Build.MODEL)

    companion object {
        const val RETRY_DELAY_MS = 10_000L
    }
}

/**
 * The presence name other clients see (the machine row's name field,
 * utils/tether.py:568). Server rule: 1–100 chars after trim (tether.py:61-63).
 * Pure so it is testable without a device.
 */
fun tetherDeviceName(model: String?): String {
    val trimmed = model?.trim().orEmpty()
    return if (trimmed.isEmpty()) "Beacon" else "Beacon · $trimmed".take(100)
}