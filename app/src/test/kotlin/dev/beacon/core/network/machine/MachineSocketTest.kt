package dev.beacon.core.network.machine

import dev.beacon.core.data.AuthMethod
import dev.beacon.core.data.ServerSettings
import dev.beacon.core.data.SessionStore
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * B17 machine-socket wire tests (gap-analysis §B17). The auth first-message
 * shape is the contract against socket.ts:52-60 + machines.py:816-848:
 * `{...resume?, type:'auth', instance_user_id?, model_id?, token, chat_id}`
 * — resume fields ride the SAME object, token is trimmed, chat_id defaults
 * to "". The browser view (machines.py:481-500) authenticates via the URL
 * token and sends NO auth message.
 */
class MachineSocketTest {

    private fun socket(session: SessionStore = mockk(relaxed = true)): MachineSocket =
        MachineSocket(okhttp3.OkHttpClient(), session)

    @Test
    fun auth_message_minimal_shape() {
        val auth = socket().buildAuth(MachineAuth.FirstMessage(token = "jwt"))
        assertEquals("auth", (auth["type"] as JsonPrimitive).content)
        assertEquals("jwt", (auth["token"] as JsonPrimitive).content)
        assertEquals("", (auth["chat_id"] as JsonPrimitive).content)
        // Absent optionals never appear (server reads payload.get(...)).
        assertFalse(auth.containsKey("instance_user_id"))
        assertFalse(auth.containsKey("model_id"))
        assertFalse(auth.containsKey("resume"))
        assertFalse(auth.containsKey("cursor"))
    }

    @Test
    fun auth_message_carries_resume_fields() {
        val auth = socket().buildAuth(
            MachineAuth.FirstMessage(
                token = "jwt",
                chatId = "chat-9",
                instanceUserId = "user-1",
                modelId = "model-2",
                resume = MachineAuth.Resume(cursor = 42, flowControl = true, processInfo = true),
            )
        )
        assertEquals("auth", (auth["type"] as JsonPrimitive).content)
        assertEquals(true, (auth["resume"] as JsonPrimitive).content.toBoolean())
        assertEquals(42, (auth["cursor"] as JsonPrimitive).content.toInt())
        assertEquals(true, (auth["flow_control"] as JsonPrimitive).content.toBoolean())
        assertEquals(true, (auth["process_info"] as JsonPrimitive).content.toBoolean())
        assertEquals("user-1", (auth["instance_user_id"] as JsonPrimitive).content)
        assertEquals("model-2", (auth["model_id"] as JsonPrimitive).content)
        assertEquals("jwt", (auth["token"] as JsonPrimitive).content)
        assertEquals("chat-9", (auth["chat_id"] as JsonPrimitive).content)
    }

    @Test
    fun auth_message_resume_without_flags_omits_them() {
        val auth = socket().buildAuth(
            MachineAuth.FirstMessage(token = "jwt", resume = MachineAuth.Resume(cursor = 0))
        )
        assertEquals(true, (auth["resume"] as JsonPrimitive).content.toBoolean())
        assertEquals(0, (auth["cursor"] as JsonPrimitive).content.toInt())
        assertFalse(auth.containsKey("flow_control"))
        assertFalse(auth.containsKey("process_info"))
    }

    // ---- token gating (SessionStore contract — same rule as TetherClient) ---

    @Test
    fun token_for_same_origin_returns_credential() {
        val session = mockk<SessionStore>()
        every { session.settingsSnapshot() } returns
            ServerSettings(serverUrl = "https://host", authMethod = AuthMethod.Password)
        every { session.credentialFor("https://host") } returns "jwt"
        assertEquals("jwt", socket(session).tokenFor("https://host"))
    }

    @Test
    fun token_for_cross_origin_is_null() {
        val session = mockk<SessionStore>()
        every { session.settingsSnapshot() } returns
            ServerSettings(serverUrl = "https://host", authMethod = AuthMethod.Password)
        every { session.credentialFor("https://other") } returns "other-jwt"
        assertNull(socket(session).tokenFor("https://other"))
    }

    @Test
    fun token_for_blank_settings_url_falls_through_to_credential() {
        val session = mockk<SessionStore>()
        every { session.settingsSnapshot() } returns
            ServerSettings(serverUrl = "", authMethod = AuthMethod.Password)
        every { session.credentialFor("https://host") } returns "jwt"
        assertEquals("jwt", socket(session).tokenFor("https://host"))
    }
}