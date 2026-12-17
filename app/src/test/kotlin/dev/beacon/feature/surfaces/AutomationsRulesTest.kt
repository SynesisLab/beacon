package dev.beacon.feature.surfaces

import dev.beacon.core.api.AutomationAction
import dev.beacon.core.api.AutomationData
import dev.beacon.core.api.AutomationMachineRef
import dev.beacon.core.api.AutomationTargetRef
import dev.beacon.core.api.AutomationTrigger
import dev.beacon.core.api.dto.OwuiModel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B4 automations rules (table-driven, docs/protocol-notes.md §Automations):
 * trigger summaries from the data vocabulary (models/automations.py:101-148),
 * action chips, the model picker label, and the FULL-REPLACE update body
 * builder (models/automations.py:211-217, :356-389).
 */
class AutomationsRulesTest {

    private val json = Json { ignoreUnknownKeys = true }

    // ── automationTriggerSummary ────────────────────────────────────────────

    @Test
    fun `trigger summary maps the wire vocabulary to a single line`() {
        // Empty triggers = manual-only (models/automations.py:146-148).
        assertEquals("Manual only", automationTriggerSummary(null))
        assertEquals("Manual only", automationTriggerSummary(AutomationData(triggers = emptyList())))
        assertEquals(
            "Schedule · FREQ=WEEKLY;BYDAY=MO",
            automationTriggerSummary(
                AutomationData(triggers = listOf(AutomationTrigger(type = "schedule", rrule = "FREQ=WEEKLY;BYDAY=MO"))),
            ),
        )
        assertEquals(
            "Webhook trigger",
            automationTriggerSummary(
                AutomationData(triggers = listOf(AutomationTrigger(type = "webhook", token = "t", allow_get = false))),
            ),
        )
        // A blank-rrule schedule row is not a schedule — fall through.
        assertEquals(
            "Manual only",
            automationTriggerSummary(
                AutomationData(triggers = listOf(AutomationTrigger(type = "schedule", rrule = "  "))),
            ),
        )
        assertEquals(
            "Webhook trigger",
            automationTriggerSummary(
                AutomationData(
                    triggers = listOf(
                        AutomationTrigger(type = "schedule", rrule = null),
                        AutomationTrigger(type = "webhook"),
                    ),
                ),
            ),
        )
        // Unknown trigger ids never crash — they read as manual-only.
        assertEquals(
            "Manual only",
            automationTriggerSummary(
                AutomationData(triggers = listOf(AutomationTrigger(type = "cron-expr", rrule = "x"))),
            ),
        )
        // Schedule wins when both are present (the schedule is the calendar-visible one).
        assertEquals(
            "Schedule · FREQ=DAILY",
            automationTriggerSummary(
                AutomationData(
                    triggers = listOf(
                        AutomationTrigger(type = "schedule", rrule = "FREQ=DAILY"),
                        AutomationTrigger(type = "webhook"),
                    ),
                ),
            ),
        )
    }

    // ── automationActionLabel ───────────────────────────────────────────────

    @Test
    fun `action label humanizes the type vocabulary and tolerates unknowns`() {
        assertEquals("Prompt", automationActionLabel(AutomationData(action = AutomationAction(type = "prompt"))))
        assertEquals("Code", automationActionLabel(AutomationData(action = AutomationAction(type = "code"))))
        assertEquals("Weekly Digest", automationActionLabel(AutomationData(action = AutomationAction(type = "weekly-digest"))))
        assertEquals("—", automationActionLabel(null))
        assertEquals("—", automationActionLabel(AutomationData(action = null)))
        assertEquals("—", automationActionLabel(AutomationData(action = AutomationAction(type = " "))))
    }

    // ── modelLabel ──────────────────────────────────────────────────────────

    @Test
    fun `model label prefers the model name and falls back to the raw id`() {
        val models = listOf(
            OwuiModel(id = "gpt-4o", name = "GPT-4o"),
            OwuiModel(id = "blank-name", name = "  "),
        )
        assertEquals("GPT-4o", modelLabel(models, "gpt-4o"))
        // Unknown id (e.g. a model removed server-side) shows the raw id.
        assertEquals("llama-7", modelLabel(models, "llama-7"))
        // A blank name falls back to the id.
        assertEquals("blank-name", modelLabel(models, "blank-name"))
        assertEquals("—", modelLabel(models, null))
        assertEquals("—", modelLabel(models, ""))
        // An empty picker still falls back to the raw id (the rule is about the
        // id, not the list — a model removed server-side shows its id).
        assertEquals("anything", modelLabel(emptyList(), "anything"))
    }

    // ── buildAutomationForm ─────────────────────────────────────────────────

    @Test
    fun `create form carries only the edited fields with explicit is_active`() {
        val body = buildAutomationForm(
            name = "Daily digest",
            folderId = null,
            existing = null,
            rrule = "FREQ=DAILY;BYHOUR=7",
            webhook = false,
            prompt = "Summarize my inbox",
            modelId = "gpt-4o",
            meta = null,
            isActive = true,
            expiresAt = null,
        )
        assertEquals("Daily digest", body.str("name"))
        val triggers = body.obj("data").arr("triggers")
        assertEquals(1, triggers.size)
        assertEquals("schedule", triggers[0].obj().str("type"))
        assertEquals("FREQ=DAILY;BYHOUR=7", triggers[0].obj().str("rrule"))
        val action = body.obj("data").obj("action")
        assertEquals("prompt", action.str("type"))
        assertEquals("Summarize my inbox", action.str("prompt"))
        assertEquals("gpt-4o", action.str("model_id"))
        // is_active is ALWAYS explicit (models/automations.py:216 — the form
        // default is true, so omission would be indistinguishable from intent).
        assertTrue(body.primitive("is_active").boolean)
        // Nothing else rides the body — folder_id/meta/expires_at were absent.
        assertFalse(body.containsKey("folder_id"))
        assertFalse(body.containsKey("meta"))
        assertFalse(body.containsKey("expires_at"))
    }

    @Test
    fun `update form echoes everything the editor does not own (FULL REPLACE)`() {
        val existing = AutomationData(
            triggers = listOf(
                AutomationTrigger(type = "schedule", rrule = "FREQ=WEEKLY"),
                AutomationTrigger(type = "webhook", token = "tok-keep", allow_get = true),
            ),
            action = AutomationAction(
                type = "prompt",
                prompt = "old",
                model_id = "old-model",
                machine = AutomationMachineRef(server_id = "m-1", cwd = "/srv"),
                target = AutomationTargetRef(type = "chat", new_chat = false, chat_id = "c-9", new_thread = true),
            ),
        )
        val meta = json.parseToJsonElement("""{"owner_note":"keep"}""")
        val body = buildAutomationForm(
            name = "Renamed",
            folderId = "f-1",
            existing = existing,
            rrule = "FREQ=DAILY",
            webhook = true,
            prompt = "new prompt",
            modelId = "new-model",
            meta = meta,
            isActive = false,
            expiresAt = 1768000000000000000,
        )
        assertEquals("Renamed", body.str("name"))
        // Untouched fields echo back — an omitted meta would be CLEARED and an
        // omitted is_active would RE-ENABLE (models/automations.py:383-386).
        assertEquals("f-1", body.str("folder_id"))
        assertFalse(body.primitive("is_active").boolean)
        assertEquals(meta, body.obj("meta"))
        assertEquals(1768000000000000000L, body.primitive("expires_at").long)
        // The schedule trigger takes the new rrule.
        val triggers = body.obj("data").arr("triggers")
        assertEquals(2, triggers.size)
        assertEquals("FREQ=DAILY", triggers[0].obj().str("rrule"))
        // The webhook trigger keeps its server-owned token + allow_get.
        assertEquals("webhook", triggers[1].obj().str("type"))
        assertEquals("tok-keep", triggers[1].obj().str("token"))
        assertTrue(triggers[1].obj().primitive("allow_get").boolean)
        // machine/target echo so the full replace does not drop them.
        val action = body.obj("data").obj("action")
        assertEquals("new-model", action.str("model_id"))
        assertEquals("new prompt", action.str("prompt"))
        assertEquals("m-1", action.obj("machine").str("server_id"))
        assertEquals("/srv", action.obj("machine").str("cwd"))
        assertEquals("c-9", action.obj("target").str("chat_id"))
        assertFalse(action.obj("target").primitive("new_chat").boolean)
    }

    @Test
    fun `code actions keep their type and route edits into the code field`() {
        val existing = AutomationData(
            action = AutomationAction(type = "code", code = "print(1)", model_id = "m-1"),
        )
        val body = buildAutomationForm(
            name = "n",
            folderId = null,
            existing = existing,
            rrule = "",
            webhook = false,
            prompt = "print(2)",
            modelId = "m-1",
            meta = null,
            isActive = true,
            expiresAt = null,
        )
        val action = body.obj("data").obj("action")
        assertEquals("code", action.str("type"))
        assertEquals("print(2)", action.str("code"))
        assertFalse(action.containsKey("prompt"))
        // No triggers: the empty array rides along (manual-only automation).
        assertEquals(0, body.obj("data").arr("triggers").size)
    }

    @Test
    fun `a blank rrule with webhook off produces an empty trigger list`() {
        val body = buildAutomationForm(
            name = "Manual",
            folderId = null,
            existing = AutomationData(
                triggers = listOf(AutomationTrigger(type = "schedule", rrule = "FREQ=DAILY")),
            ),
            rrule = "",
            webhook = false,
            prompt = "p",
            modelId = "m",
            meta = null,
            isActive = true,
            expiresAt = null,
        )
        assertEquals(0, body.obj("data").arr("triggers").size)
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private fun JsonObject.str(key: String): String = this[key]!!.jsonPrimitive.content

    private fun JsonObject.obj(key: String): JsonObject = this[key]!!.jsonObject

    private fun JsonObject.arr(key: String) = this[key]!!.jsonArray

    private fun JsonObject.primitive(key: String) = this[key]!!.jsonPrimitive

    private fun kotlinx.serialization.json.JsonElement.obj() = jsonObject
}
