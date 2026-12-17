package dev.beacon.core.api

import dev.beacon.core.network.await
import dev.beacon.core.network.decodeJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import javax.inject.Inject
import javax.inject.Singleton

// ── B11 session management — wire proof in docs/protocol-notes.md §Sessions
// (verified against the open-webui clone 2026-12-17) ──────────────────────────
// Mount: the sessions router rides the auths router — auths.py:93 includes it
// at prefix '/sessions', auths itself mounts at /api/v1/auths (main.py:802),
// so every route lives under /api/v1/auths/sessions. The gate is
// features.auth_sessions (main.py:2497) — HARDCODED True on v0.14.0+; pre-0.14
// servers omit the key (schema velocity → null → row hidden).
// LIST: GET /auths/sessions answers a BARE list of {id, created_at,
// updated_at, expires_at, name} — only rows with a refresh_token_id AND
// expires_at > now, newest first (models/auth_sessions.py:78-95).
// TIMESTAMP NOTE: created_at/updated_at/expires_at are epoch SECONDS
// (`int(time.time())`, models/auth_sessions.py:52) — epochToMillis normalizes
// by magnitude, unlike the ns apps/calendar surfaces.

/** One renewable human session (AuthSessions.list projection,
 *  models/auth_sessions.py:88-94): the client-chosen `name` plus the three
 *  epoch-SECOND stamps. `data.name` is the only client-visible field — the
 *  refresh_token_id and the encrypted token never ride the wire. */
@Serializable
data class SessionRow(
    val id: String = "",
    val name: String = "",
    val created_at: Long = 0,
    val updated_at: Long = 0,
    val expires_at: Long = 0,
)

@Singleton
class SessionsApis @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val source: InstanceSource,
) {
    private fun requireInstance(): String =
        source.instanceUrl() ?: throw OwuiApiException(0, null, "No connected instance")

    private fun url(path: String) = joinUrl(requireInstance(), path)

    /**
     * GET /api/v1/auths/sessions → BARE list of live sessions, newest first
     * (routers/sessions.py:263-265; models/auth_sessions.py:78-95). Only rows
     * with a refresh_token_id and expires_at > now are listed — an expired or
     * never-exchanged login request never appears.
     */
    suspend fun list(): List<SessionRow> = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url("/api/v1/auths/sessions")).get().build())
            .await()
            .decodeJson(kotlinx.serialization.builtins.ListSerializer(SessionRow.serializer()), json)
    }

    /**
     * DELETE /api/v1/auths/sessions/{id} → {status: true} (routers/sessions.py:
     * 310-314). 404 when the session is not the caller's (or already gone).
     */
    suspend fun revoke(sessionId: String): Boolean = withContext(Dispatchers.IO) {
        client.newCall(
            Request.Builder().url(url("/api/v1/auths/sessions/$sessionId")).delete().build(),
        ).await().decodeJson(RevokeResponse.serializer(), json).status
    }

    /**
     * DELETE /api/v1/auths/oauth/sessions/{provider} → true (routers/auths.py:
     * 1051-1075). Disconnects the caller's OAuth session for a provider (e.g.
     * 'mcp:server-id'); 404 when no session exists for that provider. The
     * provider is a PATH segment that may itself contain ':' — encoded, never
     * split.
     */
    suspend fun deleteOAuthSession(provider: String): Boolean = withContext(Dispatchers.IO) {
        // The provider is a PATH segment that may contain ':' (e.g.
        // 'mcp:server-id'); encode it like the web's encodeURIComponent
        // (IntegrationsMenu.svelte:795) so the colon rides as %3A.
        val enc = java.net.URLEncoder.encode(provider, "UTF-8")
        client.newCall(
            Request.Builder().url(url("/api/v1/auths/oauth/sessions/$enc")).delete().build(),
        ).await().decodeJson(Boolean.serializer(), json)
    }

    @Serializable
    private data class RevokeResponse(val status: Boolean = false)
}