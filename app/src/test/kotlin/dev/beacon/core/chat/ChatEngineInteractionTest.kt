package dev.beacon.core.chat

import dev.beacon.core.api.ChatsApi
import dev.beacon.core.api.InstanceSource
import dev.beacon.core.api.OwuiApi
import dev.beacon.core.network.socket.ChatSocket
import dev.beacon.core.network.socket.SocketEnvelope
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatEngineInteractionTest {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        encodeDefaults = true
    }
    private lateinit var server: MockWebServer

    @Before
    fun start() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun stop() = server.close()

    private class FakeSocket : ChatSocket {
        val flow = MutableSharedFlow<SocketEnvelope>(replay = 8, extraBufferCapacity = 8)
        override suspend fun ensureConnected(timeoutMs: Long): Boolean = true
        override fun sessionId(): String? = "socket-1"
        override val events: SharedFlow<SocketEnvelope> = flow
    }

    private fun engine(socket: FakeSocket): ChatEngine {
        val root = server.url("/").toString().trimEnd('/')
        val client = OkHttpClient()
        return ChatEngine(
            api = OwuiApi(client, json, InstanceSource { root }),
            store = InMemoryChatStore(),
            json = json,
            appContext = null,
            socket = socket,
        )
    }

    private fun interactiveEnvelope(
        type: String,
        payload: kotlinx.serialization.json.JsonObject,
        ack: io.socket.client.Ack? = null,
    ) = SocketEnvelope(
        chatId = "chat-1",
        messageId = "message-1",
        data = buildJsonObject {
            put("type", type)
            put("data", payload)
        },
        ack = ack,
    )

    @Test
    fun liveAskUserUsesNestedPayloadAndOnlyAnswersItsAck() = runBlocking {
        val socket = FakeSocket()
        val engine = engine(socket)
        engine.load(null)
        val ackCalls = mutableListOf<List<Any?>>()
        val ack = object : io.socket.client.Ack {
            override fun call(vararg args: Any?) {
                ackCalls.add(args.toList())
            }
        }
        socket.flow.emit(
            interactiveEnvelope(
                "request:user_input",
                buildJsonObject {
                    put("interaction_id", "ask-1")
                    put("allow_other", false)
                    put("timeout_ms", 60_000)
                    put(
                        "questions",
                        kotlinx.serialization.json.JsonArray(
                            listOf(
                                buildJsonObject {
                                    put("id", "q1")
                                    put("header", "Choose")
                                    put("question", "Which file?")
                                    put(
                                        "options",
                                        kotlinx.serialization.json.JsonArray(
                                            listOf(
                                                buildJsonObject {
                                                    put("label", "a.txt")
                                                    put("description", "First")
                                                },
                                                buildJsonObject {
                                                    put("label", "b.txt")
                                                    put("description", "Second")
                                                },
                                            ),
                                        ),
                                    )
                                },
                            ),
                        ),
                    )
                },
                ack,
            ),
        )
        val prompt = withTimeout(5_000) {
            while (engine.inputPrompt.value == null) delay(10)
            engine.inputPrompt.value!!
        }
        assertEquals("Which file?", prompt.questions.single().question)
        assertEquals(60_000L, prompt.timeoutMs)
        assertEquals("ask-1", prompt.interactionId)

        engine.answerInput(mapOf("q1" to "a.txt"))
        assertEquals(1, ackCalls.size)
        val reply = ackCalls.single().single() as org.json.JSONObject
        assertEquals("a.txt", reply.getJSONObject("answers").getString("q1"))
        assertEquals(null, engine.inputPrompt.value)
    }

    @Test
    fun socketToolConfirmationQueuesAndResolvesBoolean() = runBlocking {
        val socket = FakeSocket()
        val engine = engine(socket)
        engine.load(null)
        val ack = mockk<io.socket.client.Ack>(relaxed = true)
        socket.flow.emit(
            interactiveEnvelope(
                "confirmation",
                buildJsonObject {
                    put("interaction_id", "confirm-1")
                    put("tool_call", buildJsonObject {
                        put("id", "call-1")
                        put("name", "read_file")
                        put("arguments", buildJsonObject { put("path", "/tmp/a") })
                    })
                },
                ack,
            ),
        )
        val request = withTimeout(5_000) {
            while (engine.hostInteractions.value.isEmpty()) delay(10)
            engine.hostInteractions.value.single()
        }
        assertEquals("read_file", (request.toolCall?.get("name") as JsonPrimitive).content)
        engine.resolveHostInteraction(request.id, JsonPrimitive(true))
        verify { ack.call(true) }
        assertTrue(engine.hostInteractions.value.isEmpty())
    }
}
