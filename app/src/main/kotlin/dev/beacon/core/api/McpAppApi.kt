package dev.beacon.core.api

import dev.beacon.core.network.await
import dev.beacon.core.network.decodeJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import javax.inject.Inject
import javax.inject.Singleton

/** The strict body accepted by the Open WebUI MCP app RPC route. */
@Serializable
data class McpAppRpcRequest(
    val tool_name: String,
    val binding: String,
    val method: String,
    val params: JsonObject,
)

/** The five fields returned by the `ui/resource` RPC method. */
@Serializable
data class McpAppUiResource(
    val html: String,
    val ui: JsonObject,
    val tool: JsonObject,
    val csp: String,
    val additional_csp: String,
)

/**
 * Raw RPC result with optional views of the `ui/resource` fields. Other RPC
 * methods return their MCP result directly, so [raw] is the lossless contract.
 */
data class McpAppRpcResponse(
    val raw: JsonObject,
) {
    val html: String? get() = raw.stringField("html")
    val ui: JsonObject? get() = raw["ui"] as? JsonObject
    val tool: JsonObject? get() = raw["tool"] as? JsonObject
    val csp: String? get() = raw.stringField("csp")
    val additional_csp: String? get() = raw.stringField("additional_csp")

    fun uiResource(): McpAppUiResource? {
        val html = html ?: return null
        val ui = ui ?: return null
        val tool = tool ?: return null
        val csp = csp ?: return null
        val additionalCsp = additional_csp ?: return null
        return McpAppUiResource(html, ui, tool, csp, additionalCsp)
    }

    private fun JsonObject.stringField(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
}

/**
 * Core client for `POST /api/v1/tools/id/server:mcp:{server_id}/mcp/app/rpc`.
 * The complete `server:mcp:` id is one escaped path segment, matching the web
 * client's `encodeURIComponent` call. No UI or machine-server API is involved.
 */
@Singleton
class McpAppApi @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val source: InstanceSource,
) {
    private val jsonBody = "application/json; charset=utf-8".toMediaType()

    /**
     * Execute one app RPC. [method] is one of the server-supported values:
     * `tools/call`, `resources/read`, `resources/list`, or `ui/resource`.
     */
    suspend fun rpc(
        serverId: String,
        toolName: String,
        binding: String,
        method: String,
        params: JsonObject = JsonObject(emptyMap()),
    ): McpAppRpcResponse = withContext(Dispatchers.IO) {
        val body = McpAppRpcRequest(
            tool_name = toolName,
            binding = binding,
            method = method,
            params = params,
        )
        val request = Request.Builder()
            .url(joinUrl(requireInstance(), rpcPath(serverId)))
            .post(
                json.encodeToString(McpAppRpcRequest.serializer(), body)
                    .toRequestBody(jsonBody),
            )
            .build()
        val raw = client.newCall(request).await().decodeJson<JsonObject>(json)
        McpAppRpcResponse(raw)
    }

    /** Convenience for the document-loading RPC used by an app frame. */
    suspend fun uiResource(
        serverId: String,
        toolName: String,
        binding: String,
    ): McpAppUiResource {
        val response = rpc(
            serverId = serverId,
            toolName = toolName,
            binding = binding,
            method = "ui/resource",
            params = JsonObject(emptyMap()),
        )
        return response.uiResource()
            ?: throw OwuiApiException(
                0,
                response.raw.toString().take(400),
                "Expected a ui/resource response with html, ui, tool, csp, and additional_csp",
            )
    }

    /** Raw response access for callers using tools/call or resource methods. */
    suspend fun rpcRaw(
        serverId: String,
        toolName: String,
        binding: String,
        method: String,
        params: JsonObject = JsonObject(emptyMap()),
    ): JsonObject = rpc(serverId, toolName, binding, method, params).raw

    internal fun rpcPath(serverId: String): String {
        val id = URLEncoder.encode("server:mcp:$serverId", "UTF-8").replace("+", "%20")
        return "/api/v1/tools/id/$id/mcp/app/rpc"
    }

    private fun requireInstance(): String =
        source.instanceUrl() ?: throw OwuiApiException(0, null, "No connected instance")
}
