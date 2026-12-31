package dev.beacon.core.api.dto

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * Response from POST /api/v1/retrieval/process/url (Open WebUI retrieval.py:
 * ProcessUrlResponse and process_url). `file` is intentionally a JsonObject:
 * the server returns either an uploaded file model or the raw text payload
 * `{data:{content}, meta:{name,source}}` depending on the URL type.
 */
@Serializable
data class ProcessUrlResponse(
    val status: Boolean = false,
    val type: String? = null,
    val name: String? = null,
    val url: String? = null,
    val collection_name: String? = null,
    val content: String? = null,
    val file: JsonObject? = null,
)
