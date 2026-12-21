package dev.beacon.core.network

import dev.beacon.core.data.SessionStore
import dev.beacon.core.data.sameOrigin
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import javax.inject.Inject
import javax.inject.Singleton

private const val AUTHORIZATION = "Authorization"
private const val COOKIE = "Cookie"

/**
 * Single place encoding the credential/rules from * auth header + user headers attach to same-origin requests only; never to
 * third-party hosts (HtmlCard WebViews and previews reuse this client).
 *
 * Reserved names: `Authorization`
 * is the credential Beacon manages — a user header may never override it.
 * Names/values with control characters are dropped defensively here even
 * though the editor validates them: OkHttp would throw, and a request must
 * never crash the caller.
 *
 * C5b · [proxyCookies] is the captured reverse-proxy session (the sign-in
 * WebView's CookieManager cookies, minus the managed `token`/`mfa_challenge`).
 * It rides same-origin requests as a `Cookie` header; a manual `Cookie` custom
 * header (attached below) overrides it.
 */
internal fun Request.attachInstanceAuth(
    instanceUrl: String?,
    bearer: String?,
    headers: Map<String, String>,
    proxyCookies: String? = null,
): Request {
    if (instanceUrl.isNullOrBlank() || !sameOrigin(instanceUrl, url.toString())) return this

    val builder = newBuilder()
    if (bearer != null) {
        builder.header(AUTHORIZATION, "Bearer $bearer")
    }
    if (!proxyCookies.isNullOrBlank()) {
        builder.header(COOKIE, proxyCookies)
    }
    headers.forEach { (name, value) ->
        val trimmedName = name.trim()
        if (trimmedName.isEmpty()) return@forEach
        if (dev.beacon.core.data.CustomHeaders.isReserved(trimmedName)) return@forEach
        if (!dev.beacon.core.data.CustomHeaders.isValidName(trimmedName)) return@forEach
        if (!dev.beacon.core.data.CustomHeaders.isValidValue(value)) return@forEach
        builder.header(trimmedName, value.trim())
    }
    return builder.build()
}

/** Pure-JVM-friendly Interceptor for tests: rules identical to [AuthInterceptor]. */
@Suppress("FunctionName")
fun TestInterceptor(
    instanceUrl: String?,
    bearer: String?,
    headers: Map<String, String> = emptyMap(),
    proxyCookies: String? = null,
): Interceptor =
    Interceptor { chain ->
        chain.proceed(chain.request().attachInstanceAuth(instanceUrl, bearer, headers, proxyCookies))
    }

@Singleton
class AuthInterceptor @Inject constructor(
    private val session: SessionStore,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val instanceUrl = session.instanceUrlSnapshot()
        val bearer = instanceUrl?.let { session.credentialFor(it) }
        val proxyCookies = session.proxyCookiesSnapshot().let {
            if (it.isEmpty()) null else dev.beacon.core.data.ProxyCookieCapture.encode(it)
        }
        val response = chain.proceed(
            chain.request().attachInstanceAuth(
                instanceUrl,
                bearer,
                session.customHeadersSnapshot(),
                proxyCookies,
            ),
        )
        // A 401 on a call that CARRIED credentials = dead token/key (M4
        // session-expiry surfacing). Permission denials ride 403, sign-in
        // sends no bearer — so this stays a fair proxy for expiry.
        if (response.code == 401 && bearer != null) {
            session.markAuthExpired()
        }
        return response
    }
}

/**
 * §16.7 evidence loop: one log line per REST call (method URL → status/error),
 * always on (cheap, logcat-only). Sse/socket traffic stays out (frames log via
 * the parser's own counters). `response.peekBody` — the response reads on.
 */
class HttpTraceInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        return try {
            chain.proceed(request).also { response ->
                if (!response.isSuccessful) {
                    val excerpt = runCatching { response.peekBody(300).string() }.getOrNull()
                    android.util.Log.w("BeaconHttp", "← ${response.code} ${request.url.encodedPath} ${excerpt?.take(200)}")
                } else {
                    android.util.Log.i("BeaconHttp", "→ ${request.method} ${request.url.encodedPath} ← ${response.code}")
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("BeaconHttp", "✗ ${request.method} ${request.url.encodedPath} ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
    }
}