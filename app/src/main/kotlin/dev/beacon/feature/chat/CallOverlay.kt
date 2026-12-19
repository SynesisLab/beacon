package dev.beacon.feature.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.beacon.core.network.realtime.CallAudioState
import dev.beacon.core.network.realtime.CallPhase
import dev.beacon.core.network.realtime.CallTranscripts

/**
 * C1 · the voice call overlay — the hands-free realtime audio loop's UI
 * (web parity: MessageInput/CallOverlay.svelte). A full-screen surface rendered
 * from the chat area's root Box (material3 1.4 has no Dialog): the call status,
 * the live transcripts (user STT + assistant TTS text), and the mute / end-call
 * controls.
 *
 * The audio itself rides [dev.beacon.core.network.realtime.RealtimeCallClient]
 * (the socket) + [dev.beacon.core.network.realtime.RealtimeAudio] (mic capture +
 * speaker playback); this composable only renders the state the ViewModel
 * collects from the client.
 */
@Composable
fun CallOverlay(
    phase: CallPhase,
    audio: CallAudioState,
    transcripts: CallTranscripts,
    onEnd: () -> Unit,
    onToggleMute: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxSize(),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // ── status ──────────────────────────────────────────────────────
            val statusText = when {
                phase is CallPhase.Connecting -> "Connecting…"
                phase is CallPhase.Failed -> phase.message
                audio.userSpeaking -> "Listening…"
                audio.assistantSpeaking -> "Speaking…"
                else -> "Listening…"
            }
            val statusColor = when {
                phase is CallPhase.Failed -> MaterialTheme.colorScheme.error
                audio.assistantSpeaking -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.onSurfaceVariant
            }
            Text(
                statusText,
                style = MaterialTheme.typography.titleMedium,
                color = statusColor,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 24.dp, bottom = 16.dp),
            )

            // ── live transcripts ────────────────────────────────────────────
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (transcripts.user.isNotBlank()) {
                    TranscriptBlock(label = "You", text = transcripts.user)
                }
                if (transcripts.assistant.isNotBlank()) {
                    TranscriptBlock(label = "Beacon", text = transcripts.assistant)
                }
                if (transcripts.user.isBlank() && transcripts.assistant.isBlank()) {
                    Text(
                        "Start talking — the call is live.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(top = 32.dp),
                    )
                }
            }

            // ── controls ────────────────────────────────────────────────────
            Row(
                horizontalArrangement = Arrangement.spacedBy(48.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 24.dp),
            ) {
                FilledIconButton(
                    onClick = onToggleMute,
                    shape = CircleShape,
                    modifier = Modifier.size(64.dp),
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = if (audio.muted) {
                            MaterialTheme.colorScheme.secondaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                        contentColor = if (audio.muted) {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    ),
                ) {
                    Icon(
                        imageVector = if (audio.muted) Icons.Filled.MicOff else Icons.Filled.Mic,
                        contentDescription = if (audio.muted) "Unmute" else "Mute",
                    )
                }
                FilledIconButton(
                    onClick = onEnd,
                    shape = CircleShape,
                    modifier = Modifier.size(64.dp),
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Icon(Icons.Filled.CallEnd, contentDescription = "End call")
                }
            }
        }
    }
}

@Composable
private fun TranscriptBlock(label: String, text: String) {
    Column {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(text, style = MaterialTheme.typography.bodyLarge)
    }
}