package dev.beacon.ui

import androidx.compose.runtime.Composable
import dev.beacon.core.network.realtime.CallAudioState
import dev.beacon.core.network.realtime.CallPhase
import dev.beacon.core.network.realtime.CallTranscripts
import dev.beacon.feature.chat.CallOverlay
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
 * C1 · voice call overlay goldens (gap-analysis §C). State-driven like the
 * other surface tests — CallOverlay renders from the client's phase/audio/
 * transcripts alone. Two goldens: the live listening state (with transcripts)
 * and the muted state (the mute control flips to MicOff + secondary tint).
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class CallOverlayScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun call_overlay_listening_light() {
        render {
            CallOverlay(
                phase = CallPhase.Ready(model = "gpt-4o-realtime", voice = "alloy"),
                audio = CallAudioState(),
                transcripts = CallTranscripts(
                    user = "What's the weather in Tokyo?",
                    assistant = "It's sunny and 22 degrees right now.",
                ),
                onEnd = {},
                onToggleMute = {},
            )
        }
        capture("Call/call_overlay_listening_light")
    }

    @Test
    fun call_overlay_muted_light() {
        render {
            CallOverlay(
                phase = CallPhase.Ready(model = "gpt-4o-realtime", voice = "alloy"),
                audio = CallAudioState(muted = true),
                transcripts = CallTranscripts(),
                onEnd = {},
                onToggleMute = {},
            )
        }
        capture("Call/call_overlay_muted_light")
    }

    private fun render(content: @Composable () -> Unit) {
        composeRule.setContent { BeaconTheme { content() } }
    }

    private fun capture(name: String) {
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}