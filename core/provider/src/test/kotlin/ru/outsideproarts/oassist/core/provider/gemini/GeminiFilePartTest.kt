package ru.outsideproarts.oassist.core.provider.gemini

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.outsideproarts.oassist.core.model.ChatMessage
import ru.outsideproarts.oassist.core.model.ChatRole
import ru.outsideproarts.oassist.core.model.FilePart

/**
 * Файлы-вложения в Gemini: `inlineData` с каноническим MIME документированного
 * списка (видео, аудио, PDF, текст). Формат вне списка не уходит байтами —
 * провайдер отклонил бы запрос целиком, поэтому вместо него заметка в тексте.
 */
class GeminiFilePartTest {

    @Test
    fun userMessage_filesRideInlineDataWithTheirMime() {
        val video = FilePart(name = "clip.mp4", mimeType = "video/mp4", dataBase64 = "AAAA")
        val (_, contents) = mapGeminiContents(
            listOf(ChatMessage(ChatRole.USER, "вопрос", files = listOf(video))),
        )

        val parts = contents.single().parts
        assertEquals(2, parts.size)
        assertEquals("вопрос", parts[0].text)
        assertEquals("video/mp4", parts[1].inlineData?.mimeType)
        assertEquals("AAAA", parts[1].inlineData?.data)
    }

    @Test
    fun userMessage_mimeAliasGoesCanonical() {
        // MediaStore отдаёт m4a как audio/mp4; Gemini документирован для audio/m4a.
        val audio = FilePart(name = "note.m4a", mimeType = "audio/mp4", dataBase64 = "AAAA")
        val (_, contents) = mapGeminiContents(
            listOf(ChatMessage(ChatRole.USER, "вопрос", files = listOf(audio))),
        )

        assertEquals("audio/m4a", contents.single().parts[1].inlineData?.mimeType)
    }

    @Test
    fun userMessage_unknownFormatBecomesNoteInsteadOfBytes() {
        val archive = FilePart(name = "arc.zip", mimeType = "application/zip", dataBase64 = "AAAA")
        val (_, contents) = mapGeminiContents(
            listOf(ChatMessage(ChatRole.USER, "вопрос", files = listOf(archive))),
        )

        val parts = contents.single().parts
        assertEquals(1, parts.size)
        assertNull(parts[0].inlineData)
        // Заметка называет файл и причину — модель не выдумывает содержимое.
        assertTrue(parts[0].text.orEmpty().contains("arc.zip"))
        assertTrue(parts[0].text.orEmpty().contains("формат не поддерживается выбранной моделью"))
    }
}
