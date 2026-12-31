package dev.beacon.core.api

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Wire-shape tests for the verified MCP app RPC endpoint. */
class McpAppApiTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val binding = "a".repeat(64)

    private fun server(): MockWebServer = MockWebServer().apply { start() }

    private fun jsonResponse(body: String): MockResponse = MockResponse.Builder()
        .code(200)
        .addHeader("Content-Type", "application/json")
        .body(body)
        .build()

    private fun api(server: MockWebServer): McpAppApi = McpAppApi(
        client = okhttp3.OkHttpClient(),
        json = json,
        source = InstanceSource { server.url("/").toString().trimEnd('/') },
    )

    @Test
    fun uiResourcePostsExactBodyAndDecodesVerifiedResponse() = runTest {
        val server = server()
        server.enqueue(
            jsonResponse(File("src/test/fixtures/mcp/rpc_ui_resource.json").readText()),
        )
        try {
            val resource = api(server).uiResource("server one", "weather", binding)
            val request = server.takeRequest()

            assertEquals("POST", request.method)
            assertEquals(
                "/api/v1/tools/id/server%3Amcp%3Aserver%20one/mcp/app/rpc",
                request.url.encodedPath,
            )
            val body = json.parseToJsonElement(request.body!!.utf8()) as JsonObject
            assertEquals(setOf("tool_name", "binding", "method", "params"), body.keys)
            assertEquals("weather", (body["tool_name"] as JsonPrimitive).content)
            assertEquals(binding, (body["binding"] as JsonPrimitive).content)
            assertEquals("ui/resource", (body["method"] as JsonPrimitive).content)
            assertEquals(JsonObject(emptyMap()), body["params"])

            assertTrue(resource.html.contains("MCP app"))
            assertEquals("weather", (resource.tool["name"] as JsonPrimitive).content)
            assertEquals("mcp-app", (resource.ui["profile"] as JsonPrimitive).content)
            assertTrue(resource.csp.contains("default-src"))
            assertEquals("frame-src 'none'", resource.additional_csp)
        } finally {
            server.close()
        }
    }

    @Test
    fun otherRpcMethodsKeepArbitraryJsonResult() = runTest {
        val server = server()
        val expected = json.parseToJsonElement(
            File("src/test/fixtures/mcp/rpc_tool_result.json").readText(),
        ) as JsonObject
        server.enqueue(jsonResponse(expected.toString()))
        try {
            val params = buildJsonObject {
                put("name", "weather")
                put(
                    "arguments",
                    buildJsonObject {
                        put("city", "Montréal")
                    },
                )
            }
            val result = api(server).rpcRaw("server-1", "weather", binding, "tools/call", params)
            val request = server.takeRequest()
            val body = json.parseToJsonElement(request.body!!.utf8()) as JsonObject

            assertEquals(expected, result)
            assertEquals(setOf("tool_name", "binding", "method", "params"), body.keys)
            assertEquals("tools/call", (body["method"] as JsonPrimitive).content)
            assertEquals(params, body["params"])
            assertEquals(
                "/api/v1/tools/id/server%3Amcp%3Aserver-1/mcp/app/rpc",
                request.url.encodedPath,
            )
        } finally {
            server.close()
        }
    }
}
