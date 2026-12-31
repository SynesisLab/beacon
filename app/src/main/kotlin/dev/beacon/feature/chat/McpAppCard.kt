package dev.beacon.feature.chat

import android.content.Context
import android.content.Intent
import android.os.Environment
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.beacon.core.api.InstanceSource
import dev.beacon.core.api.McpAppApi
import dev.beacon.core.api.McpAppUiResource
import dev.beacon.core.render.CardKind
import dev.beacon.core.render.ChatPart
import dev.beacon.core.render.SandboxLevel
import dev.beacon.ui.theme.LocalBeaconDark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import java.io.File
import java.util.Base64
import kotlin.coroutines.resume

/** Loads and hosts one server-provided MCP app document. */
@Composable
internal fun McpAppCard(
    part: ChatPart.McpApp,
    client: OkHttpClient?,
    instanceUrl: String?,
    iframeCsp: String? = null,
    onSendPrompt: (String) -> Unit = {},
) {
    val api = remember(client, instanceUrl) {
        if (client == null || instanceUrl == null) null else McpAppApi(
            client = client,
            json = Json {
                ignoreUnknownKeys = true
                explicitNulls = false
            },
            source = InstanceSource { instanceUrl },
        )
    }
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val dark = LocalBeaconDark.current
    var resource by remember(part.id) { mutableStateOf<McpAppUiResource?>(null) }
    var error by remember(part.id) { mutableStateOf<String?>(null) }
    var status by remember(part.id) { mutableStateOf<String?>(null) }
    var loading by remember(part.id) { mutableStateOf(api != null) }
    var confirmation by remember(part.id) { mutableStateOf<McpAppConfirmation?>(null) }

    LaunchedEffect(part.id, api) {
        if (api == null) {
            loading = false
            return@LaunchedEffect
        }
        loading = true
        resource = null
        error = null
        status = null
        try {
            resource = api.uiResource(part.serverId, part.toolName, part.binding)
        } catch (e: Exception) {
            error = e.message ?: "MCP app could not be loaded"
        } finally {
            loading = false
        }
    }

    val loaded = resource
    var bridgeClosed by remember(part.id, loaded, api) { mutableStateOf(false) }
    val bridge = remember(part.id, loaded, api) {
        val currentApi = api
        val currentResource = loaded
        if (currentApi == null || currentResource == null) {
            null
        } else {
            val initialContext = mcpHostContext(
                tool = currentResource.tool,
                dark = dark,
                // WebView CSS pixels and size-changed widths use the same
                // density-independent coordinate space as screenWidthDp.
                width = configuration.screenWidthDp.coerceAtLeast(320),
            )
            McpAppBridge(
                part = part,
                tool = currentResource.tool,
                sandboxCsp = currentResource.ui["csp"] as? JsonObject ?: JsonObject(emptyMap()),
                rpc = { method, params ->
                    currentApi.rpcRaw(part.serverId, part.toolName, part.binding, method, params)
                },
                hostInfo = buildJsonObject {
                    put("name", "Beacon")
                    put("version", dev.beacon.BuildConfig.VERSION_NAME)
                },
                initialHostContext = initialContext,
                confirm = { title, message ->
                    withContext(Dispatchers.Main) {
                        if (confirmation != null) {
                            throw McpAppRequestException("Confirmation already pending", -32000)
                        }
                        suspendCancellableCoroutine { continuation ->
                            lateinit var current: McpAppConfirmation
                            current = McpAppConfirmation(title, message) { accepted ->
                                if (confirmation === current) confirmation = null
                                if (continuation.isActive) continuation.resume(accepted)
                            }
                            confirmation = current
                            continuation.invokeOnCancellation {
                                if (confirmation === current) confirmation = null
                            }
                        }
                    }
                },
                onPrompt = onSendPrompt,
                onOpenLink = { url ->
                    runCatching {
                        context.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
                    }
                },
                onSaveResource = { item ->
                    withContext(Dispatchers.IO) { saveMcpAppResource(context, item) }
                },
                onError = { message -> status = message },
                onInitialized = { status = null },
                onClosed = { bridgeClosed = true },
            )
        }
    }

    // This effect is outside HtmlCardPane's density key. Recreating a WebView
    // for a new display must not close the app's JSON-RPC session.
    DisposableEffect(bridge) {
        onDispose { bridge?.teardown() }
    }

    LaunchedEffect(bridge, dark) {
        bridge?.updateTheme(dark)
        if (bridge != null) {
            delay(30_000L)
            if (!bridge.isInitialized && !bridge.isClosed) {
                status = "App did not initialize"
                bridge.close()
            }
        }
    }

    val httpClient = client
    if (loaded != null && httpClient != null && !bridgeClosed) {
        val card = remember(part.id, loaded) {
            ChatPart.HtmlCard(
                id = part.id,
                html = McpAppDocument.build(loaded.html, loaded.csp, loaded.additional_csp),
                title = part.toolName,
                kind = CardKind.Embed,
                sandboxLevel = SandboxLevel.MEDIA,
                minHeightDp = 300,
            )
        }
        Column(Modifier.fillMaxWidth()) {
            if (status != null) {
                Text(
                    status.orEmpty(),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            HtmlCardPane(
                card = card,
                client = httpClient,
                // MCPApp.svelte uses the resource's own two CSP directives,
                // not the admin artifact iframe policy.
                instanceUrl = instanceUrl,
                iframeCsp = null,
                mcpBridge = bridge,
            )
        }
    } else {
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(16.dp)) {
                Text(
                    "MCP app · ${part.toolName}",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    part.serverId,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                when {
                    loading -> CircularProgressIndicator(Modifier.align(androidx.compose.ui.Alignment.CenterHorizontally))
                    error != null -> Text(error.orEmpty(), style = MaterialTheme.typography.bodySmall)
                    status != null -> Text(status.orEmpty(), style = MaterialTheme.typography.bodySmall)
                    bridgeClosed -> Text("App closed", style = MaterialTheme.typography.bodySmall)
                    else -> Text(
                        "Interactive app preview is unavailable without a shared HTTP client.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }

    confirmation?.let { current ->
        AlertDialog(
            onDismissRequest = { current.resolve(false) },
            title = { Text(current.title) },
            text = { Text(current.message) },
            confirmButton = {
                Button(onClick = { current.resolve(true) }) { Text("Confirm") }
            },
            dismissButton = {
                TextButton(onClick = { current.resolve(false) }) { Text("Cancel") }
            },
        )
    }
}

private data class McpAppConfirmation(
    val title: String,
    val message: String,
    val resolve: (Boolean) -> Unit,
)

private fun mcpHostContext(tool: JsonObject, dark: Boolean, width: Int): JsonObject = buildJsonObject {
    put("theme", if (dark) "dark" else "light")
    put("platform", "mobile")
    put("displayMode", "inline")
    put("availableDisplayModes", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("inline"))))
    put("locale", java.util.Locale.getDefault().toLanguageTag())
    put("timeZone", java.util.TimeZone.getDefault().id)
    put("userAgent", "Beacon Android")
    putJsonObject("toolInfo") { put("tool", tool) }
    putJsonObject("containerDimensions") {
        put("width", width)
        put("maxHeight", 10000)
    }
    putJsonObject("deviceCapabilities") {
        put("touch", true)
        put("hover", false)
    }
}

/** Save an EmbeddedResource/TextResourceContents/BlobResourceContents object
 * into app-specific external Downloads, which needs no storage permission on
 * Beacon's minimum Android version. */
internal fun saveMcpAppResource(context: Context, resource: JsonObject) {
    val name = resourceName(resource["uri"]) ?: "download"
    val bytes = when {
        (resource["blob"] as? JsonPrimitive)?.isString == true ->
            Base64.getDecoder().decode((resource["blob"] as JsonPrimitive).content)
        (resource["text"] as? JsonPrimitive)?.isString == true ->
            (resource["text"] as JsonPrimitive).content.toByteArray(Charsets.UTF_8)
        else -> throw IllegalArgumentException("MCP resource has no text or blob content")
    }
    val directory = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir
    directory.mkdirs()
    File(directory, name).outputStream().use { it.write(bytes) }
}
