package dev.beacon.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import dev.beacon.core.data.AuthMethod
import dev.beacon.feature.settings.SettingsScreen
import dev.beacon.feature.settings.SettingsViewModel
import dev.beacon.ui.theme.BeaconTheme
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * B12 password-change goldens (gap-analysis §B12). The Change-password row is
 * gated by ui.enable_password_change_form (main.py:2516; server default TRUE
 * config.py:1727) — these render it ON (gate true) so the row + the dialog are
 * captured. The M0 settings golden keeps the gate OFF (row hidden), so it is
 * unaffected.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class SettingsPasswordScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    private val settings = SettingsViewModel.UiState(
        serverUrl = "https://ai.example.com",
        serverVersion = "0.14.0",
        authMethod = AuthMethod.Password,
        signedInEmail = "you@example.com",
        passwordChangeGate = true,
    )

    @Test
    fun settings_password_row_light() {
        render {
            SettingsScreen(
                state = settings,
                onSignOut = {},
                onThemeMode = {},
                onOpenHeaders = {},
                onNavRowVisible = { _, _ -> },
                onAppLock = {},
                onChangePassword = { _, _, cb -> cb(null) },
                onClose = {},
            )
        }
        capture("Settings/settings_password_row_light")
    }

    private fun render(content: @Composable () -> Unit) {
        composeRule.setContent { BeaconTheme { content() } }
    }

    private fun capture(name: String) {
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}