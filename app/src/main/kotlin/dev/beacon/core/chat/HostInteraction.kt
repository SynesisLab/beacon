package dev.beacon.core.chat

import dev.beacon.core.network.socket.SocketEnvelope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/** A server→client socket call which needs a native dialog and its original ack. */
data class HostInteractionRequest(
    val id: String,
    val type: String,
    val payload: JsonObject,
    val envelope: SocketEnvelope,
    val chatId: String?,
    val messageId: String?,
    val timeoutMs: Long,
) {
    val title: String
        get() = string(payload["title"]) ?: when (type) {
            "request:elicitation" -> string(payload["server_name"]) ?: "Server request"
            "input" -> "Input requested"
            else -> "Confirm your action"
        }

    val message: String
        get() = string(payload["message"]).orEmpty()

    val toolCall: JsonObject?
        get() = payload["tool_call"] as? JsonObject

    val interactionId: String?
        get() = string(payload["interaction_id"])
}

internal val INTERACTIVE_SOCKET_TYPES = setOf(
    "request:user_input",
    "request:elicitation",
    "confirmation",
    "input",
)

/** The event has an outer {type, data} object; older producers sometimes flatten it. */
internal fun interactionPayload(envelope: SocketEnvelope): JsonObject =
    envelope.data["data"] as? JsonObject ?: envelope.data

internal fun parseHostInteraction(envelope: SocketEnvelope): HostInteractionRequest? {
    val type = (envelope.data["type"] as? JsonPrimitive)?.content ?: return null
    if (type !in INTERACTIVE_SOCKET_TYPES || type == "request:user_input") return null
    val payload = interactionPayload(envelope)
    val chatId = envelope.chatId
    val messageId = envelope.messageId
    val interactionId = string(payload["interaction_id"])
        ?: "${chatId.orEmpty()}:${messageId.orEmpty()}:$type:${UUID.randomUUID()}"
    return HostInteractionRequest(
        id = interactionId,
        type = type,
        payload = payload,
        envelope = envelope,
        chatId = chatId,
        messageId = messageId,
        timeoutMs = long(payload["timeout_ms"]) ?: 120_000L,
    )
}

internal fun string(value: JsonElement?): String? =
    (value as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }

internal fun long(value: JsonElement?): Long? =
    (value as? JsonPrimitive)?.content?.toLongOrNull()

/** Values expected by the server for an ack which the user dismissed. */
internal fun cancellationFor(type: String): JsonElement = when (type) {
    "request:elicitation" -> buildJsonObject { put("action", "cancel") }
    "request:user_input" -> buildJsonObject {
        put("status", "cancelled")
        put("answers", JsonObject(emptyMap()))
    }
    else -> JsonPrimitive(false)
}

internal fun elicitationResponse(action: String, content: JsonObject? = null): JsonObject =
    buildJsonObject {
        put("action", action)
        if (action == "accept" && content != null) put("content", content)
    }

internal fun jsonArray(values: List<JsonElement>): JsonArray = JsonArray(values)

/** Human-readable tool arguments without discarding structured JSON values. */
internal fun displayToolArguments(toolCall: JsonObject?): String {
    val arguments = toolCall?.get("arguments") ?: return ""
    return if (arguments is JsonPrimitive && arguments.isString) arguments.content else arguments.toString()
}
