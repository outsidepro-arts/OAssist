package ru.outsideproarts.oassist.core.provider.gemini

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.outsideproarts.oassist.core.model.ChatMessage
import ru.outsideproarts.oassist.core.model.ChatRole
import ru.outsideproarts.oassist.core.model.FilePart

/**
 * Файлы-вложения в Gemini: `inlineData` с исходным MIME — принимаются любыми
 * (видео, аудио, PDF, текст) без заметок и отсечения.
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
}
