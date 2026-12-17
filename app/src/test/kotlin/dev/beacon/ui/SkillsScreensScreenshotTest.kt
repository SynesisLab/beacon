package dev.beacon.ui

import androidx.compose.runtime.Composable
import dev.beacon.core.api.SkillDetailRow
import dev.beacon.core.api.SkillFileSummary
import dev.beacon.core.api.SkillFilesResponse
import dev.beacon.core.api.SkillRow
import dev.beacon.feature.surfaces.SkillsActions
import dev.beacon.feature.surfaces.SkillsScreen
import dev.beacon.feature.surfaces.SkillsUi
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
 * B7 skills surface goldens (gap-analysis §B7). State-driven like the other
 * surface tests — no VM, fixed fixtures. The list shows write-gated rows
 * (Active/Inactive labels); the detail overlay shows content + files with
 * Toggle/Edit/Delete when `write_access` is true.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class SkillsScreensScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    private val skills = listOf(
        SkillRow(
            id = "s1",
            user_id = "u1",
            name = "Research helper",
            description = "Summarizes sources",
            is_active = true,
            created_at = 1765843200L,
            updated_at = 1765843200L,
            write_access = true,
        ),
        SkillRow(
            id = "s2",
            user_id = "u2",
            name = "Weekly digest",
            is_active = false,
            created_at = 1765843200L,
            updated_at = 1765843200L,
            write_access = false,
        ),
    )

    private val detail = SkillDetailRow(
        id = "s1",
        user_id = "u1",
        name = "Research helper",
        description = "Summarizes sources",
        content = "# Research helper\nSummarize the attached sources into bullets.",
        is_active = true,
        created_at = 1765843200L,
        updated_at = 1765843200L,
        write_access = true,
    )

    private val files = SkillFilesResponse(
        version_id = "v9",
        files = listOf(
            SkillFileSummary(path = "SKILL.md", size = 128),
            SkillFileSummary(path = "data/examples.md", size = 512),
        ),
    )

    @Test
    fun skills_list_light() {
        render {
            SkillsScreen(
                ui = SkillsUi(
                    loading = false,
                    busy = false,
                    skills = skills,
                ),
                actions = SkillsActions(),
            )
        }
        capture("Skills/skills_list_light")
    }

    @Test
    fun skills_detail_light() {
        // The open-skill overlay with write_access: content + file list and
        // the Toggle/Edit/Delete controls.
        render {
            SkillsScreen(
                ui = SkillsUi(
                    loading = false,
                    busy = false,
                    skills = skills,
                    openSkillId = "s1",
                    openRow = skills[0],
                    detail = detail,
                    files = files,
                ),
                actions = SkillsActions(),
            )
        }
        capture("Skills/skills_detail_light")
    }

    @Test
    fun skills_empty_light() {
        render {
            SkillsScreen(
                ui = SkillsUi(
                    loading = false,
                    busy = false,
                    skills = emptyList(),
                ),
                actions = SkillsActions(),
            )
        }
        capture("Skills/skills_empty_light")
    }

    private fun render(content: @Composable () -> Unit) {
        composeRule.setContent { BeaconTheme { content() } }
    }

    private fun capture(name: String) {
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}