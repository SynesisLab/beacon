package dev.beacon.core.network.realtime

import dev.beacon.core.data.SessionStore
import io.mockk.mockk
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Base64

/**
 * C1 · voice call wire tests (gap-analysis §C). Pure event-decode contracts
 * against the server source: the bridge control frames (realtime.py:510,518-519,
 * :592), the server-VAD frames (realtime.ts:366-373), the transcription frames
 * (realtime.ts:374-385), and the response audio/text frames (realtime.ts:416-462).
 */
class RealtimeCallClientTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun client(): RealtimeCallClient = RealtimeCallClient(
        client = okhttp3.OkHttpClient(),
        session = mockk<SessionStore>(relaxed = true),
        json = json,
    )

    private fun obj(text: String): JsonObject = json.parseToJsonElement(text) as JsonObject

    @Test
    fun parseEvent_bridge_ready() {
        val event = client().parseEvent(
            obj("""{"type":"bridge.ready","model":"gpt-4o-realtime","voice":"alloy","sample_rate":24000}"""),
        )
        assertEquals(RealtimeEvent.Ready("gpt-4o-realtime", "alloy", 24000), event)
    }

    @Test
    fun parseEvent_bridge_error_fatal_and_nonfatal() {
        val fatal = client().parseEvent(obj("""{"type":"bridge.error","message":"boom","fatal":true}"""))
        assertEquals(RealtimeEvent.Error("boom", true), fatal)
        val nonFatal = client().parseEvent(obj("""{"type":"bridge.error","message":"warn","fatal":false}"""))
        assertEquals(RealtimeEvent.Error("warn", false), nonFatal)
    }

    @Test
    fun parseEvent_bridge_pong() {
        assertEquals(RealtimeEvent.Pong, client().parseEvent(obj("""{"type":"bridge.pong"}""")))
    }

    @Test
    fun parseEvent_server_vad_frames() {
        val c = client()
        assertEquals(
            RealtimeEvent.SpeechStarted("item1"),
            c.parseEvent(obj("""{"type":"input_audio_buffer.speech_started","item_id":"item1"}""")),
        )
        assertEquals(
            RealtimeEvent.SpeechStopped("item1"),
            c.parseEvent(obj("""{"type":"input_audio_buffer.speech_stopped","item_id":"item1"}""")),
        )
    }

    @Test
    fun parseEvent_transcription_frames() {
        val c = client()
        assertEquals(
            RealtimeEvent.Transcription("item1", "hello there", false),
            c.parseEvent(
                obj("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"item1","transcript":"hello there"}"""),
            ),
        )
        assertEquals(
            RealtimeEvent.Transcription("item1", "", true),
            c.parseEvent(obj("""{"type":"conversation.item.input_audio_transcription.failed","item_id":"item1"}""")),
        )
    }

    @Test
    fun parseEvent_response_frames() {
        val c = client()
        assertEquals(
            RealtimeEvent.ResponseCreated("resp1"),
            c.parseEvent(obj("""{"type":"response.created","response":{"id":"resp1"}}""")),
        )
        val pcm = byteArrayOf(0x01, 0x02, 0x03, 0x04)
        val b64 = Base64.getEncoder().encodeToString(pcm)
        assertEquals(
            RealtimeEvent.AudioDelta("resp1", "item1", 0, pcm),
            c.parseEvent(
                obj("""{"type":"response.output_audio.delta","response_id":"resp1","item_id":"item1","content_index":0,"delta":"$b64"}"""),
            ),
        )
        assertEquals(
            RealtimeEvent.TranscriptDelta("resp1", "hi"),
            c.parseEvent(obj("""{"type":"response.output_audio_transcript.delta","response_id":"resp1","delta":"hi"}""")),
        )
        assertEquals(RealtimeEvent.ResponseDone, c.parseEvent(obj("""{"type":"response.done","response":{"id":"resp1"}}""")))
    }

    @Test
    fun parseEvent_unknown_and_typeless_return_null() {
        val c = client()
        assertNull(c.parseEvent(obj("""{"type":"something.else"}""")))
        assertNull(c.parseEvent(obj("""{"foo":"bar"}""")))
    }

    @Test
    fun parseEvent_audio_delta_empty_base64_is_empty_pcm() {
        val event = client().parseEvent(
            obj("""{"type":"response.output_audio.delta","response_id":"r","item_id":"i","content_index":0,"delta":""}"""),
        ) as RealtimeEvent.AudioDelta
        assertEquals(0, event.pcm.size)
    }
}