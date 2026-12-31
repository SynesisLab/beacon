package dev.beacon.core.api

import android.net.Uri
import dev.beacon.core.network.await
import dev.beacon.core.network.decodeJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import javax.inject.Inject
import javax.inject.Singleton

/** A machine (formerly "terminal server"). v0.14.0 rows carry template/scope/
 *  config beyond the old shape (routers/machines.py:545-557):
 *  `{id, url, name, template_id?, scope?, config:{chat_uploads}}`. `url` is
 *  "" for OWNED (managed/local) machines — never assume a direct URL. */
@Serializable
data class Machine(
    val id: String,
    val url: String = "",
    val name: String = "",
    val template_id: String? = null,
    val scope: String? = null,
    val config: JsonObject? = null,
)

/** MachineFileEntry (machine-server upstream; src/lib/apis/machines/index.ts):
 *  {name, type:'file'|'directory', size?, modified?, writable?} — NO path
 *  field; the client composes full paths from the cwd (web does the same).
 *  `modified` is a FRACTIONAL epoch-seconds float on the live server
 *  (1777343786.2236419, device round 2026-11-03) → Double? + truncate. */
@Serializable
data class MachineFileEntry(
    val name: String,
    val type: String = "file",
    val size: Long? = null,
    val modified: Double? = null,
    val created: Double? = null,
    val writable: Boolean? = null,
) {
    val isDirectory: Boolean get() = type == "directory"
}

@Serializable
data class MachinePort(val port: Int, val pid: Int? = null, val process: String? = null)

/** A read: decoded text ({content: …}) or raw bytes with a mime type. */
sealed interface MachineRead {
    data class Text(val text: String) : MachineRead
    data class Raw(val bytes: ByteArray, val mime: String) : MachineRead
}

/**
 * B17 desktop capabilities — GET {prefix}/{id}/desktop (machines.py catch-all
 * proxy → upstream machine server; Desktop.svelte reads {transport?, audio?,
 * clipboard?, cursor?}). `transport` picks the wire: "vnc" (default) = RFB over
 * the /desktop/stream socket, "frames" = JPEG/H.264 frame packets. The booleans
 * follow the web's null-tolerant reads: clipboardAvailable = (clipboard !==
 * false), audioAvailable = (audio === true), hideCursor = (cursor === true).
 */
@Serializable
data class DesktopInfo(
    val transport: String? = null,
    val audio: Boolean? = null,
    val clipboard: Boolean? = null,
    val cursor: Boolean? = null,
) {
    val transportOrDefault: String get() = transport ?: "vnc"
    val clipboardAvailable: Boolean get() = clipboard != false
    val audioAvailable: Boolean get() = audio == true
    val hideCursor: Boolean get() = cursor == true
}

/**
 * Per-machine feature flags — GET {prefix}/{id}/api/config → {features:{…}}
 * (src/lib/apis/machines/index.ts:113-133, Tabs.svelte:1880-1891). Missing flags
 * mean UNSUPPORTED (never probe a new endpoint on an older server): desktop and
 * browser are shown only when the flag is === true; terminal defaults to
 * enabled (result.features?.terminal !== false).
 */
@Serializable
data class MachineFeatureFlags(
    val agents: Boolean? = null,
    val terminal: Boolean? = null,
    val browser: Boolean? = null,
    val desktop: Boolean? = null,
    val git: Boolean? = null,
    val events: Boolean? = null,
) {
    val terminalSupported: Boolean get() = terminal != false
    val desktopSupported: Boolean get() = desktop == true
    val browserSupported: Boolean get() = browser == true

    companion object {
        /**
         * The probe-FAILURE value (Tabs.svelte:1881-1884 resets supportsMachine/
         * Desktop/Browser/Git to false before the request, and the catch leaves
         * them false): EVERY interactive entry hides — files stay available.
         * `terminal = false` encodes "hidden" because terminalSupported is
         * `!= false` (the missing-flag default must stay TRUE for old servers).
         */
        fun unsupported(): MachineFeatureFlags = MachineFeatureFlags(terminal = false)
    }
}

/**
 * A browser session row — POST/PATCH/GET {prefix}/{id}/browser/sessions[/{sid}]
 * (src/lib/apis/machines/browser.ts:5-45). `mode` is "proxy" (server-rendered
 * page, ridden in a sandboxed frame) or "chrome" (live Chrome over a WS view).
 * `chrome_available` tells the client whether mode may be switched to chrome.
 */
@Serializable
data class BrowserSession(
    val id: String,
    val token: String,
    val url: String = "",
    val title: String = "",
    val mode: String = "proxy",
    val chrome_available: Boolean = false,
)

/** Open Terminal session row returned by POST {prefix}/{id}/api/terminals. */
@Serializable
data class TerminalSession(val id: String)

/**
 * Machine FILES surface — server parity, original implementation (GPL:
 * behavior read as spec, code ours).
 *
 * v0.14.0 moved the router from `/api/v1/terminals/` to `/api/v1/machines/`
 * (main.py:835; the old prefix is NOT mounted — it falls into the SPA history
 * fallback and answers 200 HTML). Pre-0.14 servers speak the old prefix only.
 * [prefix] probes ONCE by Content-Type (never by status alone — the wrong
 * prefix still answers 200) and caches the winner for the process lifetime.
 *
 * Behind the prefix, every files/ verb (list, read, view, upload, …) rides the
 * catch-all proxy (machines.py:589 `/{server_id}/{path:path}`) with shapes
 * UNCHANGED from the old terminals router (docs/protocol-notes.md §Terminal
 * proxy correction).
 */
@Singleton
class MachinesApi @Inject constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val source: InstanceSource,
) {
    private val jsonBody = "application/json; charset=utf-8".toMediaTypeOrNull()

    /** Probed once: "/api/v1/machines/" (v0.14.0+) or "/api/v1/terminals/". */
    @Volatile
    private var resolvedPrefix: String? = null

    private suspend fun prefix(): String = withContext(Dispatchers.IO) {
        resolvedPrefix?.let { return@withContext it }
        val base = source.instanceUrl() ?: throw OwuiApiException(0, null, "No connected instance")
        // New name first; a server that doesn't mount it answers 200 HTML via
        // the SPA fallback (device evidence 2026-11-03), so probe by Content-Type.
        for (candidate in listOf("/api/v1/machines/", "/api/v1/terminals/")) {
            val response = client.newCall(Request.Builder().url(joinUrl(base, candidate)).get().build())
                .await()
            response.use { r ->
                val contentType = r.header("Content-Type").orEmpty()
                if (r.isSuccessful && contentType.contains("application/json")) {
                    resolvedPrefix = candidate
                    return@withContext candidate
                }
            }
        }
        throw OwuiApiException(
            0, null,
            "Neither /api/v1/machines/ nor /api/v1/terminals/ is served by this instance",
        )
    }

    private suspend fun machineUrl(serverId: String, path: String, query: String = ""): String {
        val base = source.instanceUrl() ?: throw OwuiApiException(0, null, "No connected instance")
        // trimEnd: the cached prefix carries a trailing slash for the LIST
        // route; appending "/$serverId" without trimming would build the
        // SPA-fallback double slash (machines//m-1/…). The id is escaped so
        // ids with spaces/slashes stay single-segment (m%201, not m 1).
        return joinUrl(base, "${prefix().trimEnd('/')}/${escape(serverId)}/$path$query")
    }

    private suspend fun url(serverId: String, path: String, query: String = ""): Request.Builder =
        Request.Builder().url(machineUrl(serverId, path, query))

    /** Path/query segment escape. URLEncoder-based (NOT android.net.Uri) so
     * plain-JVM API tests exercise these calls without the Android stub.
     * '+' → '%20' keeps space escaping percent-style (URI, not form). */
    internal fun escape(segment: String): String =
        java.net.URLEncoder.encode(segment, "UTF-8").replace("+", "%20")

    suspend fun servers(): List<Machine> = withContext(Dispatchers.IO) {
        // The "/" route ONLY: a bare prefix builds /api/v1/machines// — the
        // double slash misses the router, falls into the SPA history-fallback,
        // and a 200 HTML page masked as a decode error (2026-11-03 device log).
        val p = prefix()
        val base = source.instanceUrl() ?: throw OwuiApiException(0, null, "No connected instance")
        client.newCall(Request.Builder().url(joinUrl(base, p)).get().build())
            .await().decodeJson(
                ListSerializer(Machine.serializer()), json,
            )
    }

    suspend fun cwd(serverId: String): String? = withContext(Dispatchers.IO) {
        client.newCall(url(serverId, "files/cwd").get().build()).await().use { r ->
            if (!r.isSuccessful) return@withContext null
            (json.parseToJsonElement(r.body?.string().orEmpty()) as? JsonObject)
                ?.get("cwd")?.let { (it as? JsonPrimitive)?.content }
        }
    }

    suspend fun setCwd(serverId: String, path: String) = withContext(Dispatchers.IO) {
        client.newCall(
            url(serverId, "files/cwd")
                .post(json.encodeToString(JsonObject.serializer(), buildJsonObject { put("path", path) }).toRequestBody(jsonBody))
                .build(),
        ).await().use { }
    }

    suspend fun list(serverId: String, directory: String): List<MachineFileEntry> = withContext(Dispatchers.IO) {
        client.newCall(url(serverId, "files/list", "?directory=" + Uri.encode(directory)).get().build())
            .await().use { r ->
                if (!r.isSuccessful) return@withContext emptyList()
                val obj = json.parseToJsonElement(r.body?.string().orEmpty()) as? JsonObject
                    ?: return@withContext emptyList()
                val items = (obj["items"] ?: obj["entries"]) as? kotlinx.serialization.json.JsonArray
                    ?: return@withContext emptyList()
                json.decodeFromJsonElement(ListSerializer(MachineFileEntry.serializer()), items)
            }
    }

    suspend fun read(serverId: String, path: String): MachineRead? = withContext(Dispatchers.IO) {
        client.newCall(url(serverId, "files/read", "?path=" + Uri.encode(path)).get().build()).await().use { r ->
            if (!r.isSuccessful) return@withContext null
            val mime = r.header("Content-Type") ?: "application/octet-stream"
            if (mime.contains("application/json")) {
                val obj = json.parseToJsonElement(r.body?.string().orEmpty()) as? JsonObject
                MachineRead.Text(obj?.get("content")?.let { (it as? JsonPrimitive)?.content }.orEmpty())
            } else {
                MachineRead.Raw(r.body?.bytes() ?: ByteArray(0), mime)
            }
        }
    }

    suspend fun view(serverId: String, path: String): Pair<String, MachineRead>? = withContext(Dispatchers.IO) {
        client.newCall(url(serverId, "files/view", "?path=" + Uri.encode(path)).get().build()).await().use { r ->
            if (!r.isSuccessful) return@withContext null
            val name = Regex("filename=\"?([^\";]+)\"?").find(r.header("Content-Disposition").orEmpty())
                ?.groupValues?.get(1) ?: path.substringAfterLast('/')
            name to MachineRead.Raw(r.body?.bytes() ?: ByteArray(0), r.header("Content-Type") ?: "application/octet-stream")
        }
    }

    suspend fun upload(serverId: String, directory: String, fileName: String, bytes: ByteArray): Boolean =
        withContext(Dispatchers.IO) {
            val multipart = okhttp3.MultipartBody.Builder().setType(okhttp3.MultipartBody.FORM)
                .addFormDataPart(
                    "file", fileName,
                    okhttp3.RequestBody.create("application/octet-stream".toMediaTypeOrNull(), bytes),
                ).build()
            // The DIRECTORY rides the QUERY (web: files/upload?directory=…,
            // index.ts:504); the multipart field is 'file'.
            client.newCall(
                url(serverId, "files/upload", "?directory=" + Uri.encode(directory))
                    .post(multipart).build(),
            ).await().use { it.isSuccessful }
        }

    suspend fun mkdir(serverId: String, path: String): Boolean = withContext(Dispatchers.IO) {
        client.newCall(
            url(serverId, "files/mkdir")
                .post(json.encodeToString(JsonObject.serializer(), buildJsonObject { put("path", path) }).toRequestBody(jsonBody))
                .build(),
        ).await().use { it.isSuccessful }
    }

    suspend fun delete(serverId: String, path: String): Boolean = withContext(Dispatchers.IO) {
        client.newCall(url(serverId, "files/delete", "?path=" + Uri.encode(path)).delete().build())
            .await().use { it.isSuccessful }
    }

    suspend fun move(serverId: String, source: String, destination: String): Boolean = withContext(Dispatchers.IO) {
        client.newCall(
            url(serverId, "files/move")
                .post(json.encodeToString(
                    JsonObject.serializer(),
                    buildJsonObject { put("source", source); put("destination", destination) },
                ).toRequestBody(jsonBody))
                .build(),
        ).await().use { it.isSuccessful }
    }

    suspend fun ports(serverId: String): List<MachinePort> = withContext(Dispatchers.IO) {
        client.newCall(url(serverId, "ports").get().build()).await().use { r ->
            if (!r.isSuccessful) return@withContext emptyList()
            val obj = json.parseToJsonElement(r.body?.string().orEmpty()) as? JsonObject
                ?: return@withContext emptyList()
            val items = obj["ports"] as? kotlinx.serialization.json.JsonArray
                ?: return@withContext emptyList()
            json.decodeFromJsonElement(ListSerializer(MachinePort.serializer()), items)
        }
    }

    // ── B17 · machine streaming (desktop/browser over the machine proxy) ────
    // The machine server is the external "open_terminal" bridge — its source
    // is NOT in the open-webui clone, so the WEB CLIENT is the definitive
    // shape spec (recorded in docs/protocol-notes.md §Machine streaming).
    // All verbs ride the catch-all proxy (machines.py:589).

    /** B17 · per-machine feature probe — GET {prefix}/{id}/api/config →
     * {features?: {agents?, terminal?, browser?, desktop?, git?, events?}}
     * (index.ts:112-133). Failure or unparseable body →
     * [MachineFeatureFlags.unsupported] (the web resets every entry to false
     * before the request and the catch leaves them false — hide, don't crash).
     * A MISSING `features` object keeps the missing-flag default (terminal
     * shown, rest hidden — Tabs.svelte:1888 reads `features?.terminal !==
     * false`); desktop/browser only show when === true. */
    suspend fun machineFeatures(serverId: String): MachineFeatureFlags = withContext(Dispatchers.IO) {
        client.newCall(url(serverId, "api/config").get().build()).await().use { r ->
            if (!r.isSuccessful) return@withContext MachineFeatureFlags.unsupported()
            val obj = runCatching { json.parseToJsonElement(r.body?.string().orEmpty()) as? JsonObject }
                .getOrNull() ?: return@withContext MachineFeatureFlags.unsupported()
            val features = obj["features"] as? JsonObject
                ?: return@withContext MachineFeatureFlags() // missing → terminal default-shown
            runCatching { json.decodeFromJsonElement(MachineFeatureFlags.serializer(), features) }
                .getOrDefault(MachineFeatureFlags.unsupported())
        }
    }

    /** B17 · desktop capabilities — GET {prefix}/{id}/desktop → {transport?,
     * audio?, clipboard?, cursor?} (Desktop.svelte reads exactly these four;
     * transport defaults to "vnc"). Unsuccessful or malformed → defaults. */
    suspend fun desktopInfo(serverId: String): DesktopInfo = withContext(Dispatchers.IO) {
        client.newCall(url(serverId, "desktop").get().build()).await().use { r ->
            if (!r.isSuccessful) return@withContext DesktopInfo()
            runCatching { json.decodeFromString(DesktopInfo.serializer(), r.body?.string().orEmpty()) }
                .getOrDefault(DesktopInfo())
        }
    }

    /** B17 · create a browser session — POST {prefix}/{id}/browser/sessions
     * {url} (browser.ts:16-29). When chrome_available and mode != "chrome"
     * the web PATCHes mode:"chrome"; on failure it PATCHes mode:"proxy" back
     * and that result wins (if the reset also fails the web throws — here
     * null). Returns the session row. */
    suspend fun createBrowserSession(machineId: String, url: String = ""): BrowserSession? =
        withContext(Dispatchers.IO) {
            val created = postBrowser(machineId, "browser/sessions", buildJsonObject { put("url", url) })
                ?: return@withContext null
            if (!created.chrome_available || created.mode == "chrome") return@withContext created
            return@withContext patchBrowser(machineId, created.id, buildJsonObject { put("mode", "chrome") })
                ?: patchBrowser(machineId, created.id, buildJsonObject { put("mode", "proxy") })
        }

    /** B17 · PATCH {prefix}/{id}/browser/sessions/{sid} {url?, title?, mode?,
     * active?, chat_id?} (browser.ts:31-44) → the updated session row. */
    suspend fun patchBrowserSession(machineId: String, sessionId: String, fields: JsonObject): BrowserSession? =
        withContext(Dispatchers.IO) { patchBrowser(machineId, sessionId, fields) }

    /** B17 · GET {prefix}/{id}/browser/sessions/{sid} (browser.ts:12-13). */
    suspend fun getBrowserSession(machineId: String, sessionId: String): BrowserSession? =
        withContext(Dispatchers.IO) {
            client.newCall(
                url(machineId, "browser/sessions/${escape(sessionId)}").get().build()
            ).await().use { r ->
                if (!r.isSuccessful) return@withContext null
                runCatching { json.decodeFromString(BrowserSession.serializer(), r.body?.string().orEmpty()) }
                    .getOrNull()
            }
        }

    /** B17 · DELETE {prefix}/{id}/browser/sessions/{sid} (browser.ts:46-49). */
    suspend fun deleteBrowserSession(machineId: String, sessionId: String): Boolean =
        withContext(Dispatchers.IO) {
            client.newCall(
                url(machineId, "browser/sessions/${escape(sessionId)}").delete().build()
            ).await().use { it.isSuccessful }
        }

    private suspend fun postBrowser(machineId: String, path: String, body: JsonObject): BrowserSession? =
        client.newCall(
            url(machineId, path).post(json.encodeToString(JsonObject.serializer(), body).toRequestBody(jsonBody)).build()
        ).await().use { r ->
            if (!r.isSuccessful) return@use null
            runCatching { json.decodeFromString(BrowserSession.serializer(), r.body?.string().orEmpty()) }
                .getOrNull()
        }

    private suspend fun patchBrowser(machineId: String, sessionId: String, body: JsonObject): BrowserSession? =
        client.newCall(
            url(machineId, "browser/sessions/${escape(sessionId)}")
                .patch(json.encodeToString(JsonObject.serializer(), body).toRequestBody(jsonBody))
                .build()
        ).await().use { r ->
            if (!r.isSuccessful) return@use null
            runCatching { json.decodeFromString(BrowserSession.serializer(), r.body?.string().orEmpty()) }
                .getOrNull()
        }

    /** Create an Open Terminal shell. The web sends POST with NO body and
     * decodes exactly the session id; do not substitute an empty JSON object.
     * (chatViewStates.ts:286-292; the catch-all proxy is machines.py:558-580). */
    suspend fun createTerminalSession(machineId: String): TerminalSession? =
        withContext(Dispatchers.IO) {
            client.newCall(
                url(machineId, "api/terminals")
                    .post(ByteArray(0).toRequestBody())
                    .build(),
            ).await().use { r ->
                if (!r.isSuccessful) return@withContext null
                runCatching {
                    json.decodeFromString(TerminalSession.serializer(), r.body?.string().orEmpty())
                }.getOrNull()
            }
        }

    /** Revalidate a shell before connecting/reconnecting, as XTerminal does. */
    suspend fun terminalSessionExists(machineId: String, sessionId: String): Boolean =
        withContext(Dispatchers.IO) {
            client.newCall(
                url(machineId, "api/terminals/${escape(sessionId)}").get().build(),
            ).await().use { it.isSuccessful }
        }

    /** DELETE {prefix}/{id}/api/terminals/{sid}; the id is one escaped segment. */
    suspend fun deleteTerminalSession(machineId: String, sessionId: String): Boolean =
        withContext(Dispatchers.IO) {
            client.newCall(
                url(machineId, "api/terminals/${escape(sessionId)}").delete().build(),
            ).await().use { it.isSuccessful }
        }

    /** B17 · ws(s) URL for a machine socket — scheme mirrors the instance
     * origin (socket.ts:44-49: https→wss, http→ws) and the path is the
     * machine base + the WS route (machines.py:884-911: events, desktop/stream,
     * desktop/audio, execute, execute/{pid}/status, api/terminals/{sid}).
     * [path] is machine-relative, e.g. "desktop/stream". */
    suspend fun machineSocketUrl(machineId: String, path: String): String =
        machineUrl(machineId, path).let { webSocketUrl(it) }

    /** Shell socket URL with the opaque session id escaped as one segment. */
    suspend fun terminalSocketUrl(machineId: String, sessionId: String): String =
        machineSocketUrl(machineId, "api/terminals/${escape(sessionId)}")

    /** B17 · browser VIEW url — {machineBase}/browser/view/{browserSid}/{token}
     * (browser.ts:50-51; machines.py:481 route /{server_id}/browser/view/{sid}/
     * {browser_token}/{kind}). Keeps the http(s) scheme (derived from the
     * instance origin): the frame-proxy iframe rides it directly and the
     * WebSocket constructor flips http→ws / https→wss (ChromeBrowser.svelte:
     * 196-198). The view WS authenticates via the URL token — NO
     * first-message auth. Append "/stream" or "/vnc" for the kind (the web
     * derives the VNC fallback by replacing the /stream suffix, ChromeBrowser.
     * svelte:65). */
    suspend fun browserViewUrl(machineId: String, session: BrowserSession): String =
        machineUrl(machineId, "browser/view/${escape(session.id)}/${escape(session.token)}")

    companion object {
        /** https→wss / http→ws, everything else unchanged (socket.ts:47-48). */
        internal fun webSocketUrl(url: String): String = when {
            url.startsWith("https://") -> "wss://" + url.substring("https://".length)
            url.startsWith("http://") -> "ws://" + url.substring("http://".length)
            else -> url
        }

        /** B17 · frame proxy URL — browserFrameUrl (browser.ts:54-59):
         * `{viewUrl}/frame/{scheme}/{encoded-host[:port]}{path}{search}{hash}`
         * with the scheme's trailing slash stripped and the authority
         * percent-encoded. A bare host gets pathname "/" (URL semantics);
         * null when the target has no scheme or no authority. */
        internal fun frameUrl(viewUrl: String, targetUrl: String): String? {
            val sep = targetUrl.indexOf("://")
            if (sep <= 0) return null
            val scheme = targetUrl.substring(0, sep)
            val rest = targetUrl.substring(sep + 3)
            val authorityEnd = rest.indexOfAny(charArrayOf('/', '?', '#'))
            val authority = if (authorityEnd < 0) rest else rest.substring(0, authorityEnd)
            if (authority.isEmpty()) return null
            var tail = if (authorityEnd < 0) "" else rest.substring(authorityEnd)
            if (!tail.startsWith("/")) tail = "/" + tail
            val encodedAuthority = java.net.URLEncoder.encode(authority, "UTF-8").replace("+", "%20")
            return "${viewUrl.trimEnd('/')}/frame/$scheme/$encodedAuthority$tail"
        }
    }
}