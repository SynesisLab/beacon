package dev.beacon.ui

import androidx.compose.runtime.Composable
import dev.beacon.core.api.ActivityActorRow
import dev.beacon.core.api.ActivityItemRow
import dev.beacon.core.api.ActivityObjectRow
import dev.beacon.feature.surfaces.ActivityActions
import dev.beacon.feature.surfaces.ActivityScreen
import dev.beacon.feature.surfaces.ActivityUi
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
 * B2 activity surface goldens (gap-analysis §B2). State-driven like the other
 * surface tests — no VM, fixed fixtures. The feed shows mixed-unit timestamps
 * (seconds vs nanoseconds, routers/activity.py:30-31) and a collapsed-run
 * count chip (:565-571); the empty state shows the "Nothing here yet." copy.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class ActivityScreensScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    private val items = listOf(
        ActivityItemRow(
            id = "chat.replied:t1:1765843200:u1",
            type = "chat.replied",
            created_at = 1765843200L, // seconds — the majority unit
            actor = ActivityActorRow(type = "model", id = "llama", name = "Llama"),
            `object` = ActivityObjectRow(type = "chat", id = "t1", title = "Research notes"),
            count = 3, // collapsed run shows the ×N chip
        ),
        ActivityItemRow(
            id = "note.created:n2:1765843200000000000:u1",
            type = "note.created",
            created_at = 1765843200000000000L, // nanoseconds — a different kind
            actor = ActivityActorRow(type = "user", id = "u1", name = "Ann"),
            `object` = ActivityObjectRow(type = "note", id = "n2", title = "Meeting notes"),
        ),
    )

    @Test
    fun activity_list_light() {
        render {
            ActivityScreen(
                ui = ActivityUi(loading = false, items = items),
                actions = ActivityActions(),
            )
        }
        composeRule.onRoot().captureWithGlyphDriftTolerance(
            "src/test/snapshots/Activity/activity_list_light.png",
        )
    }

    @Test
    fun activity_filtered_light() {
        // A kind filter selected — the chips reflect it.
        render {
            ActivityScreen(
                ui = ActivityUi(loading = false, items = items.take(1), kindFilter = "chats"),
                actions = ActivityActions(),
            )
        }
        composeRule.onRoot().captureWithGlyphDriftTolerance(
            "src/test/snapshots/Activity/activity_filtered_light.png",
        )
    }

    @Test
    fun activity_empty_light() {
        render {
            ActivityScreen(
                ui = ActivityUi(loading = false, items = emptyList()),
                actions = ActivityActions(),
            )
        }
        capture("Activity/activity_empty_light")
    }

    private fun render(content: @Composable () -> Unit) {
        composeRule.setContent { BeaconTheme { content() } }
    }

    private fun capture(name: String) {
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}