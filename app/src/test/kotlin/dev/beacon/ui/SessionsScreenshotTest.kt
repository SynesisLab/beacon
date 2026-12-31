package dev.beacon.ui

import androidx.compose.runtime.Composable
import dev.beacon.core.api.SessionRow
import dev.beacon.feature.surfaces.SessionsScreen
import dev.beacon.feature.surfaces.SessionsUi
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
 * B11 session-management goldens (gap-analysis §B11). State-driven like the
 * other surface tests — SessionsScreen renders from SessionsUi alone. The
 * stamps sit ~a year out (past for created_at, future for expires_at) so the
 * relative-time rules fall through to their LOCALIZED-DATE branches — stable
 * goldens regardless of the wall clock (same trick as the notifications
 * goldens). The relative branches (now/m/h/d) are covered by SessionsRulesTest.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class SessionsScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    /** A live session created ~a year ago, expiring ~2 years out — both
     *  labels hit the stable date branch. */
    private val activeSession = SessionRow(
        id = "550e8400-e29b-41d4-a716-446655440000",
        name = "Beacon Android",
        created_at = 1765843200L, // 2025-12-15 (epoch seconds)
        updated_at = 1765843260L,
        expires_at = 1829174400L, // 2027-12-18 (epoch seconds)
    )

    /** A blank-name session → the "Unnamed session" fallback. */
    private val unnamedSession = SessionRow(
        id = "660e8400-e29b-41d4-a716-446655440001",
        name = "",
        created_at = 1765843200L,
        updated_at = 1765843200L,
        expires_at = 1829174400L,
    )

    @Test
    fun sessions_list_light() {
        // A named session and a blank-name one (the "Unnamed session"
        // fallback), each with the created · expiry status line + Revoke.
        render {
            SessionsScreen(
                ui = SessionsUi(loading = false, items = listOf(activeSession, unnamedSession)),
                onBack = {},
                onRevoke = {},
            )
        }
        composeRule.onRoot().captureWithGlyphDriftTolerance(
            "src/test/snapshots/Sessions/sessions_list_light.png",
        )
    }

    @Test
    fun sessions_empty_light() {
        render {
            SessionsScreen(ui = SessionsUi(loading = false, items = emptyList()), onBack = {}, onRevoke = {})
        }
        capture("Sessions/sessions_empty_light")
    }

    @Test
    fun sessions_loading_light() {
        render {
            SessionsScreen(ui = SessionsUi(loading = true, items = emptyList()), onBack = {}, onRevoke = {})
        }
        capture("Sessions/sessions_loading_light")
    }

    private fun render(content: @Composable () -> Unit) {
        composeRule.setContent { BeaconTheme { content() } }
    }

    private fun capture(name: String) {
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}