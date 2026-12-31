package dev.beacon.ui

import androidx.compose.runtime.Composable
import dev.beacon.core.api.CommentReactionRow
import dev.beacon.core.api.CommentRow
import dev.beacon.core.api.CommentUserRow
import dev.beacon.core.api.CommentPage
import dev.beacon.core.api.CommentsApis
import dev.beacon.feature.comments.CommentsUi
import dev.beacon.feature.comments.CommentsViewModel
import dev.beacon.feature.comments.CommentsPanel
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
 * B8 comments panel goldens (gap-analysis §B8). State-driven like the other
 * surface tests — the VM is constructed against an unreachable source because
 * rendering alone makes no calls. The list shows reactions with the caller's
 * own reacted flag (models/comments.py:120-127); the thread view shows the
 * quoted-reply header and the composer.
 */
@RunWith(AndroidJUnit4::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h891dp")
class CommentsPanelScreenshotTest {
    @get:Rule val composeRule = createComposeRule()

    private val root = CommentRow(
        id = "c1",
        user_id = "u1",
        resource_type = "chat",
        resource_id = "t1",
        content = "What model is this run on?",
        created_at = 1_765_843_200_000_000_000L, // ns — the server's unit
        updated_at = 1_765_843_200_000_000_000L,
        etag = "1765843200000000000",
        user = CommentUserRow(id = "u1", name = "Ann"),
        reply_count = 2,
        reactions = listOf(
            CommentReactionRow(name = "👍", count = 3, reacted = true),
            CommentReactionRow(name = "👀", count = 1, reacted = false),
        ),
        can_edit = true,
        can_delete = true,
    )

    private val reply = CommentRow(
        id = "r1",
        user_id = "u2",
        resource_type = "chat",
        resource_id = "t1",
        parent_id = "c1",
        reply_to_id = "r0",
        content = "Llama 3.1 70B.",
        created_at = 1_765_843_260_000_000_000L,
        updated_at = 1_765_843_260_000_000_000L,
        etag = "1765843260000000000",
        user = CommentUserRow(id = "u2", name = "Bob"),
        can_delete = true,
    )

    private fun vm() = CommentsViewModel(
        apis = CommentsApis(
            client = okhttp3.OkHttpClient(),
            json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true; explicitNulls = false },
            source = dev.beacon.core.api.InstanceSource { null },
        ),
    )

    @Test
    fun comments_list_light() {
        render {
            CommentsPanel(
                ui = CommentsUi(
                    loading = false,
                    title = "Research notes",
                    comments = listOf(root),
                    total = 3,
                ),
                vm = vm(),
                onClose = {},
            )
        }
        composeRule.onRoot().captureWithGlyphDriftTolerance(
            "src/test/snapshots/Comments/comments_list_light.png",
        )
    }

    @Test
    fun comments_thread_light() {
        // The open thread: the parent quote on top, one reply, the composer.
        render {
            CommentsPanel(
                ui = CommentsUi(
                    loading = false,
                    title = "Research notes",
                    comments = listOf(root),
                    openId = "c1",
                    openRow = root,
                    replies = listOf(reply),
                ),
                vm = vm(),
                onClose = {},
            )
        }
        composeRule.onRoot().captureWithGlyphDriftTolerance(
            "src/test/snapshots/Comments/comments_thread_light.png",
        )
    }

    @Test
    fun comments_empty_light() {
        render {
            CommentsPanel(
                ui = CommentsUi(loading = false, comments = emptyList()),
                vm = vm(),
                onClose = {},
            )
        }
        capture("Comments/comments_empty_light")
    }

    private fun render(content: @Composable () -> Unit) {
        composeRule.setContent { BeaconTheme { content() } }
    }

    private fun capture(name: String) {
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }
}