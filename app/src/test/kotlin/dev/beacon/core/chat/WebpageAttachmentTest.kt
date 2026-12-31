package dev.beacon.core.chat

import dev.beacon.core.api.dto.ProcessUrlResponse
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebpageUrlsTest {
    @Test
    fun acceptsOnlyAbsoluteHttpUrls() {
        assertTrue(WebpageUrls.isValidHttpUrl("https://example.com/a?q=1"))
        assertTrue(WebpageUrls.isValidHttpUrl("http://localhost:8080"))
        assertFalse(WebpageUrls.isValidHttpUrl("javascript:alert(1)"))
        assertFalse(WebpageUrls.isValidHttpUrl("ftp://example.com/file"))
        assertFalse(WebpageUrls.isValidHttpUrl("example.com"))
        assertFalse(WebpageUrls.isValidHttpUrl("https://"))
    }

    @Test
    fun parsesTrimsAndDeduplicatesLines() {
        assertEquals(
            listOf("https://example.com/a", "http://example.com/b"),
            WebpageUrls.parse(
                "  https://example.com/a  \nnot a url\nhttps://example.com/a\nhttp://example.com/b",
            ),
        )
    }
}

class WebpageAttachmentConversionTest {
    @Test
    fun webResponseBecomesRawTextAttachment() {
        val response = ProcessUrlResponse(
            status = true,
            type = "web",
            name = "https://example.com/article",
            url = "https://example.com/article",
            collection_name = "web-collection",
            content = "Article text",
        )
        val attachment = FileAttachment.fromProcessUrl(response.url!!, response)

        assertEquals("text", attachment.type)
        assertNull(attachment.id)
        assertEquals("https://example.com/article", attachment.url)
        assertEquals("web-collection", attachment.collection_name)
        assertEquals("full", attachment.context)
        val file = attachment.file!!
        assertEquals(
            "Article text",
            ((file["data"] as JsonObject)["content"] as JsonPrimitive).content,
        )
        assertEquals(
            "https://example.com/article",
            ((file["meta"] as JsonObject)["source"] as JsonPrimitive).content,
        )
    }

    @Test
    fun uploadedImageResponseKeepsServerFileMetadata() {
        val uploaded = buildJsonObject {
            put("id", "file-1")
            put("meta", buildJsonObject {
                put("content_type", "image/png")
                put("size", 1234)
                put("collection_name", "file-file-1")
            })
        }
        val response = ProcessUrlResponse(
            status = true,
            type = "image",
            name = "pixel.png",
            url = "https://example.com/pixel.png",
            collection_name = "file-file-1",
            file = uploaded,
        )
        val attachment = FileAttachment.fromProcessUrl(response.url!!, response)

        assertEquals("image", attachment.type)
        assertEquals("file-1", attachment.id)
        assertEquals("file-1", attachment.url)
        assertEquals("image/png", attachment.content_type)
        assertEquals(1234L, attachment.size)
        assertEquals(uploaded, attachment.file)
    }

    @Test
    fun completionEncodingOmitsNullAttachmentFields() {
        val encoded = CompletionRequests.encode(
            CompletionRequest(
                model = "m1",
                messages = listOf(ProjectionMessage.user("summarize")),
                id = "a1",
                files = listOf(
                    FileAttachment(
                        type = "text",
                        name = "https://example.com",
                        url = "https://example.com",
                        file = buildJsonObject { put("data", buildJsonObject { put("content", "text") }) },
                    ),
                ),
            ),
        )
        val request = Json.parseToJsonElement(encoded) as JsonObject
        val files = request["files"] as kotlinx.serialization.json.JsonArray
        val file = files[0] as JsonObject
        assertFalse(file.containsKey("id"))
        assertFalse(file.containsKey("content_type"))
        assertEquals("text", (file["type"] as JsonPrimitive).content)
    }
}
