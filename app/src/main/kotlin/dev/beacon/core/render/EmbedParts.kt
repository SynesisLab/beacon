package dev.beacon.core.render

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.MessageDigest

/**
 * Converts one wire embed to its render part. String embeds retain the legacy
 * HTML-card behavior; only objects tagged `mcp_app` use the structured part.
 * Unknown or incomplete objects are ignored rather than breaking the message.
 */
internal fun embedPart(raw: Any?): ChatPart? = when (raw) {
    is String -> htmlEmbed(raw)
    is JsonPrimitive -> {
        if (raw.isString) htmlEmbed(raw.content) else null
    }
    is JsonObject -> mcpAppEmbed(raw)
    is JsonElement -> null
    else -> null
}

/** Build the legacy server-provenanced HTML embed without changing its policy. */
internal fun htmlEmbed(html: String): ChatPart.HtmlCard = ChatPart.HtmlCard(
    id = "embed-" + html.hashCode().toUInt().toString(16),
    html = html,
    kind = CardKind.Embed,
    title = null,
    sandboxLevel = SandboxLevel.MEDIA,
    minHeightDp = 160,
)

/** Decode the structured MCP app shape, preserving both payload JSON trees. */
internal fun mcpAppEmbed(raw: JsonObject): ChatPart.McpApp? {
    if ((raw["type"] as? JsonPrimitive)?.content != "mcp_app") return null
    val serverId = raw.stringField("server_id") ?: return null
    val toolName = raw.stringField("tool_name") ?: return null
    val binding = raw.stringField("binding") ?: return null
    return ChatPart.McpApp(
        id = mcpAppId(raw),
        serverId = serverId,
        toolName = toolName,
        binding = binding,
        arguments = raw["arguments"] ?: JsonObject(emptyMap()),
        result = raw["result"] ?: JsonNull,
    )
}

private fun JsonObject.stringField(name: String): String? =
    (this[name] as? JsonPrimitive)
        ?.takeIf { it.isString }
        ?.content
        ?.takeIf { it.isNotBlank() }

/**
 * A content-addressed ID is stable across rebuilds and does not depend on a
 * process-randomized hash. Sorting object keys also makes equivalent JSON
 * objects produce the same ID regardless of wire key order.
 */
internal fun mcpAppId(raw: JsonElement): String {
    val canonical = canonicalJson(raw).toString()
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(canonical.toByteArray(Charsets.UTF_8))
    val hex = digest.joinToString("") { byte ->
        "%02x".format(byte.toInt() and 0xff)
    }
    return "mcp-app-$hex"
}

private fun canonicalJson(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> JsonObject(
        element.toMap().toSortedMap().mapValues { (_, value) -> canonicalJson(value) },
    )
    is JsonArray -> JsonArray(element.map { canonicalJson(it) })
    else -> element
}
