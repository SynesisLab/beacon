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

    private suspend fun url(serverId: String, path: String, query: String = ""): Request.Builder {
        val base = source.instanceUrl() ?: throw OwuiApiException(0, null, "No connected instance")
        // trimEnd: the cached prefix carries a trailing slash for the LIST
        // route; appending "/$serverId" without trimming would build the
        // SPA-fallback double slash (machines//m-1/…).
        return Request.Builder().url(joinUrl(base, "${prefix().trimEnd('/')}/$serverId/$path$query"))
    }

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
}