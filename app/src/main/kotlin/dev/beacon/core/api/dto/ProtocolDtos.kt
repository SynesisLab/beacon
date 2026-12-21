package dev.beacon.core.api.dto

import kotlinx.serialization.Serializable

/**
 * M0 protocol DTOs. Every field name here is verified against the open-webui
 * clone (see docs/protocol-notes.md §verification-table for file:line proof) and
 * decoded tolerantly (`ignoreUnknownKeys`) — the web UI owns schema velocity,
 * the client is a guest.
 */

/** GET /api/version → open-webui backend/open_webui/main.py:2701-2706. */
@Serializable
data class VersionInfo(
    val version: String? = null,
    val deployment_id: String? = null,
)

/**
 * GET /api/config → main.py:2289-2470+. Only the fields Beacon consumes are
 * decoded; unknown keys are ignored so newer servers never break the client.
 */
@Serializable
data class AppConfig(
    val status: Boolean? = null,
    val name: String? = null,
    val version: String? = null,
    val onboarding: Boolean? = null,
    val features: Features? = null,
    val default_models: String? = null,
    /** ui.* — stores/index.ts:437-446 (iframe_csp = the admin's artifact-embed CSP). */
    val ui: UiConfig? = null,
    /** oauth — main.py:2485-2492 (Phase 3 C): provider buttons + auto-redirect. */
    val oauth: OAuthConfig? = null,
    /** B19 · google_drive — main.py:2627-2630: the GIS credentials the Drive
     *  picker needs (client_id + api_key). Null/blank = connector unconfigured. */
    val google_drive: GoogleDriveConfig? = null,
    /** B19 · onedrive — main.py:2631-2636: the MSAL credentials for the
     *  OneDrive picker (personal + business client ids, SharePoint URL/tenant). */
    val onedrive: OneDriveConfig? = null,
    /** C1 · audio — main.py:2598-2612: the realtime voice-call gate + the
     *  pinned model/voice. Null/`realtime.enabled` false = no call chip. */
    val audio: AudioConfig? = null,
    /** ui.prompt_suggestions → /api/config default_prompt_suggestions (main.py:2505;
     *  web renders ≤3 as chips on the empty-chat placeholder, ChatPlaceholder.svelte). */
    val default_prompt_suggestions: List<PromptSuggestion>? = null,
) {
    val hasFeatures: Boolean get() = features != null
}

/**
 * B18 · GET /api/usage (main.py:2835-2856) — the active-user count + the model
 * ids currently in use. Gated by `enable_public_active_users_count`: the server
 * 403s when the flag is off AND the user is not an admin, so the caller gates
 * the row on the same condition (UserMenu.svelte:104,159).
 */
@Serializable
data class ServerUsage(
    val model_ids: List<String> = emptyList(),
    val user_count: Int = 0,
)

@Serializable
data class PromptSuggestion(
    // The server sends title/content as a plain string OR an array of
    // per-language variants (default_prompt_suggestions vs _i18n; the live
    // 0.13 payload has arrays — a string-only decode crashed ALL of
    // /api/config, blanking every feature gate, 2026-11-06).
    val title: kotlinx.serialization.json.JsonElement? = null,
    val content: kotlinx.serialization.json.JsonElement? = null,
) {
    private fun firstString(e: kotlinx.serialization.json.JsonElement?): String = when (e) {
        is kotlinx.serialization.json.JsonPrimitive -> e.content
        is kotlinx.serialization.json.JsonArray ->
            (e.firstOrNull() as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
        else -> ""
    }
    val titleText: String get() = firstString(title)
    val contentText: String get() = firstString(content)
}

@Serializable
data class UiConfig(
    val iframe_csp: String? = null,
    /** B18 · `ui.response_watermark` (main.py:2642) — appended to every
     *  response's text (ResponseMessage.svelte:261-262). Null/blank = no
     *  watermark. */
    val response_watermark: String? = null,
)

/**
 * B19 · GET /api/config `google_drive` block — main.py:2627-2630. The Google
 * Identity Services credentials the Drive picker needs: `client_id` (the OAuth
 * client) + `api_key` (the GSI key). Both blank when the admin hasn't
 * configured the connector (the gate `enable_google_drive_integration` hides
 * the button anyway — InputMenu.svelte:596).
 */
@Serializable
data class GoogleDriveConfig(
    val client_id: String? = null,
    val api_key: String? = null,
)

/**
 * B19 · GET /api/config `onedrive` block — main.py:2631-2636. The MSAL
 * credentials for the OneDrive picker: separate client ids for personal
 * (`consumers` authority) and business (`sharepoint_tenant_id` authority)
 * accounts, plus the SharePoint URL/tenant for the organizations picker.
 */
@Serializable
data class OneDriveConfig(
    val client_id_personal: String? = null,
    val client_id_business: String? = null,
    val sharepoint_url: String? = null,
    val sharepoint_tenant_id: String? = null,
)

/**
 * C1 · GET /api/config `audio` block — main.py:2598-2612. The realtime voice
 * call gate + the model/voice the server pins for the call. `realtime.enabled`
 * false (or the block absent) hides the call chip (hide, don't crash).
 */
@Serializable
data class AudioConfig(
    val realtime: RealtimeConfig? = null,
)

/** main.py:2599-2603 — `audio.realtime.*`. `model`/`voice` are informational
 *  (the server pins them in the provider session.update, realtime.py:480-509);
 *  only [enabled] gates the UI. */
@Serializable
data class RealtimeConfig(
    val enabled: Boolean? = null,
    val model: String? = null,
    val voice: String? = null,
)

/**
 * GET /api/config `oauth` block — main.py:2485-2492. `providers` maps the
 * provider key → display name (flat strings: OAUTH_PROVIDERS items'
 * `provider.get('name', name)`); it is EMPTY when `oauth.enable` is false —
 * the web hides both the login buttons and the auto-redirect on an empty map
 * (auth/+page.svelte:235, :467). `auto_redirect` mirrors the OAUTH_AUTO_REDIRECT
 * env. Decoded as JsonElement elements so an object-shaped provider value
 * (schema velocity) never crashes the decode; use [providerLabels].
 */
@Serializable
data class OAuthConfig(
    val providers: Map<String, kotlinx.serialization.json.JsonElement> = emptyMap(),
    val auto_redirect: Boolean? = null,
) {
    /** Provider key → display label; falls back to the key when unnamed. */
    val providerLabels: Map<String, String>
        get() = providers.mapValues { (key, value) ->
            val name = when (value) {
                is kotlinx.serialization.json.JsonPrimitive -> value.content
                is kotlinx.serialization.json.JsonObject ->
                    (value["name"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                else -> ""
            }
            name.ifBlank { key }
        }

    val autoRedirect: Boolean get() = auto_redirect == true
}

/** features.* keys verified in main.py features block (M0 subset). */
@Serializable
data class Features(
    // Pre-auth (main.py: "Public: required by login/signup page pre-auth")
    val auth: Boolean? = null,
    val auth_trusted_header: Boolean? = null,
    val enable_signup: Boolean? = null,
    val enable_login_form: Boolean? = null,
    val enable_ldap: Boolean? = null,
    val enable_websocket: Boolean? = null,
    // Post-auth gates (capability flags; hide screens the server doesn't expose —)
    val enable_api_keys: Boolean? = null,
    val enable_folders: Boolean? = null,
    val enable_channels: Boolean? = null,
    val enable_notes: Boolean? = null,
    val enable_memories: Boolean? = null,
    val enable_web_search: Boolean? = null,
    val enable_image_generation: Boolean? = null,
    val enable_title_generation: Boolean? = null,
    val enable_tags_generation: Boolean? = null,
    val enable_follow_up_generation: Boolean? = null,
    val enable_direct_connections: Boolean? = null,
    // gates verified: main.py:2470-2471 (+ main.py's features block)
    val enable_code_execution: Boolean? = null,
    val enable_code_interpreter: Boolean? = null,
    val enable_tools: Boolean? = null,
    val enable_functions: Boolean? = null,
    val enable_tool_servers: Boolean? = null,
    /** v0.14.0+ (main.py:2526-2527): STRICTER than enable_tool_servers —
     *  also requires ≥1 enabled machines.connections row. Pre-0.14 servers
     *  omit it; servers ≥0.14 send BOTH flags (main.py:2525-2527). */
    val enable_machines: Boolean? = null,
    // ── v0.14.0 gate set (main.py:2495-2582) — decode-and-hold: gates are
    //    consumed only as their surfaces land (plan Phases 3+). All nullable;
    //    pre-0.14 servers omit most keys (schema velocity tolerated). ──
    val slim: Boolean? = null,
    val auth_sessions: Boolean? = null,
    val tether: Boolean? = null,
    val enable_signup_password_confirmation: Boolean? = null,
    val websocket_heartbeat_interval: Int? = null,
    val enable_plugins: Boolean? = null,
    val enable_password_change_form: Boolean? = null,
    val enable_version_update_check: Boolean? = null,
    val offline_mode: Boolean? = null,
    val enable_pyodide_file_persistence: Boolean? = null,
    val enable_public_active_users_count: Boolean? = null,
    val enable_easter_eggs: Boolean? = null,
    val folder_max_file_count: Int? = null,
    val enable_teams: Boolean? = null,
    val enable_tasks: Boolean? = null,
    val enable_encrypted_channels: Boolean? = null,
    val enable_apps: Boolean? = null,
    val enable_calendar: Boolean? = null,
    val enable_calendar_subscriptions: Boolean? = null,
    val enable_calendar_publishing: Boolean? = null,
    val enable_calendar_caldav: Boolean? = null,
    val enable_automations: Boolean? = null,
    val enable_automation_webhooks: Boolean? = null,
    val enable_comments: Boolean? = null,
    val enable_notifications: Boolean? = null,
    val enable_context_compaction: Boolean? = null,
    val enable_tool_permissions: Boolean? = null,
    val enable_tool_permissions_auto: Boolean? = null,
    val enable_web_search_confirmation: Boolean? = null,
    val web_search_confirmation_content: String? = null,
    val enable_video_generation: Boolean? = null,
    val enable_autocomplete_generation: Boolean? = null,
    val enable_community_sharing: Boolean? = null,
    val enable_message_rating: Boolean? = null,
    val enable_user_webhooks: Boolean? = null,
    val enable_user_status: Boolean? = null,
    val enable_admin_export: Boolean? = null,
    val enable_admin_chat_access: Boolean? = null,
    val enable_admin_analytics: Boolean? = null,
    val enable_google_drive_integration: Boolean? = null,
    val enable_onedrive_integration: Boolean? = null,
    /** main.py:2570 — the Phase-3 agent-views gate (re-verified: present in
     *  the v0.14.0 authenticated features block). */
    val enable_subagents: Boolean? = null,
    val enable_skill_lazy_loading: Boolean? = null,
    val enable_onedrive_personal: Boolean? = null,
    val enable_onedrive_business: Boolean? = null,
) {
    /** Resolved machines/terminal-servers gate: `enable_machines ?: enable_tool_servers`.
     *  Newer servers' stricter flag wins; older ones fall back to the former name. */
    val machinesEnabled: Boolean? get() = enable_machines ?: enable_tool_servers
}

/**
 * POST /api/v1/auths/signin → auths.py:663 (`SigninResult` union,
 * models/auths.py:96-133). Discriminated manually: a token = success,
 * a next_step = MFA challenge (`enroll|verify|recover`) or pending user.
 */
@Serializable
data class SignInData(
    val token: String? = null,
    val token_type: String? = null,
    val next_step: String? = null,
    val challenge_token: String? = null,
    val expires_in: Int? = null,
    // SessionUserResponse user fields
    val id: String? = null,
    val name: String? = null,
    val email: String? = null,
    val role: String? = null,
    val profile_image_url: String? = null,
    val expires_at: Long? = null,
    /** enroll/confirm only: the one-time recovery codes (MfaEnrollmentResponse). */
    val recovery_codes: List<String>? = null,
) {
    /** Non-null for success (ServerUserResponse flavor); MFA/pending responses have no token. */
    val isTokenSignIn: Boolean get() = token != null
    val isMfaChallenge: Boolean get() = next_step != null && next_step != "pending"
    val isPendingUser: Boolean get() = next_step == "pending"
}

/** POST mfa/enroll/start → {manual_key, qr_code} (MfaSetupResponse,
 *  models/auths.py:137-139); qr_code = a data:image/svg+xml;base64 URI
 *  (utils/mfa.py:259-266). */
@Serializable
data class MfaSetupData(
    val manual_key: String,
    val qr_code: String? = null,
)

/**
 * POST /api/v1/auths/mfa/challenge → MfaChallengeResponse (models/auths.py:123-126;
 * route mfa.py:107-127). The OAuth callback delivers the challenge via the
 * mfa_challenge cookie (oauth.py:2419-2427); this endpoint reads it from the
 * Cookie header and names the step (enroll|verify|recover) plus the challenge
 * token that verify/enroll-confirm then consume (MfaVerifyForm auths.py:155-157).
 */
@Serializable
data class MfaChallengeData(
    val next_step: String = "",
    val challenge_token: String = "",
    val expires_in: Int? = null,
)

/**
 * GET /api/models (main.py:933-977; also aliased /api/v1/models) — the CHAT
 * model list, the exact list the web's model selector shows: base provider
 * models ∪ ACTIVE workspace models ∪ arena, filter pipelines dropped, duplicate
 * ids collapsed, access-filtered. `{"data": [...]}` envelope.
 */
@Serializable
data class ModelDataEnvelope(
    val data: List<OwuiModel> = emptyList(),
)

/** GET /api/v1/models/list → routers/models.py:227-241 ({items, total}). */
@Serializable
data class ModelsPage(
    val items: List<OwuiModel> = emptyList(),
    val total: Int = 0,
)

/** ModelModel (models/models.py:199-217): the /api/v1/models/list item keeps
 *  meta at the TOP LEVEL (the DB row's meta JSON — ModelMeta), while the
 *  chat-registry /api/models shape nests it under info.meta. Both tolerated;
 *  description verified models/models.py:144-146. */
@Serializable
data class OwuiModel(
    val id: String,
    val name: String,
    val info: OwuiModelInfo? = null,
    val meta: OwuiModelMeta? = null,
    /** /api/models only (ollama base models): currently resident in memory
     *  (utils/models.py:69 — `expires_at` present on the raw model). */
    val loaded: Boolean? = null,
    /** C4 · /api/v1/models/list only (ModelModel.base_model_id, models.py:200 —
     *  the upstream model this preset proxies). The chat-registry shape omits
     *  it → null. Feeds the editor's base-model picker pre-selection. */
    val base_model_id: String? = null,
    /** C4 · /api/v1/models/list only (ModelModel.is_active, models.py:204 —
     *  the soft-disable toggle). The chat-registry shape omits it → null. */
    val is_active: Boolean? = null,
    /** C4 · /api/v1/models/list only (ModelAccessResponse.write_access,
     *  models.py:234-238 — creator / access-grant / admin+BYPASS). Gates the
     *  per-row edit/toggle/delete affordances, same rule as Skills rows. */
    val write_access: Boolean? = null,
    /** C4 · the owning connection kind (base models only). The web's base-model
     *  picker filters machines out (stores/index.ts:110-111 + machines.ts:39 —
     *  `owned_by === 'machine' || 'terminal'`); null on workspace rows. */
    val owned_by: String? = null,
) {
    val description: String? get() = info?.meta?.description ?: meta?.description

    /** The server-configured default features for this model
     *  (Chat.svelte:1114-1118: a feature starts ON when every selected model
     *  lists it in defaultFeatureIds; admin checks in utils/automations.py:186). */
    val default_feature_ids: List<String>
        get() = info?.meta?.defaultFeatureIds ?: meta?.defaultFeatureIds ?: emptyList()

    /** The model's default TOOLS/SKILLS selections (Chat.svelte:1121-1135) —
     *  same both-shapes fallback as the features. */
    val default_tool_ids: List<String>
        get() = info?.meta?.toolIds ?: meta?.toolIds ?: emptyList()

    val default_skill_ids: List<String>
        get() = info?.meta?.skillIds ?: meta?.skillIds ?: emptyList()

    /** Admin-hidden from the chat picker (web parity: Selector.svelte:308 —
     *  `!(item.model?.info?.meta?.hidden ?? false)`; both shapes tolerated). */
    val hidden: Boolean
        get() = info?.meta?.hidden == true || meta?.hidden == true
}

@Serializable
data class OwuiModelInfo(
    val meta: OwuiModelMeta? = null,
)

@Serializable
data class OwuiModelMeta(
    val description: String? = null,
    val capabilities: Capabilities? = null,
    val defaultFeatureIds: List<String>? = null,
    /** The model's default workspace selections (Chat.svelte:1121-1142). */
    val toolIds: List<String>? = null,
    val skillIds: List<String>? = null,
    val defaultFilterIds: List<String>? = null,
    /** Admin model-edit "hidden" flag (models.py:327-329 — the editor writes
     *  it, non-admin edits preserve it): the web selector drops hidden models
     *  from the picker (Selector.svelte:308,757 — `info.meta.hidden ?? false`). */
    val hidden: Boolean? = null,
)

@Serializable
data class Capabilities(
    val web_search: Boolean? = null,
    val image_generation: Boolean? = null,
    /** B14: the model declares the generate_video builtin (web MessageInput
     *  ModelCapability union includes 'video_generation'). */
    val video_generation: Boolean? = null,
    val code_interpreter: Boolean? = null,
    /** Open Terminal (web MessageInput.svelte ModelCapability union: 'terminal').
     *  Dropped silently before → a terminal-capable model never seeded the
     *  composer's terminal toggle. */
    val terminal: Boolean? = null,
)

/** GET /api/v1/auths/ — session user (auths.py:178; SessionUserInfoResponse). */
@Serializable
data class SessionUser(
    val id: String? = null,
    val name: String? = null,
    val email: String? = null,
    val role: String? = null,
    val profile_image_url: String? = null,
    /** auths.py:256 — the resolved permission dict (get_permissions,
     *  access_control/__init__.py:47-67): {workspace:{skills,...}, sharing:{...},
     *  features:{...}}. The web gates its Workspace skills tab with
     *  `role === 'admin' || permissions.workspace.skills` (Workspace.svelte:56). */
    val permissions: SessionPermissions? = null,
)

/** The nested slice of the session permissions Beacon reads. */
@Serializable
data class SessionPermissions(
    val workspace: SessionWorkspacePermissions? = null,
)

@Serializable
data class SessionWorkspacePermissions(
    val skills: Boolean? = null,
    /** C4 · the per-user prompts write permission (Workspace.svelte:55,201 —
     *  the web shows its Workspace prompts section for
     *  `role === 'admin' || permissions.workspace.prompts`). */
    val prompts: Boolean? = null,
    /** C4 · the per-user models permission (Workspace.svelte:53,161 — the web
     *  shows its Workspace models section for
     *  `role === 'admin' || permissions.workspace.models`). */
    val models: Boolean? = null,
)