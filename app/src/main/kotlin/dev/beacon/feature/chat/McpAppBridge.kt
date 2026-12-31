package dev.beacon.feature.chat

import android.webkit.JavascriptInterface
import dev.beacon.core.render.ChatPart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import timber.log.Timber

/**
 * Native host side of the MCP Apps JSON-RPC bridge.
 *
 * The app SDK talks to `window.parent.postMessage`. Beacon renders the resource
 * in a WebView rather than a nested iframe, so [McpAppDocument.BOOTSTRAP]
 * routes JSON-RPC messages from that call into [receive] and sends host messages
 * back through the original `postMessage`. Everything else stays on the normal
 * DOM event path.
 *
 * Only the four RPC methods accepted by Open WebUI's `/mcp/app/rpc` route are
 * forwarded. In particular, prompts, resource templates, and sampling are not
 * invented here: the server route does not expose them.
 */
class McpAppBridge(
    private val part: ChatPart.McpApp,
    private val tool: JsonObject,
    private val sandboxCsp: JsonObject,
    private val rpc: suspend (method: String, params: JsonObject) -> JsonObject,
    private val hostInfo: JsonObject,
    private val initialHostContext: JsonObject,
    private val confirm: suspend (title: String, message: String) -> Boolean,
    private val onPrompt: (String) -> Unit,
    private val onOpenLink: (String) -> Unit,
    private val onSaveResource: suspend (JsonObject) -> Unit,
    private val onError: (String) -> Unit = {},
    private val onInitialized: () -> Unit = {},
    private val onClosed: () -> Unit = {},
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val prettyJson = Json { prettyPrint = true }
    private val lifecycle = SupervisorJob()
    private val scope = CoroutineScope(lifecycle + dispatcher)
    private var nextRequestId = 0L
    @Volatile
    private var closed = false
    private var closing = false
    private var initialized = false
    private var hostContext = initialHostContext
    private var pendingTeardownId: JsonElement? = null

    val isInitialized: Boolean get() = initialized
    val isClosed: Boolean get() = closed

    /** Set by HtmlCardPane to the WebView's evaluateJavascript channel. */
    var hostMessageSink: ((String) -> Unit)? = null

    /** Set by HtmlCardPane to its existing measured-height state. */
    var heightSink: ((Float) -> Unit)? = null

    /** Called by the JavaScript adapter for one app → host JSON-RPC message. */
    @JavascriptInterface
    fun receive(raw: String) {
        if (closed) return
        val message = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return
        if (message.string("jsonrpc") != "2.0") return
        scope.launch {
            val method = message.string("method")
            if (method == null) {
                // A response to Beacon's graceful ui/resource-teardown request.
                if (message["id"] == pendingTeardownId) finishClose()
                return@launch
            }
            val params = message["params"] as? JsonObject ?: JsonObject(emptyMap())
            if (message["id"] == null) {
                handleNotification(method, params)
            } else {
                handleRequest(message["id"] ?: JsonNull, method, params)
            }
        }
    }

    /** Send host context changes, or retain them for the initialization result. */
    fun updateHostContext(changes: JsonObject) {
        if (closed) return
        val changed = buildJsonObject {
            changes.forEach { (key, value) ->
                if (hostContext[key] != value) put(key, value)
            }
        }
        if (changed.isEmpty()) return
        hostContext = JsonObject(hostContext.toMap() + changed.toMap())
        if (initialized && !closing) {
            emitNotification("ui/notifications/host-context-changed", changed)
        }
    }

    fun updateTheme(dark: Boolean) {
        updateHostContext(buildJsonObject { put("theme", if (dark) "dark" else "light") })
    }

    fun updateContainerWidth(width: Float) {
        if (!width.isFinite() || width <= 0f) return
        val dimensions = buildJsonObject {
            put("width", width)
            put("maxHeight", 10000)
        }
        updateHostContext(buildJsonObject { put("containerDimensions", dimensions) })
    }

    /** Begin the graceful shutdown handshake. The pane keeps the WebView alive
     * briefly so the app can acknowledge ui/resource-teardown. */
    fun teardown() {
        if (closed || closing) return
        closing = true
        if (!initialized) {
            finishClose()
            return
        }
        val id = JsonPrimitive("beacon-teardown-${++nextRequestId}")
        pendingTeardownId = id
        emitRequest(id, "ui/resource-teardown", JsonObject(emptyMap()))
        scope.launch {
            delay(TEARDOWN_TIMEOUT_MS)
            finishClose()
        }
    }

    /** Immediate teardown for a load failure or an already-detached card. */
    fun close() {
        if (closed) return
        closing = true
        finishClose()
    }

    private fun handleNotification(method: String, params: JsonObject) {
        when (method) {
            "ui/notifications/initialized" -> {
                initialized = true
                val arguments = part.arguments as? JsonObject ?: JsonObject(emptyMap())
                emitNotification(
                    "ui/notifications/tool-input",
                    buildJsonObject { put("arguments", arguments) },
                )
                val result = part.result as? JsonObject ?: buildJsonObject {
                    put("content", JsonArray(emptyList()))
                }
                emitNotification("ui/notifications/tool-result", result)
                onInitialized()
            }
            "ui/notifications/size-changed" -> {
                val height = params["height"]?.floatValue()
                if (height != null && height.isFinite()) {
                    heightSink?.invoke(height.coerceIn(100f, 10000f))
                }
                params["width"]?.floatValue()?.let(::updateContainerWidth)
            }
            "ui/notifications/request-teardown" -> teardown()
            "notifications/message" -> {
                val data = params["data"]?.toString().orEmpty()
                Timber.d("MCP app log: %s", data)
            }
            else -> Unit
        }
    }

    private suspend fun handleRequest(id: JsonElement, method: String, params: JsonObject) {
        try {
            val result = when (method) {
                "ui/initialize" -> initializeResult(params)
                "ping" -> JsonObject(emptyMap())
                "ui/request-display-mode" -> buildJsonObject { put("mode", "inline") }
                "tools/call" -> callTool(params)
                "resources/read" -> readResource(params)
                "resources/list" -> listResources(params)
                "ui/message" -> sendMessage(params)
                "ui/open-link" -> openLink(params)
                "ui/download-file" -> downloadFiles(params)
                "ui/resource-teardown" -> JsonObject(emptyMap())
                else -> throw McpAppRequestException("Method not supported: $method", -32601)
            }
            emitResponse(id, result)
        } catch (cancelled: CancellationException) {
            if (!closing) emitError(id, -32800, "Request cancelled")
            throw cancelled
        } catch (error: Exception) {
            if (error !is McpAppCancelled) {
                onError(error.message ?: "App communication failed")
            }
            val code = (error as? McpAppRequestException)?.code ?: -32000
            emitError(id, code, error.message ?: "App request failed")
        }
    }

    private fun initializeResult(params: JsonObject): JsonObject {
        val requested = params["protocolVersion"]?.stringValue()
        val protocolVersion = if (requested == LATEST_PROTOCOL_VERSION) requested else LATEST_PROTOCOL_VERSION
        return buildJsonObject {
            put("protocolVersion", protocolVersion)
            put("hostInfo", hostInfo)
            put("hostCapabilities", hostCapabilities())
            put("hostContext", hostContext)
        }
    }

    private fun hostCapabilities(): JsonObject = buildJsonObject {
        putJsonObject("openLinks") { }
        putJsonObject("downloadFile") { }
        putJsonObject("message") { putJsonObject("text") { } }
        putJsonObject("serverTools") { }
        putJsonObject("serverResources") { }
        putJsonObject("sandbox") { put("csp", sandboxCsp) }
    }

    private suspend fun callTool(params: JsonObject): JsonObject {
        val name = params["name"]?.stringValue()
            ?: throw McpAppRequestException("Invalid tool call", -32602)
        val arguments = params["arguments"] as? JsonObject ?: JsonObject(emptyMap())
        val text = "${part.serverId}: $name\n${prettyJson.encodeToString(JsonElement.serializer(), arguments)}"
        if (!confirm("Tool call", text)) throw McpAppCancelled("Tool call cancelled")
        return rpc(
            "tools/call",
            buildJsonObject {
                put("name", name)
                put("arguments", arguments)
            },
        )
    }

    private suspend fun readResource(params: JsonObject): JsonObject {
        val uri = params["uri"]?.stringValue()
            ?: throw McpAppRequestException("Invalid resource URI", -32602)
        return rpc("resources/read", buildJsonObject { put("uri", uri) })
    }

    private suspend fun listResources(params: JsonObject): JsonObject {
        val cursor = params["cursor"]?.stringValue()
        return rpc(
            "resources/list",
            if (cursor == null) JsonObject(emptyMap()) else buildJsonObject { put("cursor", cursor) },
        )
    }

    private suspend fun sendMessage(params: JsonObject): JsonObject {
        val content = params["content"] as? JsonArray
        val text = content.orEmpty().mapNotNull { block ->
            val item = block as? JsonObject ?: return@mapNotNull null
            if (item["type"]?.stringValue() != "text") return@mapNotNull null
            item["text"]?.stringValue()
        }.joinToString("\n\n")
        if (text.isBlank() || !confirm("Confirm Prompt from Embed", text)) {
            throw McpAppCancelled("Message cancelled")
        }
        onPrompt(text)
        return JsonObject(emptyMap())
    }

    private fun openLink(params: JsonObject): JsonObject {
        val url = params["url"]?.stringValue() ?: throw McpAppRequestException("Invalid link", -32602)
        validateHttpUrl(url)
        onOpenLink(url)
        return JsonObject(emptyMap())
    }

    private suspend fun downloadFiles(params: JsonObject): JsonObject {
        val contents = params["contents"] as? JsonArray ?: JsonArray(emptyList())
        val names = contents.mapNotNull { raw ->
            val item = raw as? JsonObject ?: return@mapNotNull null
            when (item["type"]?.stringValue()) {
                "resource" -> resourceName((item["resource"] as? JsonObject)?.get("uri"))
                else -> item["uri"]?.stringValue()
            }
        }.joinToString("\n")
        if (names.isBlank() || !confirm("Download", names)) {
            // MCPApp.svelte intentionally resolves this request with isError;
            // tool/message cancellation instead throws a JSON-RPC error.
            return buildJsonObject { put("isError", true) }
        }
        for (raw in contents) {
            val item = raw as? JsonObject ?: continue
            when (item["type"]?.stringValue()) {
                "resource" -> {
                    val resource = item["resource"] as? JsonObject
                    if (resource != null) onSaveResource(resource)
                }
                "resource_link" -> {
                    val uri = item["uri"]?.stringValue()
                        ?: throw McpAppRequestException("Invalid resource link", -32602)
                    if (uri.startsWith("http://", true) || uri.startsWith("https://", true)) {
                        validateHttpUrl(uri)
                        onOpenLink(uri)
                    } else {
                        val result = rpc("resources/read", buildJsonObject { put("uri", uri) })
                        for (resource in (result["contents"] as? JsonArray).orEmpty()) {
                            if (resource is JsonObject) onSaveResource(resource)
                        }
                    }
                }
                else -> Unit
            }
        }
        return JsonObject(emptyMap())
    }

    private fun emitNotification(method: String, params: JsonObject) {
        emit(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("method", method)
                put("params", params)
            },
        )
    }

    private fun emitRequest(id: JsonElement, method: String, params: JsonObject) {
        emit(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", method)
                put("params", params)
            },
        )
    }

    private fun emitResponse(id: JsonElement, result: JsonObject) {
        emit(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("result", result)
            },
        )
    }

    private fun emitError(id: JsonElement, code: Int, message: String) {
        emit(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                putJsonObject("error") {
                    put("code", code)
                    put("message", message)
                }
            },
        )
    }

    private fun emit(message: JsonObject) {
        if (!closed) hostMessageSink?.invoke(message.toString())
    }

    private fun finishClose() {
        if (closed) return
        closed = true
        pendingTeardownId = null
        lifecycle.cancel()
        onClosed()
    }

    private class McpAppCancelled(message: String) : Exception(message)

    private companion object {
        const val LATEST_PROTOCOL_VERSION = "2026-01-26"
        const val TEARDOWN_TIMEOUT_MS = 1000L
    }
}

private fun JsonObject.string(name: String): String? = this[name]?.stringValue()
private fun JsonElement?.stringValue(): String? =
    (this as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonElement?.floatValue(): Float? =
    (this as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toFloatOrNull()

internal class McpAppRequestException(message: String, val code: Int) : Exception(message)

/** Validate the same external-link boundary as MCPApp.svelte. */
internal fun validateHttpUrl(raw: String) {
    val uri = runCatching { java.net.URI(raw) }.getOrElse {
        throw McpAppRequestException("Invalid link", -32602)
    }
    val scheme = uri.scheme?.lowercase()
    if (scheme !in setOf("http", "https") || uri.isOpaque || uri.userInfo != null || uri.host.isNullOrBlank()) {
        throw McpAppRequestException("Invalid link", -32602)
    }
}

/** Last URI segment, decoded and reduced to a safe local filename. */
internal fun resourceName(uri: JsonElement?): String? {
    val raw = uri?.stringValue() ?: return null
    val name = raw.substringBefore('?').substringBefore('#').substringAfterLast('/')
        .ifBlank { "download" }
    // URLDecoder treats '+' as a space; decodeURIComponent does not. Protect
    // the plus first, then take the decoded leaf so an encoded slash cannot
    // become a path traversal in the download directory.
    val decoded = runCatching {
        java.net.URLDecoder.decode(name.replace("+", "%2B"), "UTF-8")
    }.getOrDefault(name)
    val leaf = decoded.substringAfterLast('/').substringAfterLast('\\')
    val safe = leaf.replace(Regex("[^A-Za-z0-9._+-]"), "_").trim('.')
    return safe.ifBlank { "download" }
}
