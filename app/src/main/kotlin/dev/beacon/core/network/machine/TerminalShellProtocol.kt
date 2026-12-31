package dev.beacon.core.network.machine

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One decoded text frame from an Open Terminal shell socket. */
sealed interface TerminalShellFrame {
    data class Process(val name: String) : TerminalShellFrame
    data object FlowControl : TerminalShellFrame
    data class Output(val end: Int?, val truncated: Boolean) : TerminalShellFrame
    data class Chat(val chatId: String?, val error: String?) : TerminalShellFrame
    /** Non-JSON output, or JSON which is not a terminal control message. */
    data class Text(val text: String) : TerminalShellFrame
}

/** Terminal bytes plus the resume cursor advertised immediately before them. */
data class TerminalShellOutput(
    val bytes: ByteArray,
    val end: Int? = null,
) {
    override fun equals(other: Any?): Boolean = other is TerminalShellOutput &&
        end == other.end && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = 31 * bytes.contentHashCode() + (end ?: 0)
}

/**
 * Pure Open Terminal shell wire codec. The browser reference is
 * `src/lib/components/chat/XTerminal.svelte:145-260,317-332` and
 * `src/lib/apis/machines/socket.ts:3-35,38-61`.
 *
 * Text frames are JSON only when they contain a recognized control `type`.
 * Everything else is terminal output, including malformed JSON and unknown JSON
 * objects; this is important because a shell can print arbitrary JSON text.
 */
object TerminalShellProtocol {
    const val TRUNCATION_NOTICE: String = "\r\n[Earlier output is no longer available]\r\n"
    const val INITIAL_RECONNECT_DELAY_MS: Long = 1_000L
    const val MAX_RECONNECT_DELAY_MS: Long = 10_000L
    const val PING_INTERVAL_MS: Long = 25_000L
    const val CHAT_ACK_TIMEOUT_MS: Long = 10_000L

    /** Parse one server text frame; null means an intentionally ignored control frame. */
    fun parseText(text: String): TerminalShellFrame? {
        val element = try {
            Json.parseToJsonElement(text)
        } catch (_: Exception) {
            return TerminalShellFrame.Text(text)
        }
        val obj = element as? JsonObject ?: return TerminalShellFrame.Text(text)
        val type = obj.string("type") ?: return TerminalShellFrame.Text(text)
        return when (type) {
            "process" -> obj.string("name")?.let { TerminalShellFrame.Process(it) }
            "flow_control" -> TerminalShellFrame.FlowControl
            "output" -> TerminalShellFrame.Output(
                end = obj.int("end"),
                truncated = obj.boolean("truncated") == true,
            )
            "chat" -> TerminalShellFrame.Chat(
                chatId = obj.string("chat_id"),
                error = obj.error("error"),
            )
            else -> TerminalShellFrame.Text(text)
        }
    }

    fun textOutput(text: String): TerminalShellOutput =
        TerminalShellOutput(text.toByteArray(Charsets.UTF_8))

    fun truncationNotice(): TerminalShellOutput =
        TerminalShellOutput(TRUNCATION_NOTICE.toByteArray(Charsets.UTF_8))

    fun inputBytes(text: String): ByteArray = text.toByteArray(Charsets.UTF_8)

    fun resize(cols: Int, rows: Int): String = buildJsonObject {
        put("type", "resize")
        put("cols", cols)
        put("rows", rows)
    }.toString()

    fun ack(cursor: Int): String = buildJsonObject {
        put("type", "ack")
        put("cursor", cursor)
    }.toString()

    fun ping(): String = buildJsonObject { put("type", "ping") }.toString()

    fun chat(chatId: String): String = buildJsonObject {
        put("type", "chat")
        put("chat_id", chatId)
    }.toString()

    /** XTerminal stops on a normal close and on these three terminal errors. */
    fun shouldReconnect(code: Int?): Boolean = code == null || code !in setOf(1000, 4001, 4003, 4004)

    fun nextReconnectDelay(currentMs: Long): Long =
        if (currentMs >= MAX_RECONNECT_DELAY_MS) MAX_RECONNECT_DELAY_MS
        else (currentMs * 2).coerceAtMost(MAX_RECONNECT_DELAY_MS)

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)
            ?.takeIf { !it.isString }
            ?.content
            ?.toIntOrNull()

    private fun JsonObject.boolean(key: String): Boolean? =
        (this[key] as? JsonPrimitive)
            ?.takeIf { !it.isString }
            ?.content
            ?.toBooleanStrictOrNull()

    private fun JsonObject.error(key: String): String? = when (val value = this[key]) {
        null, is JsonNull -> null
        is JsonPrimitive -> value.content
        else -> value.toString()
    }
}
