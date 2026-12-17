package dev.beacon.ui

import androidx.compose.runtime.Composable
import dev.beacon.core.api.AppRow
import dev.beacon.core.api.ChannelMessageRow
import dev.beacon.feature.surfaces.AppsScreen
import dev.beacon.feature.surfaces.AppsUi
import dev.beacon.feature.surfaces.ChannelMessageRowView
import dev.beacon.ui.theme.BeaconTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * B10 external-apps goldens (gap-analysis §B10). State-driven like the other
 * surface tests — AppsScreen renders from AppsUi alone (no VM calls). The
 * channel row golden covers the B10 interactions payload: an app message
 * (app_id set) with an embed card and an action chip — the shape the server
 * answers on GET /channels/{id}/messages (MessageUserResponse, routers/
 * channels.py:988; data.app.{embeds,actions}, models/apps.py:164-192).
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class AppsScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    private val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }

    private fun data(obj: String) = json.parseToJsonElement(obj) as kotlinx.serialization.json.JsonObject

    private val weatherApp = AppRow(
        id = "a1",
        slug = "weather-bot",
        name = "Weather Bot",
        is_active = true,
        configured = true,
        data = data(
            """{"url":"https://apps.example.com/weather","manifest":{"id":"wb","name":"Weather Bot","description":"Live weather lookups from any city","public_key":"MCow","requested_scopes":["channels:messages:read","channels:messages:write"]},"granted_scopes":["channels:messages:read","channels:messages:write"],"settings":{}}""",
        ),
        created_at = 1765843200000000000,
        updated_at = 1765843260000000000,
        connection_status = "connected",
    )

    private val idleApp = AppRow(
        id = "a2",
        slug = "notes-sync",
        name = "Notes Sync",
        is_active = false,
        configured = false,
        data = null,
        created_at = 1765843200000000000,
        updated_at = 1765843200000000000,
        connection_status = "disconnected",
    )

    @Test
    fun apps_list_light() {
        // A connected active app (description + scopes) and an idle one.
        render {
            AppsScreen(
                ui = AppsUi(loading = false, items = listOf(weatherApp, idleApp)),
                onBack = {},
            )
        }
        capture("Apps/apps_list_light")
    }

    @Test
    fun apps_empty_light() {
        render {
            AppsScreen(ui = AppsUi(loading = false, items = emptyList()), onBack = {})
        }
        capture("Apps/apps_empty_light")
    }

    @Test
    fun apps_loading_light() {
        render {
            AppsScreen(ui = AppsUi(loading = true, items = emptyList()), onBack = {})
        }
        capture("Apps/apps_loading_light")
    }

    @Test
    fun channel_app_message_light() {
        // An app channel message: "App" marker, embed card (author/title/
        // description/fields/footer) and an action chip — the interactive
        // reply payload (models/apps.py:124-156; Message.svelte:708).
        val appMessage = ChannelMessageRow(
            id = "m1",
            content = "Here is the current forecast:",
            app_id = "a1",
            data = data(
                """{"app":{"embeds":[{"title":"Berlin","description":"Sunny, light wind","author":{"name":"Weather Bot"},"fields":[{"name":"High","value":"21°C","inline":true},{"name":"Wind","value":"8 km/h","inline":true}],"footer":{"text":"Updated 5 minutes ago"}}],"actions":[{"action_id":"refresh","label":"Refresh now","context":{}}]}}""",
            ),
            created_at = 1765843400000000000,
        )
        render {
            ChannelMessageRowView(message = appMessage, onAction = {})
        }
        capture("Apps/channel_app_message_light")
    }

    private fun render(content: @Composable () -> Unit) {
        composeRule.setContent { BeaconTheme { content() } }
    }

    private fun capture(name: String) {
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}