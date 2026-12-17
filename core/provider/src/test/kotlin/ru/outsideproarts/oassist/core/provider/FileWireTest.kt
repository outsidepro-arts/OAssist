package ru.outsideproarts.oassist.core.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.outsideproarts.oassist.core.model.FilePart
import ru.outsideproarts.oassist.core.model.ModelProtocol

/** Правила доставки файлов проводом, лимиты вложений и заметки о недоставке. */
class FileWireTest {

    @Test
    fun fileSupportMatrixMatchesWire() {
        val video = "video/mpeg"
        val mp3 = "audio/mpeg"
        val wav = "audio/wav"
        val pdf = "application/pdf"

        // Видео байтами умеет только Gemini (inlineData с документированным списком MIME).
        assertTrue(ModelProtocol.GEMINI_GENERATE.supportsFileMime(video))
        assertTrue(ModelProtocol.GEMINI_GENERATE.supportsFileMime("video/mp4"))
        assertFalse(ModelProtocol.OPENAI_COMPLETIONS.supportsFileMime(video))
        assertFalse(ModelProtocol.OPENAI_RESPONSES.supportsFileMime(video))
        assertFalse(ModelProtocol.ANTHROPIC_MESSAGES.supportsFileMime(video))

        // Аудио wav/mp3 (включая алиасы MIME) — оба OpenAI-протокола и Gemini, но не Anthropic.
        assertTrue(ModelProtocol.OPENAI_COMPLETIONS.supportsFileMime(mp3))
        assertTrue(ModelProtocol.OPENAI_RESPONSES.supportsFileMime(wav))
        assertTrue(ModelProtocol.OPENAI_COMPLETIONS.supportsFileMime("audio/x-wav"))
        assertTrue(ModelProtocol.OPENAI_RESPONSES.supportsFileMime("audio/mp3"))
        assertTrue(ModelProtocol.GEMINI_GENERATE.supportsFileMime("audio/opus"))
        assertFalse(ModelProtocol.ANTHROPIC_MESSAGES.supportsFileMime(mp3))
        assertFalse(ModelProtocol.ANTHROPIC_MESSAGES.supportsFileMime(wav))

        // PDF принимают все провода.
        for (protocol in ModelProtocol.entries) assertTrue(protocol.supportsFileMime(pdf))
    }

    @Test
    fun unknownFormatIsNotSentByAnyWire() {
        // Неизвестный бинарник (архив) провайдер отклонил бы целиком — он уходит заметкой.
        for (protocol in ModelProtocol.entries) {
            assertFalse(protocol.supportsFileMime("application/zip"))
        }
    }

    @Test
    fun responsesWireTakesDocumentsBeyondPdf() {
        val docx = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        assertTrue(ModelProtocol.OPENAI_RESPONSES.supportsFileMime(docx))
        assertFalse(ModelProtocol.OPENAI_COMPLETIONS.supportsFileMime(docx))
        assertFalse(ModelProtocol.ANTHROPIC_MESSAGES.supportsFileMime(docx))
    }

    @Test
    fun mimeAliasesAreNormalizedToDocumentedNames() {
        assertEquals("audio/wav", normalizeFileMime("audio/x-wav"))
        assertEquals("audio/m4a", normalizeFileMime("audio/mp4"))
        assertEquals("image/jpeg", normalizeFileMime("image/jpg"))
        assertEquals("application/pdf", normalizeFileMime("Application/X-PDF"))
        // Неизвестный MIME остаётся собой — нормализация ничего не выдумывает.
        assertEquals("video/x-matroska", normalizeFileMime("video/x-matroska"))
    }

    @Test
    fun limitsFollowProviderDocumentation() {
        val mb = 1024 * 1024

        // Gemini: 100 МБ на запрос inline-данных, PDF — 50 МБ.
        val gemini = ModelProtocol.GEMINI_GENERATE.fileWireLimits()
        assertEquals(100 * mb, gemini.maxFileBytes)
        assertEquals(50 * mb, gemini.maxPdfBytes)
        assertTrue(gemini.maxTotalBytes <= gemini.maxFileBytes)

        // OpenAI: 50 МБ на файл и суммарно, аудио wav/mp3 — 25 МБ.
        for (protocol in listOf(ModelProtocol.OPENAI_COMPLETIONS, ModelProtocol.OPENAI_RESPONSES)) {
            val limits = protocol.fileWireLimits()
            assertEquals(50 * mb, limits.maxFileBytes)
            assertEquals(50 * mb, limits.maxPdfBytes)
            assertEquals(25 * mb, limits.maxAudioBytes)
            assertEquals(50 * mb, limits.maxTotalBytes)
        }

        // Anthropic: PDF — 32 МБ, аудио не принимается вовсе.
        val anthropic = ModelProtocol.ANTHROPIC_MESSAGES.fileWireLimits()
        assertEquals(32 * mb, anthropic.maxPdfBytes)
        assertEquals(0, anthropic.maxAudioBytes)
    }

    @Test
    fun perFileLimitDependsOnMime() {
        val limits = ModelProtocol.OPENAI_COMPLETIONS.fileWireLimits()
        assertEquals(limits.maxPdfBytes, limits.maxBytesFor("application/pdf"))
        assertEquals(limits.maxAudioBytes, limits.maxBytesFor("audio/wav"))
        assertEquals(limits.maxAudioBytes, limits.maxBytesFor("audio/x-wav"))
        assertEquals(limits.maxFileBytes, limits.maxBytesFor("application/octet-stream"))
    }

    @Test
    fun unsupportedNoteNamesFileAndReason() {
        // Видео недоставимо проводом — честная причина про интерфейс провайдера, не про модель.
        val videoNote = filesUnsupportedNote(listOf(FilePart("clip.mp4", "video/mpeg", "AAAA")))
        assertTrue(videoNote.contains("clip.mp4"))
        assertTrue(videoNote.contains("video/mpeg"))
        assertTrue(videoNote.contains("не принимает видео"))

        // Аудио в Anthropic-проводе — своя причина.
        val audioNote = filesUnsupportedNote(listOf(FilePart("note.mp3", "audio/mpeg", "AAAA")))
        assertTrue(audioNote.contains("не принимает аудио"))

        // Остальные форматы вне матрицы — про поддержку моделью.
        val otherNote = filesUnsupportedNote(listOf(FilePart("arc.zip", "application/zip", "AAAA")))
        assertTrue(otherNote.contains("формат не поддерживается выбранной моделью"))
    }
}
