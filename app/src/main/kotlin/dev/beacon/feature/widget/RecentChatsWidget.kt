package dev.beacon.feature.widget

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.GlanceTheme
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.provideContent
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.padding
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import dev.beacon.MainActivity
import dev.beacon.core.data.local.ChatEntity

/**
 * C5 · the home-screen widget (Glance). Shows the five most recent chats
 * (tap → open that chat) + a "New chat" action. The widget provider runs in
 * the app's process, so it reads Room directly through a Hilt [WidgetEntryPoint]
 * (no separate data layer). Taps ride Intents back into [MainActivity]
 * (dev.beacon.OPEN_CHAT / dev.beacon.NEW_CHAT — the same actions the share
 * target and the app shortcut use, §9.3).
 */
class RecentChatsWidget : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val dao = EntryPointAccessors.fromApplication(context, WidgetEntryPoint::class.java)
            .database().chats()
        val chats = dao.page(archived = false, limit = 5, offset = 0)
        provideContent {
            GlanceTheme {
                WidgetContent(chats, context)
            }
        }
    }
}

class RecentChatsWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = RecentChatsWidget()
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface WidgetEntryPoint {
    fun database(): dev.beacon.core.data.local.BeaconDatabase
}

@Composable
private fun WidgetContent(chats: List<ChatEntity>, context: Context) {
    Column(GlanceModifier.fillMaxWidth().padding(12.dp)) {
        Text("Beacon", style = TextStyle(fontSize = 16.sp))
        chats.forEach { chat ->
            Row(
                GlanceModifier
                    .fillMaxWidth()
                    .clickable {
                        context.startActivity(
                            Intent(context, MainActivity::class.java)
                                .setAction(ACTION_OPEN_CHAT)
                                .putExtra(EXTRA_CHAT_ID, chat.chatId)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                        )
                    }
                    .padding(vertical = 6.dp),
            ) {
                Text(chat.title, style = TextStyle(fontSize = 14.sp))
            }
        }
        Row(
            GlanceModifier
                .fillMaxWidth()
                .clickable {
                    context.startActivity(
                        Intent(context, MainActivity::class.java)
                            .setAction(ACTION_NEW_CHAT)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                    )
                }
                .padding(vertical = 6.dp),
        ) {
            Text("＋ New chat", style = TextStyle(fontSize = 14.sp))
        }
    }
}

const val ACTION_OPEN_CHAT = "dev.beacon.OPEN_CHAT"
const val ACTION_NEW_CHAT = "dev.beacon.NEW_CHAT"
const val EXTRA_CHAT_ID = "chatId"