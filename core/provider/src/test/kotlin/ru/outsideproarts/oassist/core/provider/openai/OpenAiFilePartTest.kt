package ru.outsideproarts.oassist.core.provider.openai

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.outsideproarts.oassist.core.model.ChatMessage
import ru.outsideproarts.oassist.core.model.ChatRole
import ru.outsideproarts.oassist.core.model.FilePart
import ru.outsideproarts.oassist.core.provider.ProviderJson

/**
 * Файлы-вложения в OpenAI-проводах: PDF — `file`/`input_file` (file_data),
 * wav/mp3 — `input_audio`; видео и прочее байтами не уходит — заметка в тексте.
 */
class OpenAiFilePartTest {

    private val pdf = FilePart(name = "doc.pdf", mimeType = "application/pdf", dataBase64 = "JVBERi0=")
    private val mp3 = FilePart(name = "song.mp3", mimeType = "audio/mpeg", dataBase64 = "SUQz")
    private val video = FilePart(name = "clip.mp4", mimeType = "video/mp4", dataBase64 = "AAAA")

    private fun chatDtoJson(message: ChatMessage): String {
        val dto = with(OpenAiCompatibleClient) { message.toDto() }
        return ProviderJson.encodeToString(ChatMessageDto.serializer(), dto)
    }

    @Test
    fun pdfFile_serializesFilePartWithFileData() {
        val json = chatDtoJson(ChatMessage(ChatRole.USER, "вопрос", files = listOf(pdf)))

        assertTrue(json.contains("\"type\":\"file\""))
        assertTrue(json.contains("\"filename\":\"doc.pdf\""))
        assertTrue(json.contains("\"file_data\":\"data:application/pdf;base64,JVBERi0=\""))
    }

    @Test
    fun mp3File_serializesInputAudioPart() {
        val json = chatDtoJson(ChatMessage(ChatRole.USER, "", files = listOf(mp3)))

        assertTrue(json.contains("\"type\":\"input_audio\""))
        assertTrue(json.contains("\"data\":\"SUQz\""))
        assertTrue(json.contains("\"format\":\"mp3\""))
    }

    @Test
    fun videoFile_notSent_noteGoesToTextInstead() {
        val dto = with(OpenAiCompatibleClient) {
            ChatMessage(ChatRole.USER, "вопрос", files = listOf(video)).toDto()
        }

        val text = (dto.content as JsonPrimitive).content
        assertTrue(text.startsWith("вопрос"))
        assertTrue(text.contains("clip.mp4"))
        assertTrue(text.contains("не передано"))
    }

    @Test
    fun responses_pdfFile_serializesInputFile() {
        val (_, items) = OpenAiResponsesClient.mapResponsesInput(
            listOf(ChatMessage(ChatRole.USER, "вопрос", files = listOf(pdf))),
        )

        val parts = items.single().jsonObject["content"] as JsonArray
        val file = parts.single { it.jsonObject["type"]!!.jsonPrimitive.content == "input_file" }.jsonObject
        assertEquals("doc.pdf", file["filename"]!!.jsonPrimitive.content)
        assertEquals("data:application/pdf;base64,JVBERi0=", file["file_data"]!!.jsonPrimitive.content)
    }

    @Test
    fun responses_videoFile_noteGoesToInputTextInstead() {
        val (_, items) = OpenAiResponsesClient.mapResponsesInput(
            listOf(ChatMessage(ChatRole.USER, "вопрос", files = listOf(video))),
        )

        val parts = items.single().jsonObject["content"] as JsonArray
        assertEquals(1, parts.size)
        val text = parts.single().jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(text.contains("clip.mp4"))
        assertTrue(text.contains("не передано"))
    }
}
