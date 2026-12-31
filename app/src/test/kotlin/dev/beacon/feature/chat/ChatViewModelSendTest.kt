package dev.beacon.feature.chat

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.beacon.core.api.FilesApi
import dev.beacon.core.api.MachinesApi
import dev.beacon.core.api.OwuiApi
import dev.beacon.core.api.dto.ProcessUrlResponse
import dev.beacon.core.chat.ChatEngine
import dev.beacon.core.chat.ChatEngineFactory
import dev.beacon.core.data.AuthMethod
import dev.beacon.core.data.SessionStore
import dev.beacon.core.data.UploadQueue
import dev.beacon.core.data.ServerSettings
import dev.beacon.core.network.realtime.RealtimeCallClient
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class ChatViewModelSendTest {
    @Test
    fun `failed webpage processing and send retain composer until successful retry`() = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val engine = mockk<ChatEngine>(relaxed = true)
        every { engine.state } returns MutableStateFlow(ChatEngine.ChatUiModel())
        val factory = mockk<ChatEngineFactory>()
        every { factory.create() } returns engine

        val api = mockk<OwuiApi>(relaxed = true)
        every { api.publicClient() } returns OkHttpClient()
        coEvery { api.models() } throws IOException("offline")
        coEvery { api.config() } throws IOException("offline")
        coEvery { api.globalDefaultFeatureIds() } throws IOException("offline")
        coEvery { api.userSettings() } throws IOException("offline")

        val settings = ServerSettings(
            serverUrl = "https://example.com",
            authMethod = AuthMethod.Password,
            selectedModelId = "m1",
        )
        val session = mockk<SessionStore>(relaxed = true)
        every { session.settingsSnapshot() } returns settings
        every { session.instanceUrlSnapshot() } returns settings.serverUrl
        every { session.authExpired } returns MutableStateFlow(false)

        val response = ProcessUrlResponse(
            status = true,
            type = "web",
            name = "https://example.com/article",
            url = "https://example.com/article",
            collection_name = "web-collection",
            content = "Article text",
        )
        val files = mockk<FilesApi>()
        var processAttempts = 0
        coEvery { files.processUrl(any()) } answers {
            if (processAttempts++ == 0) throw IOException("process failed")
            response
        }
        val uploads = mockk<UploadQueue>(relaxed = true)
        val terminals = mockk<MachinesApi>(relaxed = true)
        val realtime = mockk<RealtimeCallClient>(relaxed = true)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val vm = ChatViewModel(
            SavedStateHandle(), factory, api, files, session, context, uploads, terminals, realtime,
        )
        backgroundScope.launch { vm.ui.collect { } }
        runCurrent()

        var sendAttempts = 0
        var successfulSends = 0
        every {
            engine.send(any(), any(), any(), any(), any(), any(), any(), any())
        } answers {
            sendAttempts++
            if (sendAttempts == 1) throw IOException("send failed")
            if (sendAttempts == 2) false else {
                successfulSends++
                true
            }
        }

        try {
            vm.setDraft("  summarize  ")
            assertTrue(vm.attachWebpages("https://example.com/article"))

            vm.send()
            runCurrent()
            assertEquals("  summarize  ", vm.ui.value.draft)
            assertEquals(1, vm.ui.value.attachments.size)
            assertFalse(vm.ui.value.uploading)

            // Processing now succeeds, but the engine handoff fails. The chip
            // and original whitespace-containing draft must both survive.
            vm.send()
            runCurrent()
            assertEquals("  summarize  ", vm.ui.value.draft)
            assertEquals(1, vm.ui.value.attachments.size)
            assertFalse(vm.ui.value.uploading)

            // A busy-engine rejection is also not a successful handoff.
            vm.send()
            runCurrent()
            assertEquals("  summarize  ", vm.ui.value.draft)
            assertEquals(1, vm.ui.value.attachments.size)
            assertFalse(vm.ui.value.uploading)

            vm.send()
            runCurrent()
            assertEquals("", vm.ui.value.draft)
            assertTrue(vm.ui.value.attachments.isEmpty())
            assertEquals(1, successfulSends)
            verify(exactly = 3) {
                engine.send("summarize", "m1", any(), any(), any(), any(), any(), any())
            }
        } finally {
            vm.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }
}
