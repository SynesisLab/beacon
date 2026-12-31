package dev.beacon.core.chat

import dev.beacon.core.network.socket.SocketEnvelope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HostInteractionTest {
    private fun envelope(type: String, payload: JsonObject): SocketEnvelope =
        SocketEnvelope(
            chatId = "chat-1",
            messageId = "message-1",
            data = buildJsonObject {
                put("type", type)
                put("data", payload)
            },
        )

    @Test
    fun parsesNestedToolConfirmationWithoutLosingArguments() {
        val request = parseHostInteraction(envelope("confirmation", buildJsonObject {
            put("interaction_id", "interaction-1")
            put("tool_call", buildJsonObject {
                put("id", "call-1")
                put("name", "read_file")
                put("arguments", buildJsonObject { put("path", "/tmp/a") })
            })
        }))

        assertNotNull(request)
        assertEquals("interaction-1", request?.id)
        assertEquals("read_file", (request?.toolCall?.get("name") as? JsonPrimitive)?.content)
        assertEquals("chat-1", request?.chatId)
        assertEquals("message-1", request?.messageId)
    }

    @Test
    fun structuredToolArgumentsRemainVisible() {
        val call = buildJsonObject {
            put("arguments", buildJsonObject {
                put("path", "/tmp/a")
                put("options", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("x"))))
            })
        }
        assertEquals("{\"path\":\"/tmp/a\",\"options\":[\"x\"]}", displayToolArguments(call))
        assertEquals("plain text", displayToolArguments(buildJsonObject { put("arguments", JsonPrimitive("plain text")) }))
    }

    @Test
    fun parsesElicitationSchemaAndTimeout() {
        val request = parseHostInteraction(envelope("request:elicitation", buildJsonObject {
            put("interaction_id", "elicit-1")
            put("server_name", "files")
            put("message", "Provide a path")
            put("timeout_ms", 60_000)
            put("requestedSchema", buildJsonObject {
                put("properties", buildJsonObject {
                    put("path", buildJsonObject { put("type", "string") })
                })
            })
        }))

        assertNotNull(request)
        assertEquals(60_000L, request?.timeoutMs)
        assertEquals("files", request?.title)
        assertTrue(request?.payload?.get("requestedSchema") is JsonObject)
    }

    @Test
    fun ignoresOrdinaryStreamFrames() {
        assertNull(parseHostInteraction(envelope("response.output_text.delta", buildJsonObject {
            put("delta", "hello")
        })))
    }

    @Test
    fun cancellationMatchesEachServerContract() {
        assertEquals(JsonPrimitive(false), cancellationFor("confirmation"))
        assertEquals(JsonPrimitive(false), cancellationFor("input"))
        assertEquals(
            buildJsonObject { put("action", "cancel") },
            cancellationFor("request:elicitation"),
        )
        val askUser = cancellationFor("request:user_input") as JsonObject
        assertEquals("cancelled", (askUser["status"] as JsonPrimitive).content)
        assertTrue(askUser["answers"] is JsonObject)
    }

    @Test
    fun elicitationAcceptIncludesContentOnlyWhenProvided() {
        val content = buildJsonObject { put("path", "/tmp/a") }
        assertEquals(
            buildJsonObject {
                put("action", "accept")
                put("content", content)
            },
            elicitationResponse("accept", content),
        )
        assertEquals(
            buildJsonObject { put("action", "decline") },
            elicitationResponse("decline"),
        )
    }
}
