package dev.beacon.ui

import androidx.compose.runtime.Composable
import dev.beacon.core.api.NotificationActorRow
import dev.beacon.core.api.NotificationRow
import dev.beacon.core.api.NotificationsApis
import dev.beacon.feature.surfaces.NotificationsActions
import dev.beacon.feature.surfaces.NotificationsScreen
import dev.beacon.feature.surfaces.NotificationsUi
import dev.beacon.feature.surfaces.NotificationsViewModel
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
 * B9 notifications goldens (gap-analysis §B9). State-driven like the other
 * surface tests — the VM is constructed against an unreachable source because
 * rendering alone makes no calls. Timestamps sit ~a year in the past so the
 * relative-time rule falls through to its LOCALIZED-DATE branch — stable
 * goldens regardless of the wall clock. Unread rows carry is_new (the
 * POST /open flag only) and render the dot + bold label.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class NotificationsScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    private val mention = NotificationRow(
        id = "n1",
        event_type = "chat.mentioned",
        event_key = "chat:t1:m42:u2",
        actor_type = "user",
        actor_id = "u2",
        actor = NotificationActorRow(id = "u2", name = "Bob"),
        resource_type = "chat",
        resource_id = "t1",
        object_type = "chat_message",
        object_id = "t1-m42",
        data = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"model_name": "llama-70b", "message_id": "m42"}"""
        ) as kotlinx.serialization.json.JsonObject,
        title = "Research notes",
        preview = "hey @Bob can you check this?",
        created_at = "1765843200123456789", // stringified ns
        updated_at = "1765843200123456789",
        seen_at = null,
        read_at = null,
        is_new = true, // the /open answer marks freshly-acknowledged rows
    )

    private val announcement = NotificationRow(
        id = "n2",
        event_type = "system.announcement",
        event_key = "sys:announce-1",
        actor_type = "system",
        data = kotlinx.serialization.json.Json.parseToJsonElement(
            """{"message": "Scheduled maintenance Saturday 02:00 UTC."}"""
        ) as kotlinx.serialization.json.JsonObject,
        title = "",
        preview = "",
        created_at = "1765843260000000000",
        updated_at = "1765843260000000000",
        seen_at = "1765843260000000000",
        read_at = null,
    )

    private fun vm() = NotificationsViewModel(
        apis = NotificationsApis(
            client = okhttp3.OkHttpClient(),
            json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; explicitNulls = false },
            source = dev.beacon.core.api.InstanceSource { null },
        ),
    )

    private val actions = NotificationsActions(onBack = {}, onOpenRoute = {})

    @Test
    fun notifications_list_light() {
        // Unread mention (dot + bold label), a seen announcement, unseen
        // count in the title, and the Load more affordance from a live cursor.
        render {
            NotificationsScreen(
                ui = NotificationsUi(
                    loading = false,
                    items = listOf(mention, announcement),
                    cursor = "1765843260000000000:n2",
                    count = 1,
                ),
                actions = actions,
                onSelect = {},
                onLoadMore = {},
            )
        }
        composeRule.onRoot().captureWithGlyphDriftTolerance(
            "src/test/snapshots/Notifications/notifications_list_light.png",
        )
    }

    @Test
    fun notifications_empty_light() {
        render {
            NotificationsScreen(
                ui = NotificationsUi(loading = false, items = emptyList(), count = null),
                actions = actions,
                onSelect = {},
                onLoadMore = {},
            )
        }
        capture("Notifications/notifications_empty_light")
    }

    @Test
    fun notifications_loading_light() {
        render {
            NotificationsScreen(
                ui = NotificationsUi(loading = true, items = emptyList()),
                actions = actions,
                onSelect = {},
                onLoadMore = {},
            )
        }
        capture("Notifications/notifications_loading_light")
    }

    private fun render(content: @Composable () -> Unit) {
        composeRule.setContent { BeaconTheme { content() } }
    }

    private fun capture(name: String) {
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}