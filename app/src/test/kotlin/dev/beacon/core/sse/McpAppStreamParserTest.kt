package dev.beacon.core.sse

import dev.beacon.core.render.ChatPart
import dev.beacon.core.render.FoldedMessage
import dev.beacon.core.render.PartBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** MCP embed envelopes are fixture-driven and remain pure JVM parser input. */
class McpAppStreamParserTest {
    private val json = Json
    private val fixture = json.parseToJsonElement(
        File("src/test/fixtures/mcp/embeds.json").readText(),
    ) as JsonArray

    @Test
    fun embedEnvelopeRetainsRawObjectsAndLegacyStrings() {
        val body = buildJsonObject {
            put("type", "chat:message:embeds")
            put(
                "data",
                buildJsonObject {
                    put("embeds", fixture)
                },
            )
        }
        val frame = SseFrameScanner().feed("data: $body\n\n".toByteArray()).single()
        val event = OwuiStreamParser().onFrame(frame).filterIsInstance<StreamEvent.Embeds>().single()

        assertEquals(fixture.toList(), event.embeds)
        assertEquals(fixture.toList(), event.items)
        assertEquals(listOf("<div>legacy html embed</div>"), event.htmlList)
    }

    @Test
    fun nonStreamingMessageEmbedsAreNotDropped() {
        val body = buildJsonObject {
            put(
                "choices",
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put(
                                "message",
                                buildJsonObject {
                                    put("content", "done")
                                    put("embeds", fixture)
                                },
                            )
                        },
                    ),
                ),
            )
        }
        val events = OwuiStreamParser().onFrame(SseFrameScanner.Frame("unknown", body.toString()))
        val event = events.filterIsInstance<StreamEvent.Embeds>().single()
        assertEquals(fixture.toList(), event.embeds)
        assertEquals(1, event.htmlList.size)
    }

    @Test
    fun outputSnapshotFeedsStructuredPartsToPartBuilder() {
        val outputItem = buildJsonObject {
            put("type", "function_call_output")
            put("call_id", "call-1")
            put("embeds", fixture)
        }
        val body = buildJsonObject {
            put("output", JsonArray(listOf(outputItem)))
        }
        val events = OwuiStreamParser().onFrame(SseFrameScanner.Frame("unknown", body.toString()))
        val snapshot = events.filterIsInstance<StreamEvent.OutputSnapshot>().single()
        val parts = PartBuilder.build(
            FoldedMessage(outputSeen = true, outputItems = snapshot.items),
        )

        assertEquals(1, parts.filterIsInstance<ChatPart.HtmlCard>().size)
        assertEquals(1, parts.filterIsInstance<ChatPart.McpApp>().size)
    }
}
