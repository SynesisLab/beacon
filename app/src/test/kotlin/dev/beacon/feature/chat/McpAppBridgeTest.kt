package dev.beacon.feature.chat

import dev.beacon.core.render.ChatPart
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class McpAppBridgeTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val opened = mutableListOf<McpAppBridge>()

    @After
    fun closeBridges() {
        opened.forEach { it.close() }
    }

    private fun TestScope.harness(
        confirmResult: Boolean = true,
        rpcHandler: suspend (String, JsonObject) -> JsonObject = { method, params ->
            buildJsonObject {
                put("method", method)
                put("params", params)
            }
        },
    ): Harness {
        val harness = Harness(UnconfinedTestDispatcher(testScheduler), confirmResult, rpcHandler)
        opened += harness.bridge
        return harness
    }

    private inner class Harness(
        dispatcher: CoroutineDispatcher,
        confirmResult: Boolean,
        rpcHandler: suspend (String, JsonObject) -> JsonObject,
    ) {
        val messages = mutableListOf<JsonObject>()
        val rpcCalls = mutableListOf<Pair<String, JsonObject>>()
        val confirmations = mutableListOf<Pair<String, String>>()
        val prompts = mutableListOf<String>()
        val links = mutableListOf<String>()
        val saved = mutableListOf<JsonObject>()
        val heights = mutableListOf<Float>()
        val errors = mutableListOf<String>()
        var initializedCallbacks = 0

        val bridge = McpAppBridge(
            part = ChatPart.McpApp(
                id = "mcp-app-test",
                serverId = "server-1",
                toolName = "weather",
                binding = "a".repeat(64),
                arguments = buildJsonObject { put("city", "Montréal") },
                result = json.parseToJsonElement(
                    File("src/test/fixtures/mcp/rpc_tool_result.json").readText(),
                ),
            ),
            tool = buildJsonObject { put("name", "weather") },
            sandboxCsp = buildJsonObject {
                put("resourceDomains", JsonArray(listOf(JsonPrimitive("https://cdn.example.com"))))
            },
            rpc = { method, params ->
                rpcCalls += method to params
                rpcHandler(method, params)
            },
            hostInfo = buildJsonObject {
                put("name", "Beacon")
                put("version", "test")
            },
            initialHostContext = buildJsonObject {
                put("theme", "light")
                put("platform", "mobile")
                put("displayMode", "inline")
                putJsonObject("toolInfo") { put("tool", buildJsonObject { put("name", "weather") }) }
                putJsonObject("containerDimensions") {
                    put("width", 412)
                    put("maxHeight", 10000)
                }
            },
            confirm = { title, message ->
                confirmations += title to message
                confirmResult
            },
            onPrompt = { prompts += it },
            onOpenLink = { links += it },
            onSaveResource = { saved += it },
            onError = { errors += it },
            onInitialized = { initializedCallbacks++ },
            dispatcher = dispatcher,
        ).also { bridge ->
            bridge.hostMessageSink = { raw -> messages += json.parseToJsonElement(raw) as JsonObject }
            bridge.heightSink = { heights += it }
        }
    }

    private fun request(
        method: String,
        id: JsonElement = JsonPrimitive(1),
        params: JsonObject = JsonObject(emptyMap()),
    ): String = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", method)
        put("params", params)
    }.toString()

    private fun notification(method: String, params: JsonObject = JsonObject(emptyMap())): String =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
            put("params", params)
        }.toString()

    private fun Harness.last(): JsonObject = messages.last()

    @Test
    fun initializeAndInitializedSendVerifiedHandshakeAndToolPayload() = runTest {
        val h = harness()
        h.bridge.receive(
            request(
                "ui/initialize",
                params = buildJsonObject {
                    put("protocolVersion", "2026-01-26")
                    putJsonObject("appInfo") {
                        put("name", "fixture-app")
                        put("version", "1")
                    }
                    putJsonObject("appCapabilities") { }
                },
            ),
        )

        val initialized = h.last()
        assertEquals(JsonPrimitive(1), initialized["id"])
        val result = initialized["result"] as JsonObject
        assertEquals("2026-01-26", (result["protocolVersion"] as JsonPrimitive).content)
        val capabilities = result["hostCapabilities"] as JsonObject
        assertEquals(
            setOf("openLinks", "downloadFile", "message", "serverTools", "serverResources", "sandbox"),
            capabilities.keys,
        )
        assertEquals("mobile", ((result["hostContext"] as JsonObject)["platform"] as JsonPrimitive).content)

        h.bridge.receive(notification("ui/notifications/initialized"))
        assertEquals(1, h.initializedCallbacks)
        assertEquals("ui/notifications/tool-input", h.messages[1]["method"]?.let { (it as JsonPrimitive).content })
        assertEquals(
            "Montréal",
            (((h.messages[1]["params"] as JsonObject)["arguments"] as JsonObject)["city"] as JsonPrimitive).content,
        )
        assertEquals("ui/notifications/tool-result", h.messages[2]["method"]?.let { (it as JsonPrimitive).content })
        assertEquals(
            json.parseToJsonElement(File("src/test/fixtures/mcp/rpc_tool_result.json").readText()),
            h.messages[2]["params"],
        )
    }

    @Test
    fun toolCallCancellationAndApprovalUseOriginalJsonRpcRequest() = runTest {
        val h = harness(confirmResult = false)
        val params = buildJsonObject {
            put("name", "forecast")
            putJsonObject("arguments") { put("city", "Montréal") }
        }
        h.bridge.receive(request("tools/call", params = params))
        assertTrue(h.rpcCalls.isEmpty())
        assertEquals("Tool call", h.confirmations.single().first)
        assertTrue(h.confirmations.single().second.contains("server-1: forecast"))
        assertEquals(-32000, ((h.last()["error"] as JsonObject)["code"] as JsonPrimitive).content.toInt())

        val approved = harness(confirmResult = true)
        approved.bridge.receive(request("tools/call", id = JsonPrimitive(2), params = params))
        assertEquals("tools/call" to params, approved.rpcCalls.single())
        assertEquals("tools/call", (approved.last()["result"] as JsonObject)["method"]?.let { (it as JsonPrimitive).content })
    }

    @Test
    fun resourceMethodsForwardOnlyServerSupportedShapes() = runTest {
        val h = harness()
        h.bridge.receive(
            request("resources/read", params = buildJsonObject { put("uri", "file:///tmp/weather.txt") }),
        )
        h.bridge.receive(
            request("resources/list", id = JsonPrimitive(2), params = buildJsonObject { put("cursor", "next") }),
        )
        h.bridge.receive(request("prompts/list", id = JsonPrimitive(3)))

        assertEquals("resources/read" to buildJsonObject { put("uri", "file:///tmp/weather.txt") }, h.rpcCalls[0])
        assertEquals("resources/list" to buildJsonObject { put("cursor", "next") }, h.rpcCalls[1])
        assertEquals(2, h.rpcCalls.size)
        assertEquals(-32601, ((h.last()["error"] as JsonObject)["code"] as JsonPrimitive).content.toInt())
    }

    @Test
    fun appMessageRequiresConfirmationAndSendsOnlyTextBlocks() = runTest {
        val cancelled = harness(confirmResult = false)
        val params = buildJsonObject {
            put("role", "user")
            put(
                "content",
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put("type", "text")
                            put("text", "First")
                        },
                        buildJsonObject {
                            put("type", "text")
                            put("text", "Second")
                        },
                        buildJsonObject { put("type", "image"); put("data", "ignored") },
                    ),
                ),
            )
        }
        cancelled.bridge.receive(request("ui/message", params = params))
        assertTrue(cancelled.prompts.isEmpty())
        assertEquals("Confirm Prompt from Embed", cancelled.confirmations.single().first)

        val accepted = harness(confirmResult = true)
        accepted.bridge.receive(request("ui/message", params = params))
        assertEquals(listOf("First\n\nSecond"), accepted.prompts)
        assertEquals(JsonObject(emptyMap()), accepted.last()["result"])
    }

    @Test
    fun downloadConfirmationSavesEmbeddedAndReadsLinkedResources() = runTest {
        val h = harness(
            rpcHandler = { method, params ->
                assertEquals("resources/read", method)
                buildJsonObject {
                    put(
                        "contents",
                        JsonArray(
                            listOf(
                                buildJsonObject {
                                    put("uri", "file:///tmp/linked.txt")
                                    put("mimeType", "text/plain")
                                    put("text", "linked body")
                                },
                            ),
                        ),
                    )
                }
            },
        )
        val contents = JsonArray(
            listOf(
                buildJsonObject {
                    put("type", "resource")
                    putJsonObject("resource") {
                        put("uri", "file:///tmp/embedded.txt")
                        put("text", "embedded body")
                    }
                },
                buildJsonObject {
                    put("type", "resource_link")
                    put("uri", "file:///tmp/linked.txt")
                },
            ),
        )
        h.bridge.receive(
            request("ui/download-file", params = buildJsonObject { put("contents", contents) }),
        )

        assertEquals("Download", h.confirmations.single().first)
        assertEquals(listOf("file:///tmp/embedded.txt", "file:///tmp/linked.txt"), h.saved.map { it["uri"]?.let { raw -> (raw as JsonPrimitive).content } })
        assertEquals("resources/read", h.rpcCalls.single().first)
        assertEquals(JsonObject(emptyMap()), h.last()["result"])
    }

    @Test
    fun downloadCancellationReturnsErrorWithoutSaving() = runTest {
        val h = harness(confirmResult = false)
        h.bridge.receive(
            request(
                "ui/download-file",
                params = buildJsonObject {
                    put(
                        "contents",
                        JsonArray(
                            listOf(
                                buildJsonObject {
                                    put("type", "resource_link")
                                    put("uri", "https://example.com/report.txt")
                                },
                            ),
                        ),
                    )
                },
            ),
        )
        assertEquals("true", (h.last()["result"] as JsonObject)["isError"]?.let { (it as JsonPrimitive).content })
        assertTrue(h.saved.isEmpty())
        assertTrue(h.links.isEmpty())
    }

    @Test
    fun externalLinksRejectCredentialsAndNonHttpSchemes() = runTest {
        val h = harness()
        h.bridge.receive(request("ui/open-link", params = buildJsonObject { put("url", "https://user:pass@example.com") }))
        h.bridge.receive(request("ui/open-link", id = JsonPrimitive(2), params = buildJsonObject { put("url", "file:///tmp/a") }))
        h.bridge.receive(request("ui/open-link", id = JsonPrimitive(3), params = buildJsonObject { put("url", "https://example.com/a") }))

        assertEquals(listOf("https://example.com/a"), h.links)
        assertEquals(2, h.messages.count { it["error"] != null })
    }

    @Test
    fun sizeAndThemeChangesUpdateHeightAndHostContext() = runTest {
        val h = harness()
        h.bridge.receive(notification("ui/notifications/initialized"))
        h.messages.clear()
        h.bridge.receive(
            notification(
                "ui/notifications/size-changed",
                buildJsonObject {
                    put("width", 500)
                    put("height", 450)
                },
            ),
        )
        assertEquals(listOf(450f), h.heights)
        assertEquals("ui/notifications/host-context-changed", h.last()["method"]?.let { (it as JsonPrimitive).content })
        val dimensions = ((h.last()["params"] as JsonObject)["containerDimensions"] as JsonObject)
        assertEquals(500.0f, (dimensions["width"] as JsonPrimitive).content.toFloat())

        h.bridge.updateTheme(true)
        assertEquals("dark", (((h.last()["params"] as JsonObject)["theme"] as JsonPrimitive).content))
    }

    @Test
    fun teardownRequestCanBeAcknowledged() = runTest {
        val h = harness()
        h.bridge.receive(notification("ui/notifications/initialized"))
        h.messages.clear()
        h.bridge.teardown()
        val teardown = h.last()
        assertEquals("ui/resource-teardown", teardown["method"]?.let { (it as JsonPrimitive).content })
        val id = teardown["id"]!!
        h.bridge.receive(
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                putJsonObject("result") { }
            }.toString(),
        )
        assertTrue(h.bridge.isClosed)
    }

    @Test
    fun documentAdapterRunsBeforeResourceCsp() {
        val document = McpAppDocument.build(
            "<html><head><title>App</title></head><body><script>window.app=true</script></body></html>",
            "default-src 'none'",
            "frame-src 'none'",
        )
        assertTrue(document.indexOf("__beaconMcpAppBridge") < document.indexOf("Content-Security-Policy"))
        assertTrue(document.contains("window.app=true"))
        assertEquals(2, Regex("Content-Security-Policy").findAll(document).count())
    }

    @Test
    fun fragmentDocumentKeepsDoctypeBeforeCspAndAdapter() {
        val document = McpAppDocument.build("<h1>Fragment</h1>", "default-src 'none'", "frame-src 'none'")
        assertTrue(document.startsWith("<!doctype html>"))
        assertTrue(document.indexOf("__beaconMcpAppBridge") < document.indexOf("Content-Security-Policy"))
        assertTrue(document.contains("<body><h1>Fragment</h1></body>"))
    }

    @Test
    fun opaqueUrlsAreRejectedAndPlusIsPreservedInResourceNames() {
        assertThrows(McpAppRequestException::class.java) { validateHttpUrl("http:example.com") }
        assertThrows(McpAppRequestException::class.java) { validateHttpUrl("http:///path") }
        assertEquals("my+file.txt", resourceName(JsonPrimitive("file:///tmp/my+file.txt")))
    }

    @Test
    fun resourceNamesAreDecodedAndCannotEscapeDownloadDirectory() {
        assertEquals("report_final.txt", resourceName(JsonPrimitive("file:///tmp/report%20final.txt")))
        assertEquals("report_final.txt", resourceName(JsonPrimitive("file:///tmp/..%2Freport final.txt")))
        assertEquals("download", resourceName(JsonPrimitive("file:///")))
    }
}
