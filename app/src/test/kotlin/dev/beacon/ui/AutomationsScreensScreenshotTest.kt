package dev.beacon.ui

import androidx.compose.runtime.Composable
import dev.beacon.core.api.AutomationAction
import dev.beacon.core.api.AutomationData
import dev.beacon.core.api.AutomationRow
import dev.beacon.core.api.AutomationTrigger
import dev.beacon.core.api.AutomationUserRow
import dev.beacon.core.api.dto.OwuiModel
import dev.beacon.feature.surfaces.AutomationsActions
import dev.beacon.feature.surfaces.AutomationsScreen
import dev.beacon.feature.surfaces.AutomationsUi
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
 * B4 automations surface goldens (gap-analysis §B4). State-driven like the
 * other surface tests — no VM, fixed fixtures. Rows show no time-relative
 * text (timestamps arrive epoch NANOSECONDS and stay out of the row chrome),
 * so the captures need no clock override.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class AutomationsScreensScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    private val models = listOf(
        OwuiModel(id = "gpt-4o", name = "GPT-4o"),
        OwuiModel(id = "claude-sonnet", name = "Claude Sonnet"),
    )

    private val rows = listOf(
        AutomationRow(
            id = "a1",
            user_id = "u1",
            name = "Daily digest",
            data = AutomationData(
                triggers = listOf(AutomationTrigger(type = "schedule", rrule = "FREQ=DAILY;BYHOUR=7")),
                action = AutomationAction(type = "prompt", prompt = "Summarize my inbox", model_id = "gpt-4o"),
            ),
            is_active = true,
            created_at = 1765843200000000000L,
            updated_at = 1765929600000000000L,
            user = AutomationUserRow("u1", "Tony"),
            write_access = true,
        ),
        AutomationRow(
            id = "a2",
            user_id = "u2",
            name = "CI webhook notifier",
            data = AutomationData(
                triggers = listOf(AutomationTrigger(type = "webhook", token = "tok", allow_get = false)),
                action = AutomationAction(type = "code", code = "notify(payload)", model_id = "claude-sonnet"),
            ),
            is_active = false,
            created_at = 1765756800000000000L,
            updated_at = 1765756800000000000L,
            user = AutomationUserRow("u2", "Sam"),
            write_access = true,
        ),
    )

    @Test
    fun automations_list_light() {
        render {
            AutomationsScreen(
                ui = AutomationsUi(
                    loading = false,
                    busy = false,
                    items = rows,
                    total = 2,
                    hasMore = false,
                    models = models,
                ),
                actions = AutomationsActions(),
            )
        }
        capture("Automations/automations_list_light")
    }

    @Test
    fun automations_detail_light() {
        // The open-automation editor overlay: status/trigger header, Run now +
        // Pause, name/prompt/schedule fields, webhook switch, model picker.
        render {
            AutomationsScreen(
                ui = AutomationsUi(
                    loading = false,
                    busy = false,
                    items = rows,
                    total = 2,
                    hasMore = false,
                    models = models,
                    openAutomationId = "a1",
                ),
                actions = AutomationsActions(),
            )
        }
        capture("Automations/automations_detail_light")
    }

    @Test
    fun automations_empty_light() {
        render {
            AutomationsScreen(
                ui = AutomationsUi(loading = false, busy = false, items = emptyList(), total = 0, models = models),
                actions = AutomationsActions(),
            )
        }
        capture("Automations/automations_empty_light")
    }

    private fun render(content: @Composable () -> Unit) {
        composeRule.setContent { BeaconTheme { content() } }
    }

    private fun capture(name: String) {
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}
