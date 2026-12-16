package ru.outsideproarts.oassist.core.provider

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.outsideproarts.oassist.core.model.FilePart
import ru.outsideproarts.oassist.core.model.ModelProtocol

/** Правила доставки файлов проводом и заметки о недоставке. */
class FileWireTest {

    @Test
    fun fileSupportMatrixMatchesWire() {
        val video = "video/mpeg"
        val mp3 = "audio/mpeg"
        val wav = "audio/wav"
        val pdf = "application/pdf"

        // Видео байтами умеет только Gemini (inlineData с любым MIME).
        assertTrue(ModelProtocol.GEMINI_GENERATE.supportsFileMime(video))
        assertFalse(ModelProtocol.OPENAI_COMPLETIONS.supportsFileMime(video))
        assertFalse(ModelProtocol.OPENAI_RESPONSES.supportsFileMime(video))
        assertFalse(ModelProtocol.ANTHROPIC_MESSAGES.supportsFileMime(video))

        // Аудио wav/mp3 (включая алиасы MIME) — оба OpenAI-протокола и Gemini, но не Anthropic.
        assertTrue(ModelProtocol.OPENAI_COMPLETIONS.supportsFileMime(mp3))
        assertTrue(ModelProtocol.OPENAI_RESPONSES.supportsFileMime(wav))
        assertTrue(ModelProtocol.OPENAI_COMPLETIONS.supportsFileMime("audio/x-wav"))
        assertTrue(ModelProtocol.OPENAI_RESPONSES.supportsFileMime("audio/mp3"))
        assertFalse(ModelProtocol.ANTHROPIC_MESSAGES.supportsFileMime(mp3))
        assertFalse(ModelProtocol.ANTHROPIC_MESSAGES.supportsFileMime(wav))

        // PDF принимают все провода.
        for (protocol in ModelProtocol.entries) assertTrue(protocol.supportsFileMime(pdf))
    }

    @Test
    fun unsupportedNoteNamesFileAndReason() {
        val note = filesUnsupportedNote(listOf(FilePart("clip.mp4", "video/mpeg", "AAAA")))
        assertTrue(note.contains("clip.mp4"))
        assertTrue(note.contains("video/mpeg"))
        // Причина честная: модель сообщает пользователю о своих ограничениях.
        assertTrue(note.contains("формат не поддерживается выбранной моделью"))
    }
}
