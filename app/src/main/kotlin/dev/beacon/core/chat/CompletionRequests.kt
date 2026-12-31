package dev.beacon.core.chat

import dev.beacon.core.api.dto.ProcessUrlResponse
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * POST /api/chat/completions request body — M1 field set, verified in
 * docs/protocol-notes.md (Chat.svelte:4420-4495 + main.py:1255-1278):
 *
 * - `parent_id` null = new chat root; a value = follow-up (main.py:1255-1258);
 * - `id` = client-generated assistant message id (multi-model list flattened to
 *   the single-model `{model_id, message_id}` server fallback path);
 * - `session_id` = the socket session id (Chat.svelte:3281 `$socket?.id`). With
 *   session_id + chat_id the server runs the completion as a background task
 *   (middleware.py:2108, main.py:1813-1930): the HTTP body is
 *   {status, task_ids, chat_id} (main.py:1916) and the stream rides socket
 *   `events` (socket/main.py:1626-1673). Omitted → the server streams SSE.
 * - `background_tasks.title/tags_generation` only for a genuinely fresh chat
 *   (Chat.svelte:4489-4497 condition: not temporary && (no chat || first pair));
 * - `messages` = the visible history projection of the current branch.
 */
@Serializable
data class CompletionRequest(
    val stream: Boolean = true,
    val model: String,
    val messages: List<ProjectionMessage> = emptyList(),
    val chat_id: String? = null,
    val id: String,
    val parent_id: String? = null,
    /** The socket session id when connected; null = plain SSE (M1 path). */
    val session_id: String? = null,
    /** The client-side user turn dict (id/parentId/role/content/timestamp —
     *  Chat.svelte:3375-3385); a JsonElement because extra keys ride along. */
    val user_message: JsonElement? = null,
    val files: List<FileAttachment> = emptyList(),
    /** Regenerate: the sibling assistant being replaced (Chat.svelte:4472-4477). */
    val regeneration_message_id: String? = null,
    val regeneration_prompt: String? = null,
    /** Continue: append to this assistant turn (Chat.svelte:4478). */
    val assistant_message_id: String? = null,
    val features: Features = Features(),
    /** Open Terminal/Machine attach (Chat.svelte:5640 sends `machine_id`;
     *  pre-0.14 servers read `terminal_id`). The server normalizes either —
     *  the current key wins even when empty (utils/machines/__init__.py:34-52,
     *  main.py:1088) — so BOTH ride while attached: 0.13 sees the legacy key,
     *  0.14+ the current one. Null = omitted (explicitNulls=false). */
    val terminal_id: String? = null,
    val machine_id: String? = null,
    /** Request `params` — carries `reasoning_effort` (Chat.svelte:4420-4495;
     *  docs/interface-mapping.md). Null = server default. */
    val params: Params? = null,
    val tool_ids: List<String> = emptyList(),
    val filter_ids: List<String> = emptyList(),
    val skill_ids: List<String> = emptyList(),
    val background_tasks: BackgroundTasks = BackgroundTasks(),
)

/** File attachments ride the request's `files` (verified: Chat.svelte's body w/ {id, type:'file', name}). */
@Serializable
data class FileAttachment(
    /** Null for raw text/web attachments; uploaded files carry their server id. */
    val id: String? = null,
    val type: String = "file",
    val name: String,
    val url: String? = null,
    val content_type: String? = null,
    val collection_name: String? = null,
    val context: String? = null,
    val size: Long? = null,
    /** Open WebUI's nested file payload. Raw text uses `{data:{content},meta}`;
     * uploaded image/file attachments carry the uploaded file model instead. */
    val file: JsonObject? = null,
) {
    companion object {
        /** Convert the verified process/url response to the file-item shape the
         * completion endpoint consumes (Chat.svelte:2588-2652). */
        fun fromProcessUrl(sourceUrl: String, response: ProcessUrlResponse): FileAttachment {
            val kind = when (response.type) {
                "image" -> "image"
                "file" -> "file"
                else -> "text"
            }
            val uploaded = response.file
            val meta = uploaded?.get("meta") as? JsonObject
            val id = (uploaded?.get("id") as? JsonPrimitive)?.content
            val file = uploaded ?: buildJsonObject {
                put("data", buildJsonObject {
                    put("content", response.content.orEmpty())
                })
                put("meta", buildJsonObject {
                    put("name", response.name ?: sourceUrl)
                    put("source", response.url ?: sourceUrl)
                })
            }
            val collection = response.collection_name
                ?: (meta?.get("collection_name") as? JsonPrimitive)?.content
                ?: (uploaded?.get("collection_name") as? JsonPrimitive)?.content
            return FileAttachment(
                id = if (kind == "text") null else id,
                type = kind,
                name = response.name ?: sourceUrl,
                url = if (kind == "text") response.url ?: sourceUrl else id ?: response.url ?: sourceUrl,
                content_type = (meta?.get("content_type") as? JsonPrimitive)?.content,
                collection_name = collection,
                context = "full",
                size = (meta?.get("size") as? JsonPrimitive)?.content?.toLongOrNull(),
                file = file,
            )
        }
    }
}

@Serializable
data class ProjectionMessage(
    val role: String,
    val content: String,
) {
    companion object {
        const val ROLE_USER = "user"
        const val ROLE_ASSISTANT = "assistant"

        fun user(content: String) = ProjectionMessage(role = ROLE_USER, content = content)
        fun assistant(content: String) = ProjectionMessage(role = ROLE_ASSISTANT, content = content)
    }
}

/** The request's `params` dict (verified key subset — Chat.svelte:4420-4495). */
@Serializable
data class Params(
    val reasoning_effort: String? = null,
)

@Serializable
data class Features(
    val image_generation: Boolean = false,
    /** B14: the generate_video builtin rides when toggled on (Chat.svelte
     *  getFeatures:5420-5426 sends video_generation true/{model}/false — the
     *  plain-Boolean mirror of image_generation). */
    val video_generation: Boolean = false,
    val web_search: Boolean = false,
    val code_interpreter: Boolean = false,
    /** Open Terminal attach flag. Nullable on purpose: explicitNulls=false
     *  omits it unless the user toggled terminal on, so unverified keys never
     *  ride the default request. */
    val open_terminal: Boolean? = null,
)

/** Chat.svelte:4489-4497 — title/tags only when fresh chat; follow-ups per setting. */
@Serializable
data class BackgroundTasks(
    val title_generation: Boolean = false,
    val tags_generation: Boolean = false,
    val follow_up_generation: Boolean = false,
)

object CompletionRequests {
    private val requestJson = Json {
        // stream=true must always serialize (server-side default is unspecified);
        // nulls (chat_id on fresh chats) stay omitted; empty lists ride along harmlessly.
        encodeDefaults = true
        explicitNulls = false
    }

    fun encode(request: CompletionRequest): String =
        requestJson.encodeToString(CompletionRequest.serializer(), request)
}