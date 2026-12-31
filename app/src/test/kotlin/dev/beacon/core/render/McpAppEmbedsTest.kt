package dev.beacon.core.render

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Fixture-driven coverage for both legacy and structured MCP app embeds. */
class McpAppEmbedsTest {
    private val json = Json
    private val fixture = json.parseToJsonElement(
        File("src/test/fixtures/mcp/embeds.json").readText(),
    ) as JsonArray
    private val stringEmbed = fixture[0] as JsonPrimitive
    private val mcpEmbed = fixture[1] as JsonObject

    @Test
    fun messageEmbedsPreserveStringsObjectsAndArbitraryJson() {
        val parts = PartBuilder.build(FoldedMessage(embeds = fixture.toList()))
        val cards = parts.filterIsInstance<ChatPart.HtmlCard>()
        val apps = parts.filterIsInstance<ChatPart.McpApp>()

        assertEquals(1, cards.size)
        assertEquals(stringEmbed.content, cards.single().html)
        assertEquals(CardKind.Embed, cards.single().kind)
        assertEquals(1, apps.size)
        val app = apps.single()
        assertEquals("mcp_app", app.type)
        assertEquals("server one", app.serverId)
        assertEquals("weather", app.toolName)
        assertEquals(mcpEmbed["binding"], JsonPrimitive(app.binding))
        assertEquals(mcpEmbed["arguments"], app.arguments)
        assertEquals(mcpEmbed["result"], app.result)
        assertEquals(mcpAppId(mcpEmbed), app.id)

        // Rebuilding the same message produces the same stable part identity.
        val rebuilt = PartBuilder.build(FoldedMessage(embeds = fixture.toList()))
            .filterIsInstance<ChatPart.McpApp>().single()
        assertEquals(app.id, rebuilt.id)
    }

    @Test
    fun messageAndFunctionCallOutputChannelsAreTableDriven() {
        val embeds = JsonArray(listOf(stringEmbed, mcpEmbed))
        val items = listOf(
            buildJsonObject {
                put("type", "message")
                put("embeds", embeds)
            },
            buildJsonObject {
                put("type", "function_call_output")
                put("call_id", "call-1")
                put("output", JsonNull)
                put("embeds", embeds)
            },
        )

        items.forEach { item ->
            val parts = PartBuilder.build(
                FoldedMessage(outputSeen = true, outputItems = listOf(item)),
            )
            assertEquals(1, parts.filterIsInstance<ChatPart.HtmlCard>().size)
            val app = parts.filterIsInstance<ChatPart.McpApp>().single()
            assertEquals(mcpEmbed["arguments"], app.arguments)
            assertEquals(mcpEmbed["result"], app.result)
        }
    }

    @Test
    fun malformedObjectsAreIgnoredWithoutDroppingStringEmbeds() {
        val malformed = buildJsonObject {
            put("type", "mcp_app")
            put("server_id", "missing-the-rest")
        }
        val parts = PartBuilder.build(
            FoldedMessage(
                embeds = listOf(malformed, JsonPrimitive(42), stringEmbed),
            ),
        )
        assertEquals(1, parts.size)
        assertTrue(parts.single() is ChatPart.HtmlCard)
    }

    @Test
    fun jsonLookingStringRemainsAStringHtmlEmbed() {
        val raw = """{"type":"mcp_app","server_id":"s"}"""
        val parts = PartBuilder.build(FoldedMessage(embeds = listOf(raw)))
        assertEquals(1, parts.size)
        assertEquals(raw, (parts.single() as ChatPart.HtmlCard).html)
    }

    @Test
    fun idsAreStableAcrossObjectKeyOrder() {
        val first = json.parseToJsonElement(
            """{"type":"mcp_app","server_id":"s","tool_name":"t","binding":"b","arguments":{"a":1,"b":2},"result":{"x":true}}""",
        ) as JsonObject
        val second = json.parseToJsonElement(
            """{"result":{"x":true},"arguments":{"b":2,"a":1},"binding":"b","tool_name":"t","server_id":"s","type":"mcp_app"}""",
        ) as JsonObject
        assertEquals(mcpAppId(first), mcpAppId(second))
    }
}
