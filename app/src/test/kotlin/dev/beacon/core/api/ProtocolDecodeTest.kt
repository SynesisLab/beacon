package dev.beacon.core.api

import dev.beacon.core.api.dto.AppConfig
import dev.beacon.core.api.dto.MfaChallengeData
import dev.beacon.core.api.dto.ModelsPage
import dev.beacon.core.api.dto.SignInData
import dev.beacon.core.api.dto.ServerUsage
import dev.beacon.core.api.dto.VersionInfo
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tolerant-decode fixtures shaped exactly like the server payloads verified in
 * docs/protocol-notes.md. Unknown keys MUST be ignored (schema velocity belongs
 * to the server); missing optional keys must not break decode.
 */
class ProtocolDecodeTest {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    // GET /api/version — main.py:2701-2706
    @Test
    fun version_decodes() {
        val info = json.decodeFromString<VersionInfo>(
            """{"version": "0.7.2", "deployment_id": "abc123", "extra_unknown": true}""",
        )
        assertEquals("0.7.2", info.version)
        assertEquals("abc123", info.deployment_id)
    }

    // GET /api/usage — main.py:2835-2856 (B18 active-user count + running models)
    @Test
    fun usage_decodes() {
        val usage = json.decodeFromString<ServerUsage>(
            """{"model_ids": ["gpt-4", "llama3"], "user_count": 42, "extra_unknown": true}""",
        )
        assertEquals(listOf("gpt-4", "llama3"), usage.model_ids)
        assertEquals(42, usage.user_count)
    }

    // GET /api/usage — empty payload (no models in use) decodes to defaults
    @Test
    fun usage_decodesEmpty() {
        val usage = json.decodeFromString<ServerUsage>("""{}""")
        assertEquals(emptyList<String>(), usage.model_ids)
        assertEquals(0, usage.user_count)
    }

    // B19 · GET /api/config google_drive + onedrive blocks (main.py:2627-2636)
    // — the picker credentials. Decoded so the DrivePickerSheet can hand them
    // to the WebView; absent blocks (connector unconfigured) yield nulls.
    @Test
    fun config_driveConnectorBlocks() {
        val config = json.decodeFromString<AppConfig>(
            """
            {
              "status": true,
              "google_drive": {"client_id": "abc.apps.googleusercontent.com", "api_key": "gapi-key"},
              "onedrive": {
                "client_id_personal": "personal-id",
                "client_id_business": "business-id",
                "sharepoint_url": "https://contoso.sharepoint.com",
                "sharepoint_tenant_id": "tenant-123"
              }
            }
            """.trimIndent(),
        )
        assertEquals("abc.apps.googleusercontent.com", config.google_drive?.client_id)
        assertEquals("gapi-key", config.google_drive?.api_key)
        assertEquals("personal-id", config.onedrive?.client_id_personal)
        assertEquals("business-id", config.onedrive?.client_id_business)
        assertEquals("https://contoso.sharepoint.com", config.onedrive?.sharepoint_url)
        assertEquals("tenant-123", config.onedrive?.sharepoint_tenant_id)
    }

    @Test
    fun config_driveConnectorBlocksAbsentDecodesNull() {
        val config = json.decodeFromString<AppConfig>("""{"status": true}""")
        assertNull(config.google_drive)
        assertNull(config.onedrive)
    }

    // GET /api/config — main.py:2289-2472 (subset fields; unknown keys tolerated)
    @Test
    fun config_decodesWithFeatureGates() {
        val config = json.decodeFromString<AppConfig>(
            """
            {
              "status": true,
              "name": "Self-Hosted UI",
              "version": "0.7.2",
              "oauth": {"providers": {"github": {"name": "GitHub"}}, "auto_redirect": false},
              "features": {
                "auth": true,
                "enable_login_form": true,
                "enable_ldap": false,
                "enable_websocket": true,
                "enable_api_keys": true,
                "enable_folders": true,
                "enable_channels": false,
                "enable_notes": true,
                "enable_web_search": true,
                "enable_title_generation": true,
                "future_gates_and_more": [1, 2, 3],
                "models": [{"id": "irrelevant"}]
              },
              "default_models": "llama-3.1:70b",
              "ui": {
                "default_interface_settings": {},
                "iframe_csp": "default-src 'self'",
                "unrelated_future_key": true
              }
            }
            """.trimIndent(),
        )
        assertEquals("Self-Hosted UI", config.name)
        assertTrue(config.features!!.enable_folders == true)
        assertTrue(config.features!!.enable_channels == false)
        assertEquals("llama-3.1:70b", config.default_models)
        // ui.iframe_csp — stores/index.ts:437-446 (§7.2 card CSP, admin-configured)
        assertEquals("default-src 'self'", config.ui?.iframe_csp)
    }

    // GET /api/config v0.14.0 — the FULL authenticated features block
    // (main.py:2495-2582) must decode with every gate readable, unknown
    // future keys tolerated, and pre-0.14 payloads (keys absent) must yield
    // nulls, never a crash (schema velocity — user report 2026-11-06 family).
    @Test
    fun config_v014FullFeatureGateSet() {
        val config = json.decodeFromString<AppConfig>(
            """
            {
              "status": true,
              "version": "0.14.0",
              "features": {
                "slim": false,
                "auth_sessions": true,
                "tether": true,
                "auth": true,
                "auth_trusted_header": false,
                "enable_signup_password_confirmation": true,
                "enable_ldap": null,
                "enable_signup": true,
                "enable_login_form": true,
                "enable_websocket": true,
                "websocket_heartbeat_interval": 30,
                "enable_api_keys": true,
                "enable_password_change_form": true,
                "enable_version_update_check": true,
                "offline_mode": false,
                "enable_pyodide_file_persistence": false,
                "enable_public_active_users_count": false,
                "enable_easter_eggs": true,
                "enable_plugins": false,
                "enable_tools": true,
                "enable_functions": true,
                "enable_tool_servers": true,
                "enable_machines": false,
                "enable_folders": true,
                "folder_max_file_count": 20,
                "enable_channels": true,
                "enable_teams": true,
                "enable_tasks": true,
                "enable_encrypted_channels": true,
                "enable_apps": true,
                "enable_calendar": true,
                "enable_calendar_subscriptions": false,
                "enable_calendar_publishing": false,
                "enable_calendar_caldav": false,
                "enable_automations": true,
                "enable_automation_webhooks": true,
                "enable_notes": true,
                "enable_comments": true,
                "enable_notifications": true,
                "enable_context_compaction": true,
                "enable_tool_permissions": true,
                "enable_tool_permissions_auto": true,
                "enable_web_search": true,
                "enable_web_search_confirmation": true,
                "web_search_confirmation_content": "Confirm web search?",
                "enable_code_execution": true,
                "enable_code_interpreter": true,
                "enable_image_generation": true,
                "enable_video_generation": true,
                "enable_autocomplete_generation": true,
                "enable_title_generation": true,
                "enable_follow_up_generation": true,
                "enable_tags_generation": true,
                "enable_community_sharing": false,
                "enable_message_rating": true,
                "enable_user_webhooks": true,
                "enable_user_status": true,
                "enable_admin_export": true,
                "enable_admin_chat_access": true,
                "enable_admin_analytics": false,
                "enable_google_drive_integration": false,
                "enable_onedrive_integration": false,
                "enable_memories": true,
                "enable_subagents": true,
                "enable_skill_lazy_loading": true,
                "some_future_gate": {"nested": [1, 2]}
              }
            }
            """.trimIndent(),
        )
        val f = config.features!!
        // The stricter machines gate decodes alongside the legacy one —
        // enable_machines:false while enable_tool_servers:true is exactly the
        // v0.14 shape when no machines.connections row is enabled.
        assertTrue(f.enable_tool_servers == true)
        assertTrue(f.enable_machines == false)
        assertTrue(f.machinesEnabled == false)
        assertTrue(f.enable_subagents == true) // Phase-3 agent-views gate
        assertTrue(f.enable_tasks == true)
        assertTrue(f.enable_automations == true)
        assertTrue(f.enable_automation_webhooks == true)
        assertTrue(f.enable_calendar == true)
        assertTrue(f.enable_teams == true)
        assertTrue(f.enable_apps == true)
        assertTrue(f.enable_comments == true)
        assertTrue(f.enable_notifications == true)
        assertTrue(f.enable_context_compaction == true)
        assertTrue(f.enable_tool_permissions == true)
        assertTrue(f.enable_tool_permissions_auto == true)
        assertTrue(f.enable_video_generation == true)
        assertTrue(f.enable_user_status == true)
        assertTrue(f.enable_encrypted_channels == true)
        assertTrue(f.enable_password_change_form == true)
        assertTrue(f.enable_message_rating == true)
        assertTrue(f.enable_user_webhooks == true)
        assertTrue(f.enable_community_sharing == false)
        assertTrue(f.enable_google_drive_integration == false)
        assertTrue(f.enable_onedrive_integration == false)
        assertTrue(f.tether == true)
        assertTrue(f.auth_sessions == true)
        assertTrue(f.offline_mode == false)
        assertTrue(f.enable_easter_eggs == true)
        assertTrue(f.enable_public_active_users_count == false)
        assertEquals(30, f.websocket_heartbeat_interval)
        assertEquals(20, f.folder_max_file_count)
        assertTrue(f.slim == false)
        assertTrue(f.enable_web_search_confirmation == true)
        assertEquals("Confirm web search?", f.web_search_confirmation_content)
        // Unknown future keys ride through without crashing anything.
        assertTrue(f.enable_notes == true)
    }

    // Pre-0.14 payload: NONE of the new gates present → all null, no crash.
    // The resolved machines gate falls back to the legacy flag.
    @Test
    fun config_pre014FeatureGateSetAbsentDecodesNull() {
        val config = json.decodeFromString<AppConfig>(
            """
            {
              "status": true,
              "features": {
                "auth": true,
                "enable_websocket": true,
                "enable_tool_servers": true,
                "enable_web_search": true
              }
            }
            """.trimIndent(),
        )
        val f = config.features!!
        assertTrue(f.enable_tool_servers == true)
        assertEquals(null, f.enable_machines)
        assertTrue(f.machinesEnabled == true) // fallback to the legacy flag
        assertEquals(null, f.enable_subagents)
        assertEquals(null, f.enable_tasks)
        assertEquals(null, f.enable_calendar)
        assertEquals(null, f.enable_teams)
        assertEquals(null, f.websocket_heartbeat_interval)
    }

    // GET /api/config oauth — main.py:2485-2492: `providers` is a FLAT
    // {providerKey: displayName} map (OAUTH_PROVIDERS items' .get('name',
    // name)); EMPTY when oauth.enable is false — the web hides the login
    // buttons and the auto-redirect on an empty map (auth/+page.svelte:235,
    // :467). Object-shaped values and blank names are schema velocity: the
    // decode tolerates both (label falls back to the key).
    @Test
    fun config_oauthProviders() {
        val enabled = json.decodeFromString<AppConfig>(
            """{"oauth": {"providers": {"google": "Google", "github": "GitHub"}, "auto_redirect": false}}""",
        )
        assertEquals(mapOf("google" to "Google", "github" to "GitHub"), enabled.oauth!!.providerLabels)
        assertEquals(false, enabled.oauth!!.autoRedirect)

        // oauth.enable false → the server sends an empty map.
        val disabled = json.decodeFromString<AppConfig>(
            """{"oauth": {"providers": {}, "auto_redirect": null}}""",
        )
        assertTrue(disabled.oauth!!.providerLabels.isEmpty())
        assertEquals(false, disabled.oauth!!.autoRedirect)

        // Tolerated shapes: object-with-name, blank name (falls back to key),
        // and a missing oauth block entirely (pre-existing servers).
        val shaped = json.decodeFromString<AppConfig>(
            """{"oauth": {"providers": {"oidc": {"name": "Corporate SSO"}, "feishu": ""}}}""",
        )
        assertEquals(mapOf("oidc" to "Corporate SSO", "feishu" to "feishu"), shaped.oauth!!.providerLabels)
        val noOauth = json.decodeFromString<AppConfig>("""{"status": true}""")
        assertEquals(null, noOauth.oauth)
    }

    // POST /api/v1/auths/mfa/challenge → MfaChallengeResponse
    // (models/auths.py:123-126; route mfa.py:107-127).
    @Test
    fun mfaChallengeResponse_decodes() {
        val challenge = json.decodeFromString<MfaChallengeData>(
            """{"next_step": "verify", "challenge_token": "abc123", "expires_in": 300, "extra": 1}""",
        )
        assertEquals("verify", challenge.next_step)
        assertEquals("abc123", challenge.challenge_token)
        assertEquals(300, challenge.expires_in)
    }

    // GET /api/config default_prompt_suggestions — 0.13 servers send
    // title/content as per-language ARRAYS; older servers send plain strings.
    // BOTH must decode: a decode crash on the array form threw away ALL of
    // /api/config, blanking every feature gate (user report 2026-11-06).
    @Test
    fun config_promptSuggestions_arrayAndStringForms() {
        val config = json.decodeFromString<AppConfig>(
            """
            {
              "status": true,
              "features": {"enable_web_search": true, "enable_image_generation": true},
              "default_prompt_suggestions": [
                {"title": ["Sentiment Analysis", "Sentimentanalyse"], "content": ["Analyze the sentiment of: ", "Analysiere: "]},
                {"title": "Translate to Chinese", "content": "Translate to Chinese: "}
              ]
            }
            """.trimIndent(),
        )
        val suggestions = config.default_prompt_suggestions.orEmpty()
        assertEquals(2, suggestions.size)
        assertEquals("Sentiment Analysis", suggestions[0].titleText)
        assertEquals("Analyze the sentiment of: ", suggestions[0].contentText)
        assertEquals("Translate to Chinese", suggestions[1].titleText)
        assertEquals("Translate to Chinese: ", suggestions[1].contentText)
        // the gates decode alongside the array-form suggestions
        assertTrue(config.features!!.enable_web_search == true)
        assertTrue(config.features!!.enable_image_generation == true)
    }

    // POST /api/v1/auths/signin — models/auths.py:96-133
    @Test
    fun signin_successResponse() {
        val data = json.decodeFromString<SignInData>(
            """
            {
              "token": "eyJhbGciOi…",
              "token_type": "bearer",
              "id": "user-1", "name": "You", "email": "you@example.com",
              "role": "user", "profile_image_url": "/api/v1/files/user-1/profile.png",
              "permissions": {}, "expires_at": 1234567890
            }
            """.trimIndent(),
        )
        assertTrue(data.isTokenSignIn)
        assertEquals("You", data.name)
        assertEquals("bearer", data.token_type)
    }

    @Test
    fun signin_mfaChallengeResponse() {
        val data = json.decodeFromString<SignInData>(
            """{"next_step": "verify", "challenge_token": "c-1", "expires_in": 300}""",
        )
        assertTrue(data.isMfaChallenge)
        assertTrue(!data.isTokenSignIn)
    }

    @Test
    fun signin_pendingUserResponse() {
        val data = json.decodeFromString<SignInData>("""{"next_step": "pending"}""")
        assertTrue(data.isPendingUser)
        assertTrue(!data.isMfaChallenge)
    }

    // GET /api/v1/models/list — routers/models.py:227-239, models/models.py:237-240
    @Test
    fun modelsList_decodes() {
        val page = json.decodeFromString<ModelsPage>(
            """
            {
              "items": [
                {"id": "gpt-4o", "name": "GPT-4o", "info": {"meta": {"hidden": false}}},
                {"id": "llama-3.1:70b", "name": "Llama 3.1 70B", "created_at": "01-01-2025"},
                {"id": "gpt-4o", "name": "GPT-4o (dupe entry)"}
              ],
              "total": 2,
              "page": 1, "page_items_count": 30
            }
            """.trimIndent(),
        )
        assertEquals(3, page.items.size)
        assertEquals(2, page.total)
        // The client-visible models list de-duplicates on id (OwuiApi.models()).
        assertEquals(2, page.copy(items = page.items.distinctBy { it.id }).items.size)
    }

    // The admin hide-from-picker flag (models.py:327-329 persists meta.hidden;
    // web Selector.svelte:308,757 filters `info.meta.hidden ?? false`).
    @Test
    fun models_hiddenFlagReadsBothMetaShapes() {
        val page = json.decodeFromString<ModelsPage>(
            """
            {
              "items": [
                {"id": "a", "name": "A", "info": {"meta": {"hidden": true}}},
                {"id": "b", "name": "B", "meta": {"hidden": true}},
                {"id": "c", "name": "C", "info": {"meta": {"hidden": false}}},
                {"id": "d", "name": "D"}
              ],
              "total": 4
            }
            """.trimIndent(),
        )
        assertEquals(listOf(true, true, false, false), page.items.map { it.hidden })
        val visible = page.items.filter { !it.hidden }
        assertEquals(listOf("c", "d"), visible.map { it.id })
    }

    @Test
    fun storedMessageDecodesFollowUpsAndContextSummary() {
        // middleware.py:3646 writes followUps onto the stored message;
        // context_compaction.py upserts contextSummary (2026-11-06 fix: the DTO
        // dropped followUps, so old chats lost their follow-up chips).
        val msg = kotlinx.serialization.json.Json.decodeFromString(
            dev.beacon.core.api.dto.StoredMessage.serializer(),
            """{"id":"m1","role":"assistant","content":"hi","done":true,
                "followUps":["Summarize this","Translate to Chinese"],
                "contextSummary":"Earlier: UI audit"}""".trimIndent(),
        )
        assertEquals(listOf("Summarize this", "Translate to Chinese"), msg.followUps)
        assertEquals("Earlier: UI audit", msg.contextSummary)
    }

    // GET /api/v1/chats/search?q= — chats.py:900; rows are ChatTitleIdResponse,
    // the same shape as GET /api/v1/chats/ list rows (chats.py:351-359).
    @Test
    fun chatsSearchRows_decodeLikeListRows() {
        val rows = json.decodeFromString(
            kotlinx.serialization.builtins.ListSerializer(dev.beacon.core.api.dto.ChatsListRow.serializer()),
            """
            [
              {"id": "f18050dd", "title": "Foldable UI audit", "updated_at": 1762531200, "created_at": 1762500000, "unknown_future_key": {"nested": true}},
              {"id": "aabbccdd", "title": "SSE torture", "updated_at": 1762400000}
            ]
            """.trimIndent(),
        )
        assertEquals(2, rows.size)
        assertEquals("Foldable UI audit", rows[0].title)
        assertEquals(1762531200L, rows[0].updated_at)
        assertEquals("aabbccdd", rows[1].id)
        assertEquals(null, rows[1].snippet)
    }
}
