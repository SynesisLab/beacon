package dev.beacon.core.data

/**
 * C5b · the proxy-cookie capture rules (ADR-0012 follow-up). The OAuth
 * sign-in WebView ([dev.beacon.feature.onboarding.OAuthProviderSheet]) owns
 * the global CookieManager; behind a reverse proxy the proxy sets its own
 * cookies (Cloudflare clearance, session affinity, …) that OkHttp never
 * sees. The capture flow reads the instance origin's cookies from the
 * WebView's store and replays them on every same-origin OkHttp request —
 * the "full WebView capture flow" ADR-0012 deferred.
 *
 * The JWT half of the capture is the existing `token` cookie →
 * [SessionStore.adoptCredentials] path; this object owns the cookie half.
 *
 * Pure string-level (no Android) so it unit-tests on the JVM, mirroring
 * [CustomHeaders]. Storage lives in SecureStore (Keystore) under
 * [SecureStore.PROXY_COOKIES_ALIAS]; wiped on sign-out.
 */
object ProxyCookieCapture {

    /**
     * Cookies Beacon manages itself — never replayed as proxy cookies.
     * `token` rides `Authorization: Bearer`; `mfa_challenge` names the MFA
     * step (oauth.py:2419-2427). Everything else the WebView captured is a
     * proxy/server session cookie and rides the replay.
     */
    val MANAGED = setOf("token", "mfa_challenge")

    /**
     * Parse a Cookie-header string (the WebView's `getCookie` form) into
     * name→value pairs, dropping the managed cookies and empty entries.
     * Never throws on odd input — a damaged capture degrades to empty.
     */
    fun capture(cookieHeader: String?): Map<String, String> {
        if (cookieHeader.isNullOrBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in cookieHeader.split(';')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val name = pair.substring(0, idx).trim()
            val value = pair.substring(idx + 1).trim()
            if (name.isEmpty() || value.isEmpty()) continue
            if (name in MANAGED) continue
            out[name] = value
        }
        return out
    }

    /** The SecureStore blob form of a captured map (Cookie-header syntax). */
    fun encode(cookies: Map<String, String>): String =
        cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }

    /**
     * Decodes a stored blob defensively: a damaged or hand-edited file yields
     * an empty (not throwing) map. The stored form IS a Cookie-header string,
     * so [capture] is the decoder.
     */
    fun decode(stored: String?): Map<String, String> = capture(stored)
}