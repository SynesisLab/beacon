package dev.beacon.core.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C5b · the proxy-cookie capture rules (ADR-0012 follow-up). The capture
 * grabs the sign-in WebView's instance-origin cookies, drops the ones Beacon
 * manages (`token`/`mfa_challenge`), and replays the rest on same-origin
 * OkHttp requests. Pure JVM — no Android, no WebView.
 */
class ProxyCookieCaptureTest {

    @Test
    fun capture_dropsManagedCookies() {
        // `token` rides Authorization: Bearer; `mfa_challenge` names the MFA
        // step — neither is a proxy cookie.
        val captured = ProxyCookieCapture.capture("token=jwt-abc; mfa_challenge=chal-1; cf_clearance=xyz")
        assertEquals(mapOf("cf_clearance" to "xyz"), captured)
    }

    @Test
    fun capture_keepsEveryNonManagedCookie() {
        val captured = ProxyCookieCapture.capture(
            "cf_clearance=abc; session_affinity=node-3; oauth_session_id=sess-9",
        )
        assertEquals(
            mapOf(
                "cf_clearance" to "abc",
                "session_affinity" to "node-3",
                "oauth_session_id" to "sess-9",
            ),
            captured,
        )
    }

    @Test
    fun capture_handlesOddInput() {
        // Null / blank / no-'=' / empty value / empty name — never throws.
        assertTrue(ProxyCookieCapture.capture(null).isEmpty())
        assertTrue(ProxyCookieCapture.capture("").isEmpty())
        assertTrue(ProxyCookieCapture.capture("   ").isEmpty())
        assertTrue(ProxyCookieCapture.capture("no-equals-here").isEmpty())
        assertTrue(ProxyCookieCapture.capture("empty-value=").isEmpty())
        assertTrue(ProxyCookieCapture.capture("=empty-name").isEmpty())
        // A value containing '=' survives (split at the FIRST '=').
        assertEquals(
            mapOf("b64" to "abc=="),
            ProxyCookieCapture.capture("b64=abc=="),
        )
    }

    @Test
    fun capture_trimsWhitespace() {
        val captured = ProxyCookieCapture.capture("  cf_clearance = abc ;  x = y  ")
        assertEquals(mapOf("cf_clearance" to "abc", "x" to "y"), captured)
    }

    @Test
    fun encodeRoundTrips() {
        val cookies = mapOf("cf_clearance" to "abc", "session_affinity" to "node-3")
        val encoded = ProxyCookieCapture.encode(cookies)
        assertEquals("cf_clearance=abc; session_affinity=node-3", encoded)
        // The stored form IS a Cookie-header string — decode re-parses it.
        assertEquals(cookies, ProxyCookieCapture.decode(encoded))
    }

    @Test
    fun decode_isDefensive() {
        // A damaged or hand-edited blob degrades to empty, never throws.
        assertTrue(ProxyCookieCapture.decode(null).isEmpty())
        assertTrue(ProxyCookieCapture.decode("").isEmpty())
        assertTrue(ProxyCookieCapture.decode("garbage;;;noequals").isEmpty())
        // decode drops managed cookies too (a hand-edited blob can't smuggle
        // `token` back in as a proxy cookie).
        assertEquals(
            mapOf("cf_clearance" to "abc"),
            ProxyCookieCapture.decode("token=jwt; cf_clearance=abc"),
        )
    }
}