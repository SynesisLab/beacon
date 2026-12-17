package dev.beacon.ui

import androidx.compose.runtime.Composable
import dev.beacon.core.api.FolderRow
import dev.beacon.core.api.TaskFolderRow
import dev.beacon.core.api.TaskRow
import dev.beacon.core.api.TaskTagRow
import dev.beacon.core.api.TaskUserRow
import dev.beacon.feature.surfaces.TasksActions
import dev.beacon.feature.surfaces.TasksScreen
import dev.beacon.feature.surfaces.TasksUi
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
 * B3 tasks surface goldens (gap-analysis §B3). State-driven like the other
 * surface tests — no VM, fixed fixtures; the list rows show no time-relative
 * text, so the captures need no clock override.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class TasksScreensScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    private val folders = listOf(
        FolderRow(id = "f1", name = "Work"),
        FolderRow(id = "f2", name = "Home"),
    )

    private val tasks = listOf(
        TaskRow(
            id = "t1",
            folder_id = "f1",
            number = 3,
            title = "Ship the tasks surface",
            description = "B3 gap item — list/create/edit/delete/tags",
            status = "in_progress",
            priority = "high",
            assignee_id = "u2",
            due_date = "2026-12-31",
            created_at = 1765843200L,
            updated_at = 1765929600L,
            folder = TaskFolderRow(id = "f1", name = "Work"),
            user = TaskUserRow("u1", "Tony"),
            assignee = TaskUserRow("u2", "Sam"),
            tags = listOf(TaskTagRow("tag1", "mobile", "blue")),
        ),
        TaskRow(
            id = "t2",
            folder_id = "f2",
            number = 4,
            title = "Review the gap analysis",
            status = "todo",
            created_at = 1765843200L,
            updated_at = 1765756800L,
            folder = TaskFolderRow(id = "f2", name = "Home"),
            user = TaskUserRow("u1", "Tony"),
            tags = emptyList(),
        ),
    )

    @Test
    fun tasks_list_light() {
        render {
            TasksScreen(
                ui = TasksUi(
                    loading = false,
                    busy = false,
                    tasks = tasks,
                    total = 2,
                    hasMore = false,
                ),
                folders = folders,
                actions = TasksActions(),
            )
        }
        capture("Tasks/tasks_list_light")
    }

    @Test
    fun tasks_detail_light() {
        // The open-task editor overlay: folder status names, the assignee list
        // from GET /assignees, tags with remove chips, delete + save actions.
        render {
            TasksScreen(
                ui = TasksUi(
                    loading = false,
                    busy = false,
                    tasks = tasks,
                    total = 2,
                    hasMore = false,
                    openTaskId = "t1",
                    assignees = listOf(TaskUserRow("u2", "Sam"), TaskUserRow("u3", "Riley")),
                ),
                folders = folders,
                actions = TasksActions(),
            )
        }
        capture("Tasks/tasks_detail_light")
    }

    @Test
    fun tasks_empty_light() {
        render {
            TasksScreen(
                ui = TasksUi(loading = false, busy = false, tasks = emptyList(), total = 0),
                folders = folders,
                actions = TasksActions(),
            )
        }
        capture("Tasks/tasks_empty_light")
    }

    private fun render(content: @Composable () -> Unit) {
        composeRule.setContent { BeaconTheme { content() } }
    }

    private fun capture(name: String) {
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}