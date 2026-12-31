package dev.beacon.core.data

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.beacon.core.api.ChatsApi
import dev.beacon.core.api.dto.ChatPayload
import dev.beacon.core.api.dto.ChatStorage
import dev.beacon.core.api.dto.ChatHistory
import dev.beacon.core.api.dto.StoredMessage
import dev.beacon.core.data.local.BeaconDatabase
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatRepositoryEmbedTest {
    private lateinit var db: BeaconDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            BeaconDatabase::class.java,
        ).allowMainThreadQueries().build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun serverPayloadPreservesEmbedsAndExplicitEmptyArray() = runBlocking {
        val repository = ChatRepository(db, mockk<ChatsApi>(), mockk<SessionStore>())
        val fixture = Json.parseToJsonElement(
            File("src/test/fixtures/mcp/embeds.json").readText(),
        ) as JsonArray

        repository.upsertPayload(payload(fixture))
        assertEquals(fixture.toString(), db.messages().byId("m1")?.meta?.get("embeds"))

        // An omitted field is not a clear operation during a partial refresh.
        repository.upsertPayload(payload(null))
        assertEquals(fixture.toString(), db.messages().byId("m1")?.meta?.get("embeds"))

        // Presence with no entries is authoritative and clears prior cards.
        repository.upsertPayload(payload(JsonArray(emptyList())))
        assertEquals("[]", db.messages().byId("m1")?.meta?.get("embeds"))
    }

    private fun payload(embeds: JsonElement?): ChatPayload = ChatPayload(
        id = "chat",
        title = "Embeds",
        chat = ChatStorage(
            history = ChatHistory(
                messages = mapOf(
                    "m1" to StoredMessage(
                        id = "m1",
                        role = "assistant",
                        content = "answer",
                        done = true,
                        embeds = embeds,
                    ),
                ),
                currentId = "m1",
            ),
        ),
    )
}
