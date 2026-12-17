package dev.beacon.feature.onboarding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 3 C — the OAuth callback redirect is the whole wire contract:
 * `{base}/oauth/{provider}/login/callback` 302s to `{base}/auth` carrying
 * exactly one signal (oauth.py:2360-2367, 2415-2455). These tests pin the
 * discrimination (exact "/auth" path + host match) and the cookie parsing
 * against those shapes. Pure JVM — no Android, no WebView.
 */
class OAuthCallbackTest {

    private val instance = "https://ai.example.com"

    // ── isCallbackDestination ────────────────────────────────────────────

    @Test
    fun destination_exactAuthPathOnInstanceHost() {
        assertTrue(OAuthCallback.isCallbackDestination("$instance/auth", instance))
        assertTrue(OAuthCallback.isCallbackDestination("$instance/auth?mfa=1", instance))
        assertTrue(OAuthCallback.isCallbackDestination("$instance/auth?pending=1", instance))
        assertTrue(OAuthCallback.isCallbackDestination("$instance/auth?error=denied", instance))
    }

    @Test
    fun destination_notTheLoginPageOrProviderPages() {
        assertFalse(OAuthCallback.isCallbackDestination("$instance/oauth/google/login", instance))
        assertFalse(OAuthCallback.isCallbackDestination("$instance/auths", instance))
        assertFalse(OAuthCallback.isCallbackDestination("$instance/authenticated/x", instance))
        // Provider/IdP hosts never match.
        assertFalse(
            OAuthCallback.isCallbackDestination("https://accounts.google.com/signin/oauth/authorize", instance),
        )
        assertFalse(OAuthCallback.isCallbackDestination("https://github.com/login/oauth/authorize", instance))
    }

    @Test
    fun destination_keycloakStyleAuthSuffixIsNotTheCallback() {
        // Keycloak's endpoint ends in "/auth" but the path is not EXACTLY
        // "/auth" — the exact-path rule excludes it even on a same-host IdP.
        assertFalse(
            OAuthCallback.isCallbackDestination("https://ai.example.com/realms/master/protocol/openid-connect/auth", instance),
        )
    }

    @Test
    fun destination_portEquivalence() {
        // The redirect base may carry the default port the instance URL omits.
        assertTrue(OAuthCallback.isCallbackDestination("https://ai.example.com:443/auth", "https://ai.example.com"))
        assertTrue(OAuthCallback.isCallbackDestination("https://ai.example.com/auth", "https://ai.example.com:443"))
        assertTrue(OAuthCallback.isCallbackDestination("http://ai.example.com:80/auth", "http://ai.example.com"))
        // A real port difference is a different origin.
        assertFalse(OAuthCallback.isCallbackDestination("https://ai.example.com:8443/auth", instance))
        // A different host is never the callback.
        assertFalse(OAuthCallback.isCallbackDestination("https://other.example.com/auth", instance))
    }

    @Test
    fun destination_oddInputNeverThrows() {
        assertFalse(OAuthCallback.isCallbackDestination("", instance))
        assertFalse(OAuthCallback.isCallbackDestination("not a url", instance))
        assertFalse(OAuthCallback.isCallbackDestination("$instance/auth", ""))
        assertFalse(OAuthCallback.isCallbackDestination("$instance/auth", "nonsense"))
    }

    // ── parseResult ──────────────────────────────────────────────────────

    @Test
    fun parse_tokenCookieIsSignIn() {
        val result = OAuthCallback.parseResult(
            "$instance/auth",
            "token=eyJhbGciOi.session; oauth_session_id=abc",
            null,
        )
        assertEquals(OnboardingViewModel.OAuthResult.SignedIn("eyJhbGciOi.session"), result)
    }

    @Test
    fun parse_mfaChallengeCookieIsMfaChallenge() {
        val result = OAuthCallback.parseResult(
            "$instance/auth?mfa=1",
            null,
            "mfa_challenge=challenge-token-xyz",
        )
        assertEquals(OnboardingViewModel.OAuthResult.MfaChallenge("challenge-token-xyz"), result)
    }

    @Test
    fun parse_pendingMarker() {
        assertEquals(
            OnboardingViewModel.OAuthResult.Pending,
            OAuthCallback.parseResult("$instance/auth?pending=1", null, null),
        )
    }

    @Test
    fun parse_errorMarkerDecodes() {
        val result = OAuthCallback.parseResult("$instance/auth?error=Account%20disabled", null, null)
        assertEquals(OnboardingViewModel.OAuthResult.Failed("Account disabled"), result)
        // A blank error still fails with a default message.
        val blank = OAuthCallback.parseResult("$instance/auth?error=", null, null)
        assertEquals(OnboardingViewModel.OAuthResult.Failed("Sign-in was rejected by the provider."), blank)
    }

    @Test
    fun parse_missingCookieSignalIsUndetermined() {
        // The cookie store can lag the 302's Set-Cookie — never guess.
        assertEquals(
            OnboardingViewModel.OAuthResult.Undetermined,
            OAuthCallback.parseResult("$instance/auth?mfa=1", null, null),
        )
        assertEquals(
            OnboardingViewModel.OAuthResult.Undetermined,
            OAuthCallback.parseResult("$instance/auth", null, null),
        )
        assertEquals(
            OnboardingViewModel.OAuthResult.Undetermined,
            OAuthCallback.parseResult("$instance/auth", "unrelated=1", "also_unrelated=2"),
        )
    }

    // ── cookieValue ──────────────────────────────────────────────────────

    @Test
    fun cookieValue_parsing() {
        assertEquals("abc", OAuthCallback.cookieValue("token=abc", "token"))
        assertEquals("abc", OAuthCallback.cookieValue("token=abc; other=1", "token"))
        assertEquals("1", OAuthCallback.cookieValue("token=abc; other=1", "other"))
        assertNull(OAuthCallback.cookieValue("token=abc", "missing"))
        assertNull(OAuthCallback.cookieValue(null, "token"))
        assertNull(OAuthCallback.cookieValue("token=", "token"))
        // Values are URL-decoded (the error param and cookie values may be encoded).
        assertEquals("a b", OAuthCallback.cookieValue("token=a+b", "token"))
    }
}