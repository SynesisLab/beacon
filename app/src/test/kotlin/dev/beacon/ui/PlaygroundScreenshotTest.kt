package dev.beacon.ui

import androidx.compose.runtime.Composable
import dev.beacon.feature.playground.PlaygroundMessage
import dev.beacon.feature.playground.PlaygroundScreen
import dev.beacon.feature.playground.PlaygroundUi
import dev.beacon.ui.theme.BeaconTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * B15 playground goldens (gap-analysis §B15). State-driven like the other
 * surface tests — PlaygroundScreen renders from PlaygroundUi alone. The three
 * tabs (Chat / Completions / Images, web parity Playground.svelte:60-90) each
 * get a golden: the chat tab with a streamed exchange, the completions tab
 * with its output area, the images tab with generated-image rows.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class PlaygroundScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    private val models = listOf(
        dev.beacon.core.api.dto.OwuiModel(id = "llama3.2", name = "Llama 3.2"),
        dev.beacon.core.api.dto.OwuiModel(id = "gpt-4o", name = "GPT-4o"),
    )

    @Test
    fun playground_chat_tab_light() {
        render {
            PlaygroundScreen(
                ui = PlaygroundUi(
                    isAdmin = true,
                    models = models,
                    selectedModelId = "llama3.2",
                    chatMessages = listOf(
                        PlaygroundMessage("u1", "user", "What is the relay protocol?"),
                        PlaygroundMessage("a1", "assistant", "It speaks encryption:<action> emits."),
                    ),
                ),
                onBack = {},
                onSelectModel = {},
                onSetSystemPrompt = {},
                onSendChat = {},
                onSendCompletion = {},
                onGenerateImages = {},
                onStop = {},
            )
        }
        capture("Playground/playground_chat_tab_light")
    }

    @Test
    fun playground_completions_tab_light() {
        render {
            PlaygroundScreen(
                ui = PlaygroundUi(
                    isAdmin = true,
                    models = models,
                    selectedModelId = "gpt-4o",
                    completionText = "The completion streams in as you type…",
                ),
                onBack = {},
                onSelectModel = {},
                onSetSystemPrompt = {},
                onSendChat = {},
                onSendCompletion = {},
                onGenerateImages = {},
                onStop = {},
            )
        }
        // Switch to the Completions tab.
        composeRule.onNodeWithTag("playground_tab_completions").performClick()
        capture("Playground/playground_completions_tab_light")
    }

    @Test
    fun playground_images_tab_light() {
        render {
            PlaygroundScreen(
                ui = PlaygroundUi(
                    isAdmin = true,
                    models = models,
                    selectedModelId = "llama3.2",
                    generatedImages = listOf("/api/v1/files/f1/content"),
                ),
                onBack = {},
                onSelectModel = {},
                onSetSystemPrompt = {},
                onSendChat = {},
                onSendCompletion = {},
                onGenerateImages = {},
                onStop = {},
            )
        }
        composeRule.onNodeWithTag("playground_tab_images").performClick()
        capture("Playground/playground_images_tab_light")
    }

    private fun render(content: @Composable () -> Unit) {
        composeRule.setContent { BeaconTheme { content() } }
    }

    private fun capture(name: String) {
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}