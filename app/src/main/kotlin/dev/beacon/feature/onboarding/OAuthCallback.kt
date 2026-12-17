package dev.beacon.feature.onboarding

import java.net.URI
import java.net.URLDecoder

/**
 * Pure parsing of the OAuth callback redirect (Phase 3 C). The provider's
 * login completes at the server callback (GET /oauth/{provider}/login/callback,
 * main.py:3074-3092), which 302s to `{redirect_base_url}/auth`
 * (oauth.py:2360-2367) carrying ONE of:
 *
 *  - the `token` cookie — httponly=false, so a client can read it
 *    (oauth.py:2430-2437); the web does exactly this with document.cookie
 *    (auth/+page.svelte:163-189);
 *  - `?mfa=1` + the `mfa_challenge` cookie (httponly, path
 *    /api/v1/auths/mfa, oauth.py:2419-2427) — the step is then named by
 *    POST /api/v1/auths/mfa/challenge (mfa.py:107-127);
 *  - `?pending=1` (oauth.py:2415-2417) — account awaiting admin activation;
 *  - `?error=…` URL-encoded (oauth.py:2363-2365).
 *
 * Everything here is string-level (java.net.URI) so it unit-tests on the JVM
 * without Android. The sheet supplies the two cookie jars read from the
 * global CookieManager; [parseResult] never crashes on odd input.
 */
object OAuthCallback {

    /** The mfa_challenge cookie's path suffix (oauth.py:2424, path=
     *  '/api/v1/auths/mfa'). */
    const val MFA_COOKIE_PATH = "/api/v1/auths/mfa"

    /**
     * True when [url] IS the callback's redirect destination: path exactly
     * "/auth" on the instance's host. Exactness matters — provider pages end
     * in /authorize, /login or /auth/realms/… (Keycloak), never exactly
     * /auth; the host match excludes them outright. Default ports (443/80)
     * compare equal to an absent port (the redirect base may carry either).
     */
    fun isCallbackDestination(url: String, instanceUrl: String): Boolean {
        val instance = runCatching { URI(instanceUrl) }.getOrNull() ?: return false
        val candidate = runCatching { URI(url) }.getOrNull() ?: return false
        if (candidate.path != "/auth") return false
        if (candidate.host != instance.host) return false
        return effectivePort(candidate) == effectivePort(instance)
    }

    /**
     * Classify the callback redirect. [originCookies] is the Cookie-store
     * string for the redirect URL itself; [mfaPathCookies] the same for
     * `{url}/api/v1/auths/mfa` (the challenge cookie's path scope). A missing
     * cookie signal yields [OnboardingViewModel.OAuthResult.Undetermined] —
     * the cookie store may still be settling after the 302 — so the caller
     * polls instead of guessing.
     */
    fun parseResult(
        url: String,
        originCookies: String?,
        mfaPathCookies: String?,
    ): OnboardingViewModel.OAuthResult {
        val params = queryParams(url)
        params["error"]?.let {
            return OnboardingViewModel.OAuthResult.Failed(
                it.ifBlank { "Sign-in was rejected by the provider." },
            )
        }
        if (params.containsKey("pending")) return OnboardingViewModel.OAuthResult.Pending
        cookieValue(originCookies, "token")?.let {
            return OnboardingViewModel.OAuthResult.SignedIn(it)
        }
        cookieValue(mfaPathCookies, "mfa_challenge")?.let {
            return OnboardingViewModel.OAuthResult.MfaChallenge(it)
        }
        return OnboardingViewModel.OAuthResult.Undetermined
    }

    /** The value of `name` in a Cookie-header string, URL-decoded; null when
     *  absent or empty. */
    fun cookieValue(cookieHeader: String?, name: String): String? {
        if (cookieHeader == null) return null
        return cookieHeader.split(';')
            .map { it.trim() }
            .firstOrNull { it.startsWith("$name=") }
            ?.substringAfter('=')
            ?.let { runCatching { URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
            ?.takeIf { it.isNotEmpty() }
    }

    private fun queryParams(url: String): Map<String, String> {
        val query = runCatching { URI(url).query }.getOrNull().orEmpty()
        if (query.isEmpty()) return emptyMap()
        return query.split('&').mapNotNull { pair ->
            val idx = pair.indexOf('=')
            when {
                idx <= 0 -> pair to ""
                else -> pair.substring(0, idx) to decode(pair.substring(idx + 1))
            }
        }.toMap()
    }

    private fun decode(value: String): String =
        runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)

    private fun effectivePort(uri: URI): Int = when {
        uri.port != -1 -> uri.port
        uri.scheme.equals("https", ignoreCase = true) -> 443
        else -> 80
    }
}