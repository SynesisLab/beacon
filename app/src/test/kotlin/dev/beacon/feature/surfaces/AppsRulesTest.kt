package dev.beacon.feature.surfaces

import dev.beacon.core.api.AppActionRow
import dev.beacon.core.api.AppRow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B10 external-apps pure rules (docs/protocol-notes.md §Apps). The rules read
 * the raw `data` blob (url/manifest/granted_scopes — models/apps.py:52-58)
 * and the channel-message `data.app` payload (embeds/actions —
 * models/apps.py:124-156). Every reader tolerates schema velocity: missing
 * blobs, non-object segments and malformed rows yield empty results, never
 * crashes (the web's getAppMessageText renders whatever is present,
 * src/lib/utils/apps.ts).
 */
class AppsRulesTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun data(obj: String): JsonObject = json.parseToJsonElement(obj) as JsonObject

    private fun appRow(data: JsonObject? = null) = AppRow(
        id = "a1",
        slug = "weather-bot",
        name = "Weather Bot",
        is_active = true,
        configured = true,
        data = data,
        connection_status = "connected",
    )

    @Test
    fun `connection labels cover the server's three literals`() {
        assertEquals("Connected", appConnectionLabel("connected"))
        assertEquals("Connecting", appConnectionLabel("connecting"))
        assertEquals("Disconnected", appConnectionLabel("disconnected"))
    }

    @Test
    fun `connection labels tolerate unknown statuses`() {
        // Schema velocity: an unknown literal renders capitalized, blank
        // renders "Unknown" — never an empty chip.
        assertEquals("Reconnecting", appConnectionLabel("reconnecting"))
        assertEquals("Unknown", appConnectionLabel(""))
    }

    @Test
    fun `status line combines connection, active and configured markers`() {
        assertEquals("Connected · active", appStatusLine(appRow()))
        assertEquals(
            "Disconnected · not configured",
            appStatusLine(appRow().copy(is_active = false, configured = false, connection_status = "disconnected")),
        )
        assertEquals(
            "Connected · active · not configured",
            appStatusLine(appRow().copy(configured = false)),
        )
    }

    @Test
    fun `data blob readers extract manifest fields`() {
        val row = appRow(
            data(
                """{"url":"https://apps.example.com/weather","manifest":{"id":"wb","name":"Weather Bot","description":"Live weather lookups","public_key":"MCow","requested_scopes":["channels:messages:read"]},"granted_scopes":["channels:messages:read","channels:messages:write"],"settings":{}}""",
            ),
        )
        assertEquals("Live weather lookups", appDescription(row))
        assertEquals(
            listOf("channels:messages:read", "channels:messages:write"),
            appScopes(row),
        )
        // appDataString walks one path deep.
        assertEquals("wb", appDataString(row, "manifest", "id"))
    }

    @Test
    fun `data blob readers tolerate missing and malformed blobs`() {
        val noData = appRow()
        assertEquals("", appDescription(noData))
        assertEquals(emptyList<String>(), appScopes(noData))
        assertEquals("", appDataString(noData, "manifest", "description"))

        // Non-object manifest and a string where an array is expected.
        val junk = appRow(data("""{"manifest":"not-an-object","granted_scopes":"nope"}"""))
        assertEquals("", appDescription(junk))
        assertEquals(emptyList<String>(), appScopes(junk))

        // Nulls inside the array are skipped.
        val nullScope = appRow(data("""{"granted_scopes":["channels:messages:read",null,42]}"""))
        assertEquals(listOf("channels:messages:read"), appScopes(nullScope))
    }

    @Test
    fun `app message detection keys off app_id`() {
        assertTrue(isAppMessage("a1"))
        assertFalse(isAppMessage(null))
        assertFalse(isAppMessage(""))
        assertFalse(isAppMessage("  "))
    }

    @Test
    fun `message payload readers extract embeds and actions`() {
        val data = data(
            """{"app":{"embeds":[{"title":"Forecast","description":"Sunny all week","fields":[{"name":"High","value":"21°C","inline":true}],"footer":{"text":"Updated 5m ago"}}],"actions":[{"action_id":"refresh","label":"Refresh","context":{}}]}}""",
        )
        val embeds = messageAppEmbeds(data)
        assertEquals(1, embeds.size)
        assertEquals("Forecast", embeds[0].title)
        assertEquals("Sunny all week", embeds[0].description)
        assertEquals("High", embeds[0].fields[0].name)
        assertEquals("21°C", embeds[0].fields[0].value)
        assertTrue(embeds[0].fields[0].inline)
        assertEquals("Updated 5m ago", embeds[0].footer?.text)

        val actions = messageAppActions(data)
        assertEquals(1, actions.size)
        assertEquals("refresh", actions[0].action_id)
        assertEquals("Refresh", actions[0].label)
    }

    @Test
    fun `message payload readers tolerate plain user messages and junk`() {
        // A plain user message has no data (or data without an `app` key).
        assertEquals(emptyList<AppActionRow>(), messageAppActions(null))
        assertEquals(emptyList<AppActionRow>(), messageAppActions(data("""{"foo":"bar"}""")))
        assertEquals(
            emptyList<dev.beacon.core.api.AppEmbedRow>(),
            messageAppEmbeds(data("""{"app":{"embeds":"nope"}}""")),
        )

        // Malformed rows are skipped, good rows survive.
        val mixed = data(
            """{"app":{"actions":[{"label":"Ok"},{"action_id":"x","label":"X"},{"label":"No target","url":null}]}}""",
        )
        val actions = messageAppActions(mixed)
        assertEquals(3, actions.size)
        // The xor contract (models/apps.py:154-156): exactly one target.
        assertEquals(null, actions[0].action_id)
        assertEquals("x", actions[1].action_id)
        assertEquals(null, actions[1].url)
    }
}