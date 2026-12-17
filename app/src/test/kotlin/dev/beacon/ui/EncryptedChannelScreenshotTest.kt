package dev.beacon.ui

import androidx.compose.runtime.Composable
import dev.beacon.feature.surfaces.E2eeMessage
import dev.beacon.feature.surfaces.E2eeParticipant
import dev.beacon.feature.surfaces.E2eeUi
import dev.beacon.feature.surfaces.EncryptedChannelScreen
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
 * B13 encrypted-channel goldens (gap-analysis §B13). State-driven like the
 * other surface tests — EncryptedChannelScreen renders from E2eeUi alone.
 * The joined golden pins the participant strip + decrypted messages + the
 * "aren't saved" notice (EncryptedChannel.svelte:176); the connecting golden
 * pins the spinner state before the relay ack lands.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class EncryptedChannelScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun encrypted_channel_joined_light() {
        render {
            EncryptedChannelScreen(
                ui = E2eeUi(
                    status = "joined",
                    participants = listOf(
                        E2eeParticipant("p1", "You"),
                        E2eeParticipant("p2", "Ada"),
                    ),
                    messages = listOf(
                        E2eeMessage("m1", "Ada", "The relay forwards packets, the client does the crypto."),
                        E2eeMessage("me-1", "me", "End-to-end encrypted, never saved server-side."),
                    ),
                ),
                onBack = {},
                onSend = {},
            )
        }
        capture("EncryptedChannel/encrypted_channel_joined_light")
    }

    @Test
    fun encrypted_channel_connecting_light() {
        render {
            EncryptedChannelScreen(
                ui = E2eeUi(status = "connecting"),
                onBack = {},
                onSend = {},
            )
        }
        capture("EncryptedChannel/encrypted_channel_connecting_light")
    }

    private fun render(content: @Composable () -> Unit) {
        composeRule.setContent { BeaconTheme { content() } }
    }

    private fun capture(name: String) {
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}