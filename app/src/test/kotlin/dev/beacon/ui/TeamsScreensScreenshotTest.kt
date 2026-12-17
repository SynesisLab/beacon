package dev.beacon.ui

import androidx.compose.runtime.Composable
import dev.beacon.core.api.TeamMemberUserRow
import dev.beacon.core.api.TeamRow
import dev.beacon.feature.surfaces.TeamsActions
import dev.beacon.feature.surfaces.TeamsScreen
import dev.beacon.feature.surfaces.TeamsUi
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
 * B6 teams surface goldens (gap-analysis §B6). State-driven like the other
 * surface tests — no VM, fixed fixtures. The list shows owned teams + the
 * Joinable section; the detail overlay shows the member list with the
 * caller's role buttons (owner → Promote/Demote + Remove; self → Leave).
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class TeamsScreensScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    private val teams = listOf(
        TeamRow(
            id = "t1",
            user_id = "u1",
            name = "Core team",
            identifier = "CORE",
            description = "The main team",
            is_private = false,
            created_at = 1765843200L,
            updated_at = 1765843200L,
            member_count = 3,
            role = "owner",
        ),
        TeamRow(
            id = "t2",
            user_id = "u2",
            name = "Design guild",
            created_at = 1765843200L,
            updated_at = 1765843200L,
            member_count = 7,
            role = "member",
        ),
    )

    private val joinable = listOf(
        TeamRow(
            id = "t3",
            user_id = "u9",
            name = "Public research",
            description = "Open to everyone",
            is_private = false,
            created_at = 1765843200L,
            updated_at = 1765843200L,
            member_count = 12,
            role = null,
        ),
    )

    private val members = listOf(
        TeamMemberUserRow(id = "u1", name = "Tony", email = "t@x.io", role = "owner"),
        TeamMemberUserRow(id = "u2", name = "Sam", email = "s@x.io", role = "member"),
        TeamMemberUserRow(id = "u3", name = "Lee", email = "l@x.io", role = "member"),
    )

    @Test
    fun teams_list_light() {
        render {
            TeamsScreen(
                ui = TeamsUi(
                    loading = false,
                    busy = false,
                    teams = teams,
                    joinable = joinable,
                    myUserId = "u1",
                ),
                actions = TeamsActions(),
            )
        }
        capture("Teams/teams_list_light")
    }

    @Test
    fun teams_detail_light() {
        // The open-team overlay: caller owns the team (Promote/Demote + Remove
        // on every row; the caller's own row shows Leave).
        render {
            TeamsScreen(
                ui = TeamsUi(
                    loading = false,
                    busy = false,
                    teams = teams,
                    myUserId = "u1",
                    openTeamId = "t1",
                    members = members,
                ),
                actions = TeamsActions(),
            )
        }
        capture("Teams/teams_detail_light")
    }

    @Test
    fun teams_empty_light() {
        render {
            TeamsScreen(
                ui = TeamsUi(
                    loading = false,
                    busy = false,
                    teams = emptyList(),
                    joinable = emptyList(),
                    myUserId = "u1",
                ),
                actions = TeamsActions(),
            )
        }
        capture("Teams/teams_empty_light")
    }

    private fun render(content: @Composable () -> Unit) {
        composeRule.setContent { BeaconTheme { content() } }
    }

    private fun capture(name: String) {
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}