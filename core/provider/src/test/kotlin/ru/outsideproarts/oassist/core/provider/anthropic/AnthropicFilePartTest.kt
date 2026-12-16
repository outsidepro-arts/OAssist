package ru.outsideproarts.oassist.core.provider.anthropic

import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.outsideproarts.oassist.core.model.ChatMessage
import ru.outsideproarts.oassist.core.model.ChatRole
import ru.outsideproarts.oassist.core.model.FilePart

/**
 * Файлы-вложения в Anthropic: PDF — блок `document` (base64); аудио/видео провод
 * не принимает — байты не уходят, модель получает заметку в тексте.
 */
class AnthropicFilePartTest {

    private val pdf = FilePart(name = "doc.pdf", mimeType = "application/pdf", dataBase64 = "JVBERi0=")
    private val video = FilePart(name = "clip.mp4", mimeType = "video/mp4", dataBase64 = "AAAA")

    @Test
    fun pdfFile_mapsToDocumentBlock() {
        val (_, messages) = mapAnthropicMessages(
            listOf(ChatMessage(ChatRole.USER, "вопрос", files = listOf(pdf))),
        )

        val blocks = messages.single().content.jsonArray
        val text = blocks.single { it.jsonObject["type"]!!.jsonPrimitive.content == "text" }
        assertEquals("вопрос", text.jsonObject["text"]!!.jsonPrimitive.content)
        val document = blocks.single { it.jsonObject["type"]!!.jsonPrimitive.content == "document" }.jsonObject
        val source = document["source"]!!.jsonObject
        assertEquals("base64", source["type"]!!.jsonPrimitive.content)
        assertEquals("application/pdf", source["media_type"]!!.jsonPrimitive.content)
        assertEquals("JVBERi0=", source["data"]!!.jsonPrimitive.content)
    }

    @Test
    fun videoFile_notSent_noteGoesToTextInstead() {
        val (_, messages) = mapAnthropicMessages(
            listOf(ChatMessage(ChatRole.USER, "вопрос", files = listOf(video))),
        )

        val blocks = messages.single().content.jsonArray
        assertEquals(1, blocks.size)
        val text = blocks.single().jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(text.startsWith("вопрос"))
        assertTrue(text.contains("clip.mp4"))
        assertTrue(text.contains("не передано"))
    }
}
