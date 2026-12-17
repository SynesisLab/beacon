package dev.beacon.core.api

import dev.beacon.core.network.await
import dev.beacon.core.network.decodeJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

// ── B10 external apps — wire proof in docs/protocol-notes.md §Apps
// (verified against the open-webui clone 2026-12-17) ──────────────────────────
// Mount: /api/v1/apps (main.py:808); gate `apps.enable` (config.py:2156,
// default FALSE) surfaced as features.enable_apps (main.py:2415, :2534).
// Every route 404s while the gate is off (routers/apps.py:46-47,
// utils/apps.py:237-238). BARE bodies, no {data} wrapper.
// VISIBILITY: GET /apps answers a BARE list; non-admins only see rows with
// is_active AND an access grant (routers/apps.py:51-54).
// SECRET: api_key never leaves the model (Field(exclude=True),
// models/apps.py:40) — `configured` = bool(api_key) (utils/apps.py:229) is
// the only client-visible trace. data strips connection_token/webui_url
// (:230).
// TIMESTAMP NOTE: created_at/updated_at are NANoseconds (time.time_ns(),
// routers/apps.py:110) — epochToMillis normalizes by magnitude.

/** One app row: every AppResponse field (models/apps.py:248-257).
 *  `connection_status` is one of connecting/connected/disconnected (:249).
 *  `data` is the raw JSON blob — {url, manifest{...}, granted_scopes,
 *  settings} for installed apps; the rules extract manifest fields with a
 *  schema-velocity-safe reader. */
@Serializable
data class AppRow(
    val id: String = "",
    val slug: String = "",
    val name: String = "",
    val is_active: Boolean = false,
    /** True when an api_key is stored — the key itself never rides the wire. */
    val configured: Boolean = false,
    val data: JsonObject? = null,
    /** ns — normalize at the UI boundary. */
    val created_at: Long? = null,
    val updated_at: Long? = null,
    val connection_status: String = "disconnected",
)

/** The manifest an app server publishes (Manifest, models/apps.py:56-62):
 *  Ed25519 public_key signs its channel messages; requested_scopes is a
 *  subset of the four Scope literals (models/apps.py:53:
 *  channels:mentions:read/messages:read/messages:write/read). */
@Serializable
data class AppManifestRow(
    val id: String = "",
    val name: String = "",
    val description: String = "",
    val profile_image_url: String? = null,
    val public_key: String = "",
    val requested_scopes: List<String> = emptyList(),
)

/** GET /apps/{id} adds the admin access grants (AppAccessResponse,
 *  models/apps.py:260-261; routers/apps.py:148-155). */
@Serializable
data class AppAccessGrantRow(
    val principal_type: String = "", // "user" | "group" | "anyone"
    val principal_id: String = "",   // user/group id, or "*" wildcard
    val permission: String = "",     // "read" | "write"
)

@Serializable
data class AppAccessRow(
    val id: String = "",
    val slug: String = "",
    val name: String = "",
    val is_active: Boolean = false,
    val configured: Boolean = false,
    val data: JsonObject? = null,
    val created_at: Long? = null,
    val updated_at: Long? = null,
    val connection_status: String = "disconnected",
    val access_grants: List<AppAccessGrantRow> = emptyList(),
)

/** An interactive button on an app message (Action, models/apps.py:144-161):
 *  EXACTLY ONE of action_id (POST an interaction) or url (open it) — the
 *  server enforces the xor (:155-158). `context` rides back on the
 *  interaction call. */
@Serializable
data class AppActionRow(
    val action_id: String? = null,
    val label: String = "",
    val url: String? = null,
    val context: JsonObject? = null,
)

/** A rich embed on an app message (Embed, models/apps.py:124-141). */
@Serializable
data class AppEmbedRow(
    val title: String = "",
    val description: String = "",
    val url: String? = null,
    val color: Long? = null,
    val author: AppEmbedAuthorRow? = null,
    val footer: AppEmbedFooterRow? = null,
    val thumbnail: AppEmbedThumbnailRow? = null,
    val fields: List<AppEmbedFieldRow> = emptyList(),
)

@Serializable
data class AppEmbedAuthorRow(val name: String = "")

@Serializable
data class AppEmbedFooterRow(val text: String = "")

@Serializable
data class AppEmbedThumbnailRow(val url: String = "")

@Serializable
data class AppEmbedFieldRow(
    val name: String = "",
    val value: String = "",
    val inline: Boolean = false,
)

/** The answer to POST /{id}/interactions (utils/apps.py:567-585):
 *  `{type:'ack'}` when the app only acknowledges (:571-572), otherwise the
 *  AppChannelReply fields (models/apps.py:186-200) PLUS a `message` dict
 *  when type is message/update and visibility is channel (:576-584). */
@Serializable
data class AppInteractionResult(
    val type: String = "", // message | update | ack | download | error
    val visibility: String = "private", // private | channel
    val title: String = "",
    val filename: String = "",
    val content: String = "",
    val actions: List<AppActionRow> = emptyList(),
    val embeds: List<AppEmbedRow> = emptyList(),
    val reply_to_id: String? = null,
    val parent_id: String? = null,
    /** The created/updated channel message — only on channel-visible
     *  message/update replies (:576-584). */
    val message: JsonObject? = null,
)

/** Access-grant input for create/update (AppForm.access_grants default is
 *  [{principal_type:'user', principal_id:'*', permission:'read'}],
 *  models/apps.py:224-226). */
@Serializable
data class AppAccessGrantInput(
    val principal_type: String = "user",
    val principal_id: String = "*",
    val permission: String = "read",
)

@Singleton
class AppsApis @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val source: InstanceSource,
) {
    private fun requireInstance(): String =
        source.instanceUrl() ?: throw OwuiApiException(0, null, "No connected instance")

    private fun url(path: String) = joinUrl(requireInstance(), path)

    private fun jsonBody(form: JsonObject): okhttp3.RequestBody =
        json.encodeToString(JsonObject.serializer(), form)
            .toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull())

    private fun manifestBody(manifest: AppManifestRow): JsonObject = buildJsonObject {
        put("id", manifest.id)
        put("name", manifest.name)
        put("description", manifest.description)
        manifest.profile_image_url?.let { put("profile_image_url", it) }
        put("public_key", manifest.public_key)
        put("requested_scopes", buildJsonArray { manifest.requested_scopes.forEach { add(JsonPrimitive(it)) } })
    }

    private fun grantsBody(grants: List<AppAccessGrantInput>) = buildJsonObject {
        putJsonArray("access_grants") {
            grants.forEach {
                add(
                    buildJsonObject {
                        put("principal_type", it.principal_type)
                        put("principal_id", it.principal_id)
                        put("permission", it.permission)
                    },
                )
            }
        }
    }

    /**
     * GET /api/v1/apps → BARE list of app rows + connection_status
     * (routers/apps.py:44-55). Admins see every app; regular users only
     * active + granted ones (:51-54). 404 while the gate is off (:46-47).
     */
    suspend fun list(): List<AppRow> = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url("/api/v1/apps")).get().build())
            .await()
            .decodeJson(kotlinx.serialization.builtins.ListSerializer(AppRow.serializer()), json)
    }

    /** GET /api/v1/apps/{id} → AppAccessResponse (+ access_grants), ADMIN
     *  only (routers/apps.py:140-156). */
    suspend fun details(appId: String): AppAccessRow = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url("/api/v1/apps/$appId")).get().build())
            .await()
            .decodeJson(AppAccessRow.serializer(), json)
    }

    /**
     * POST /api/v1/apps/manifest/preview (ADMIN) — AppManifestForm{url*,
     * api_key?, app_id?} → the Manifest (routers/apps.py:61-93). The server
     * BEEPS the app server's manifest endpoint with the key: 400 when no key
     * (:74-75), 400 on 401/403 ("App rejected the API key"), 502 on any other
     * non-200 (:78-83), 400 on a body that fails Manifest validation (:88-92).
     */
    suspend fun previewManifest(
        appUrl: String,
        apiKey: String? = null,
        appId: String? = null,
    ): AppManifestRow = withContext(Dispatchers.IO) {
        val form = buildJsonObject {
            put("url", appUrl)
            apiKey?.let { put("api_key", it) }
            appId?.let { put("app_id", it) }
        }
        client.newCall(
            Request.Builder().url(url("/api/v1/apps/manifest/preview")).post(jsonBody(form)).build(),
        ).await().decodeJson(AppManifestRow.serializer(), json)
    }

    /** POST /api/v1/apps (ADMIN) — AppForm{manifest*, url*, api_key*,
     *  slug*, granted_scopes*, access_grants?} → the app row; granted scopes
     *  must be a subset of the manifest's requested scopes (400,
     *  routers/apps.py:108-109); a duplicate slug 409s (:129-132). New apps
     *  start is_active=false (:116). */
    suspend fun create(
        appUrl: String,
        apiKey: String,
        slug: String,
        manifest: AppManifestRow,
        grantedScopes: List<String>,
        accessGrants: List<AppAccessGrantInput> = listOf(AppAccessGrantInput()),
    ): AppRow = withContext(Dispatchers.IO) {
        val form = buildJsonObject {
            put("url", appUrl)
            put("api_key", apiKey)
            put("slug", slug)
            put("manifest", manifestBody(manifest))
            put("granted_scopes", buildJsonArray { grantedScopes.forEach { add(JsonPrimitive(it)) } })
            val grants = grantsBody(accessGrants)
            grants["access_grants"]?.let { put("access_grants", it) }
        }
        client.newCall(Request.Builder().url(url0()).post(jsonBody(form)).build())
            .await()
            .decodeJson(AppRow.serializer(), json)
    }

    /** The bare mount URL for body-carrying POSTs (no path suffix). */
    private fun url0(): String = url("/api/v1/apps")

    /** PATCH /api/v1/apps/{id} (ADMIN) — AppUpdateForm{is_active?, name?,
     *  settings?, manifest?, granted_scopes?, access_grants?} (routers/
     *  apps.py:162-197). is_active=true is REJECTED with 400 — the app must
     *  be CONNECTED to enable (:167-168); a manifest change must keep the
     *  same identity id (:177-178) and re-review scopes (:179-182, :193-194). */
    suspend fun update(
        appId: String,
        isActive: Boolean? = null,
        name: String? = null,
        settings: JsonObject? = null,
        manifest: AppManifestRow? = null,
        grantedScopes: List<String>? = null,
        accessGrants: List<AppAccessGrantInput>? = null,
    ): AppRow = withContext(Dispatchers.IO) {
        val form = buildJsonObject {
            isActive?.let { put("is_active", it) }
            name?.let { put("name", it) }
            settings?.let { put("settings", it) }
            manifest?.let { put("manifest", manifestBody(it)) }
            grantedScopes?.let { scopes ->
                put("granted_scopes", buildJsonArray { scopes.forEach { add(JsonPrimitive(it)) } })
            }
            accessGrants?.let {
                val grants = grantsBody(it)
                grants["access_grants"]?.let { g -> put("access_grants", g) }
            }
        }
        client.newCall(
            Request.Builder().url(url("/api/v1/apps/$appId")).patch(jsonBody(form)).build(),
        ).await().decodeJson(AppRow.serializer(), json)
    }

    /** POST /api/v1/apps/{id}/connect (ADMIN) — AppConnectionForm{api_key?}
     *  (routers/apps.py:203-233). A CHANGED key drops connection_token/
     *  installation_id (:217-218); no key stored anywhere 400s (:220-221).
     *  Answers the app row with connection_status 'connected' (:233). */
    suspend fun connect(appId: String, apiKey: String? = null): AppRow = withContext(Dispatchers.IO) {
        val form = buildJsonObject {
            apiKey?.let { put("api_key", it) }
        }
        client.newCall(
            Request.Builder().url(url("/api/v1/apps/$appId/connect")).post(jsonBody(form)).build(),
        ).await().decodeJson(AppRow.serializer(), json)
    }

    /** DELETE /api/v1/apps/{id} (ADMIN) — uninstall → the final app row
     *  (routers/apps.py:239-243). */
    suspend fun uninstall(appId: String): AppRow = withContext(Dispatchers.IO) {
        client.newCall(Request.Builder().url(url("/api/v1/apps/$appId")).delete().build())
            .await()
            .decodeJson(AppRow.serializer(), json)
    }

    /**
     * POST /api/v1/apps/{id}/interactions — AppInteractionForm{message_id*,
     * action_id*} (routers/apps.py:249-279, VERIFIED-user route). The message
     * must belong to this app (404, :258-259) and carry the action (400,
     * :262-264); the server invokes the app server over the signed channel
     * and answers {type:'ack'} or the AppChannelReply fields with an optional
     * `message` (utils/apps.py:567-585). The client refetches the channel
     * afterwards — the reply may have created a channel-visible message.
     */
    suspend fun interact(appId: String, messageId: String, actionId: String): AppInteractionResult =
        withContext(Dispatchers.IO) {
            val form = buildJsonObject {
                put("message_id", messageId)
                put("action_id", actionId)
            }
            client.newCall(
                Request.Builder().url(url("/api/v1/apps/$appId/interactions")).post(jsonBody(form)).build(),
            ).await().decodeJson(AppInteractionResult.serializer(), json)
        }
}