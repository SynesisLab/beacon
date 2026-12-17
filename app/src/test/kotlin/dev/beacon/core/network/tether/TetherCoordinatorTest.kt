package dev.beacon.core.network.tether

import dev.beacon.core.api.OwuiApi
import dev.beacon.core.api.dto.AppConfig
import dev.beacon.core.api.dto.Features
import dev.beacon.core.data.AuthMethod
import dev.beacon.core.data.ServerSettings
import dev.beacon.core.data.SessionStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * B16 tether lifecycle policy (gap-analysis §B16). The coordinator is the
 * gatekeeper: connect only when signed in with a renewable session
 * (AuthMethod.Password — the hello token needs sid+typ=session,
 * tether.py:53-57) AND features.tether (main.py:2498); drop on sign-out;
 * retry transient closes; treat 4001 as dead credentials (markAuthExpired —
 * the M4 401 signal), never retry it.
 *
 * The client mock records calls in counters and returns true from connect
 * (socket opened); the test drives presence/drops/lastCloseCode directly.
 */
class TetherCoordinatorTest {

    private val settingsFlow = MutableStateFlow(ServerSettings())
    private val authExpiredFlow = MutableStateFlow(false)
    private val presence = MutableStateFlow(TetherPresence())
    private val drops = MutableStateFlow(0)
    private val lastCloseCode = MutableStateFlow<Int?>(null)

    private val connectCalls = AtomicInteger()
    private val disconnectCalls = AtomicInteger()

    private val session = mockk<SessionStore>(relaxed = true)
    private val api = mockk<OwuiApi>()
    private val tether = mockk<TetherClient>(relaxed = true)

    init {
        every { session.settings } returns settingsFlow
        every { session.authExpired } returns authExpiredFlow
        every { tether.presence } returns presence
        every { tether.drops } returns drops
        every { tether.lastCloseCode } returns lastCloseCode
        every { tether.connect(any()) } answers { connectCalls.incrementAndGet(); true }
        every { tether.disconnect() } answers { disconnectCalls.incrementAndGet(); Unit }
    }

    private fun signedIn(method: AuthMethod = AuthMethod.Password): ServerSettings =
        ServerSettings(serverUrl = "https://host", authMethod = method)

    private fun gate(tetherEnabled: Boolean?) {
        coEvery { api.config() } returns AppConfig(features = Features(tether = tetherEnabled))
    }

    private fun awaitConnects(expected: Int, timeoutMs: Long = 5_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (connectCalls.get() >= expected) return
            Thread.sleep(10)
        }
        fail("connect() reached ${connectCalls.get()} within ${timeoutMs}ms, wanted $expected")
    }

    @Test
    fun connects_when_signed_in_and_gated() {
        settingsFlow.value = signedIn()
        gate(true)
        val coordinator = TetherCoordinator(session, api, tether)
        awaitConnects(1)
        // Build.MODEL is null on a plain JVM → the pure name rule yields "Beacon".
        assertEquals("Beacon", coordinator.deviceName())
    }

    @Test
    fun never_connects_for_api_key_session() {
        // The hello token must be a session JWT (tether.py:53-57): an API key
        // is rejected server-side, so the feed stays off (hide, don't crash).
        settingsFlow.value = signedIn(AuthMethod.ApiKey)
        gate(true)
        TetherCoordinator(session, api, tether)
        Thread.sleep(300)
        assertEquals(0, connectCalls.get())
        assertTrue(disconnectCalls.get() >= 1)
    }

    @Test
    fun never_connects_when_signed_out() {
        settingsFlow.value = ServerSettings() // empty url, AuthMethod.None
        gate(true)
        TetherCoordinator(session, api, tether)
        Thread.sleep(300)
        assertEquals(0, connectCalls.get())
        assertTrue(disconnectCalls.get() >= 1)
    }

    @Test
    fun gate_off_keeps_the_feed_off() {
        settingsFlow.value = signedIn()
        coEvery { api.config() } returns AppConfig(features = Features(tether = false))
        TetherCoordinator(session, api, tether)
        coVerify(timeout = 5_000) { api.config() }
        Thread.sleep(300)
        assertEquals(0, connectCalls.get())
    }

    @Test
    fun failed_gate_fetch_keeps_the_feed_off() {
        settingsFlow.value = signedIn()
        coEvery { api.config() } throws RuntimeException("network down")
        TetherCoordinator(session, api, tether)
        coVerify(timeout = 5_000) { api.config() }
        Thread.sleep(300)
        assertEquals(0, connectCalls.get())
    }

    @Test
    fun closes_4001_marks_auth_expired_and_does_not_retry() {
        settingsFlow.value = signedIn()
        gate(true)
        TetherCoordinator(session, api, tether)
        awaitConnects(1)
        // The server's single error close (tether.py:173): credentials dead.
        lastCloseCode.value = 4001
        verify(timeout = 5_000, atLeast = 1) { session.markAuthExpired() }
        Thread.sleep(200)
        assertEquals(1, connectCalls.get()) // 4001 never retries
    }

    @Test
    fun transient_drop_retries_after_the_delay() {
        settingsFlow.value = signedIn()
        gate(true)
        val coordinator = TetherCoordinator(session, api, tether)
        coordinator.retryDelayMs = 50
        awaitConnects(1)
        // Transport failure (no code) — retry once after the delay.
        drops.value = 1
        awaitConnects(2)
        Thread.sleep(200)
        assertEquals(2, connectCalls.get())
    }

    @Test
    fun sign_out_disconnects_and_stops_retrying() {
        settingsFlow.value = signedIn()
        gate(true)
        val coordinator = TetherCoordinator(session, api, tether)
        awaitConnects(1)
        settingsFlow.value = ServerSettings(serverUrl = "https://host", authMethod = AuthMethod.None)
        Thread.sleep(300)
        assertTrue(disconnectCalls.get() >= 1)
        // A drop after sign-out must not resurrect the feed.
        coordinator.retryDelayMs = 50
        drops.value = 1
        Thread.sleep(200)
        assertEquals(1, connectCalls.get())
    }
}