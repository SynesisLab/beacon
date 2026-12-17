package dev.beacon.core.api

import dev.beacon.core.network.await
import dev.beacon.core.network.decodeJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

// ── B4 automations surface — wire proof in docs/protocol-notes.md §Automations
// (verified against the open-webui clone 2026-12-17) ──────────────────────────
// Mount: /api/v1/automations (main.py:836). Per-request gate automations.enable
// (routers/automations.py:62-68, config default TRUE — config.py:2165) plus
// non-admin users need the features.automations permission (:69-75).
// Client flags: features.enable_automations (main.py:2539) and
// features.enable_automation_webhooks — SINGULAR "automation" (main.py:2540).
// GET /list → a BARE dict {items, total} (routers/automations.py:312) — no
// has_more; page is 1-based with a FIXED PAGE_ITEM_COUNT=30 (:54, :263-265),
// so "more" = page*30 < total. Params: query/status/folder_id/page/view (:254-258).
// Items are AutomationResponse (models/automations.py:220-226): AutomationModel
// (:180-196) + last_run/next_runs/user/write_access/access_grants; the webhook
// token is NULLED for non-owners (:166-169, routers :306).
// TIMESTAMP TRAP: created/updated/last_run_at/next_run_at/expires_at are epoch
// NANOSECONDS — int(time.time_ns()) at insert/update/run (models/automations.py:
// 246, :387, :440). Do NOT apply the seconds rules used for chats/tasks; the
// magnitude-normalizing epochToMillis covers ns.
// data JSON (models/automations.py:101-148): triggers[] of
// {type:'schedule', rrule} | {type:'webhook', token?, allow_get?} (≤ ONE webhook,
// routers :86-93) + action of {type:'prompt', prompt*, model_id*, machine?,
// target?} | {type:'code', code*, model_id*, machine?, target?} (:115-143).
// POST /create — AutomationForm{name*, data*, folder_id?, meta?, is_active?
// (default TRUE!), expires_at?} (models/automations.py:211-217); the webhook
// token is server-generated (:248) — clients never send it.
// POST /{id}/update — FULL REPLACE, not a patch (routers/automations.py:401;
// models/automations.py:356-389): name/folder_id/data/meta are assigned
// directly, so omitting meta CLEARS it; is_active is applied iff not None and
// the form default is True, so omitting it RE-ENABLES a paused automation —
// always send is_active explicitly. Webhook tokens and target refs are
// preserved server-side (:370-377).
// POST /{id}/toggle — no body param; flips is_active → AutomationResponse
// (routers/automations.py:471-492).
// POST /{id}/run — optional {variables} (routers/automations.py:498-536);
// fire-and-forget, last_run_at stamped before dispatch.
// DELETE /{id}/delete → a BARE boolean (routers/automations.py:627-648).

/** models/users.py:361-368 — the owner reference on list rows. */
@Serializable
data class AutomationUserRow(
    val id: String,
    val name: String? = null,
    val role: String? = null,
    val email: String? = null,
)

/** models/automations.py:101-112 — one trigger; type 'schedule' or 'webhook'. */
@Serializable
data class AutomationTrigger(
    val type: String = "",
    val rrule: String? = null,
    val token: String? = null,
    val allow_get: Boolean? = null,
)

/** models/automations.py:66-68 — machine binding for code actions. */
@Serializable
data class AutomationMachineRef(
    val server_id: String = "",
    val cwd: String? = null,
)

/** models/automations.py:71-80 — where a run posts (chat or channel). */
@Serializable
data class AutomationTargetRef(
    val type: String = "chat",
    val channel_id: String? = null,
    val new_chat: Boolean? = null,
    val chat_id: String? = null,
    val new_thread: Boolean? = null,
    val thread_id: String? = null,
    val reply_in_thread: Boolean? = null,
)

/**
 * models/automations.py:115-143 — discriminated on `type` ('prompt' | 'code').
 * prompt uses `prompt`, code uses `code`; `machine`/`target` are echoed back on
 * updates so the full-replace update does not drop them.
 */
@Serializable
data class AutomationAction(
    val type: String = "prompt",
    val prompt: String? = null,
    val code: String? = null,
    val model_id: String? = null,
    val machine: AutomationMachineRef? = null,
    val target: AutomationTargetRef? = null,
)

/** models/automations.py:146-148 — the automation payload. */
@Serializable
data class AutomationData(
    val triggers: List<AutomationTrigger> = emptyList(),
    val action: AutomationAction? = null,
)

/** models/automations.py:199-208 — one execution record. */
@Serializable
data class AutomationRunRow(
    val id: String,
    val automation_id: String = "",
    val chat_id: String? = null,
    val status: String = "",
    val error: String? = null,
    val output: String? = null,
    val created_at: Long? = null,
)

/**
 * AutomationModel (models/automations.py:180-196) + AutomationResponse extras
 * (:220-226). `meta`/`state` stay JsonElement (arbitrary JSON — schema
 * velocity); timestamps are epoch NANOSECONDS and are NOT rescaled here.
 */
@Serializable
data class AutomationRow(
    val id: String,
    val user_id: String = "",
    val folder_id: String? = null,
    val name: String = "",
    val data: AutomationData? = null,
    val meta: JsonElement? = null,
    val is_active: Boolean = true,
    val last_run_at: Long? = null,
    val next_run_at: Long? = null,
    val expires_at: Long? = null,
    val state: JsonElement? = null,
    val created_at: Long? = null,
    val updated_at: Long? = null,
    val last_run: AutomationRunRow? = null,
    val next_runs: List<Long>? = null,
    val user: AutomationUserRow? = null,
    val write_access: Boolean? = null,
)

/** routers/automations.py:312 — the bare {items, total} list body. */
@Serializable
data class AutomationListPage(
    val items: List<AutomationRow> = emptyList(),
    val total: Int = 0,
)

@Singleton
class AutomationsApis @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val source: InstanceSource,
) {
    private fun requireInstance(): String =
        source.instanceUrl() ?: throw OwuiApiException(0, null, "No connected instance")

    private fun url(path: String) = joinUrl(requireInstance(), path)

    private fun get(path: String) = Request.Builder().url(url(path)).get().build()

    /**
     * GET /api/v1/automations/list?page=N — bare {items,total}; fixed 30/page
     * server-side (routers/automations.py:54). There is NO has_more — callers
     * derive it from page*30 < total.
     */
    suspend fun list(page: Int = 1): AutomationListPage = withContext(Dispatchers.IO) {
        client.newCall(get("/api/v1/automations/list?page=$page")).await()
            .decodeJson(AutomationListPage.serializer(), json)
    }

    /** POST /create — AutomationForm (models/automations.py:211-217). */
    suspend fun create(form: JsonObject): AutomationRow =
        postFor("/api/v1/automations/create", form)

    /**
     * POST /{id}/update — FULL REPLACE (models/automations.py:356-389): the
     * body must carry the COMPLETE AutomationForm — an omitted meta is cleared
     * and an omitted is_active re-enables (form default true).
     */
    suspend fun update(automationId: String, form: JsonObject): AutomationRow =
        postFor("/api/v1/automations/$automationId/update", form)

    /** POST /{id}/toggle — empty body; flips is_active (routers :471-492). */
    suspend fun toggle(automationId: String): AutomationRow = withContext(Dispatchers.IO) {
        client.newCall(
            Request.Builder().url(url("/api/v1/automations/$automationId/toggle"))
                .post("{}".toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull()))
                .build(),
        ).await().decodeJson(AutomationRow.serializer(), json)
    }

    /**
     * POST /{id}/run — optional body (routers/automations.py:498-536); an empty
     * JSON object parses as AutomationRunForm() (variables = None).
     */
    suspend fun run(automationId: String): AutomationRow =
        postFor("/api/v1/automations/$automationId/run", buildJsonObject { })

    /**
     * DELETE /{id}/delete — the route returns the BARE boolean result of the
     * delete (routers/automations.py:646-648) with status 200, so a 200 body
     * of "false" means nothing was removed: decode it, don't trust the status.
     */
    suspend fun delete(automationId: String): Boolean = withContext(Dispatchers.IO) {
        client.newCall(
            Request.Builder().url(url("/api/v1/automations/$automationId/delete")).delete().build(),
        ).await().use { response ->
            if (!response.isSuccessful) return@use false
            runCatching {
                json.parseToJsonElement(response.body?.string().orEmpty()).jsonPrimitive.boolean
            }.getOrDefault(false)
        }
    }

    private suspend fun postFor(path: String, body: JsonObject): AutomationRow =
        withContext(Dispatchers.IO) {
            client.newCall(
                Request.Builder().url(url(path))
                    .post(body.encode().toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull()))
                    .build(),
            ).await().decodeJson(AutomationRow.serializer(), json)
        }

    private fun JsonObject.encode(): String = json.encodeToString(JsonObject.serializer(), this)
}
