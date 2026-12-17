package ru.outsideproarts.oassist.core.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.outsideproarts.oassist.core.model.FilePart
import ru.outsideproarts.oassist.core.model.ModelInfo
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
        assertEquals("text/tsv", normalizeFileMime("text/tab-separated-values"))
        // Неизвестный MIME остаётся собой — нормализация ничего не выдумывает.
        assertEquals("video/x-matroska", normalizeFileMime("video/x-matroska"))
    }

    @Test
    fun androidAudioMimesReachOpenaiAsMp3OrWav() {
        // audio/mpeg — штатный MIME Android/MediaStore для .mp3: он обязан
        // уходить input_audio с форматом mp3, а не отбрасываться заметкой.
        assertEquals("mp3", fileAudioFormat("audio/mpeg"))
        assertEquals("mp3", fileAudioFormat("audio/x-mp3"))
        assertEquals("wav", fileAudioFormat("audio/x-wav"))
        assertTrue(ModelProtocol.OPENAI_COMPLETIONS.supportsFileMime("audio/mpeg"))
        // А вот m4a OpenAI-протокол не принимает — честное «вне провода».
        assertNull(fileAudioFormat("audio/m4a"))
    }

    @Test
    fun limitsFollowProviderDocumentation() {
        val mb = 1024 * 1024

        // Gemini: лимит 100 МБ — на тело запроса с base64 (≈75 МБ сырых данных)
        // минус резерв под текст и образы; PDF ограничен размером файла (50 МБ).
        val gemini = ModelProtocol.GEMINI_GENERATE.fileWireLimits()
        assertEquals(75 * mb - 4 * mb, gemini.maxFileBytes)
        assertEquals(50 * mb, gemini.maxPdfBytes)
        assertEquals(gemini.maxFileBytes, gemini.maxTotalBytes)
        assertTrue(gemini.maxTotalBytes <= gemini.maxFileBytes)

        // OpenAI: 50 МБ на файл и суммарно (размеры самих файлов), аудио — 25 МБ.
        for (protocol in listOf(ModelProtocol.OPENAI_COMPLETIONS, ModelProtocol.OPENAI_RESPONSES)) {
            val limits = protocol.fileWireLimits()
            assertEquals(50 * mb, limits.maxFileBytes)
            assertEquals(50 * mb, limits.maxPdfBytes)
            assertEquals(25 * mb, limits.maxAudioBytes)
            assertEquals(50 * mb, limits.maxTotalBytes)
        }

        // Anthropic: тело запроса 128 МБ с base64 (≈96 МБ сырых) минус резерв;
        // аудио не принимается вовсе; 32 МБ на файл — консервативный кап.
        val anthropic = ModelProtocol.ANTHROPIC_MESSAGES.fileWireLimits()
        assertEquals(32 * mb, anthropic.maxPdfBytes)
        assertEquals(0, anthropic.maxAudioBytes)
        assertEquals(128 * mb / 4 * 3 - 4 * mb, anthropic.maxTotalBytes)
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
        // Видео недоставимо — единая честная причина про интерфейс, который
        // не увозит видеофайлы выбранной модели (верно и при незаявленной поддержке).
        val videoNote = filesUnsupportedNote(listOf(FilePart("clip.mp4", "video/mpeg", "AAAA")))
        assertTrue(videoNote.contains("clip.mp4"))
        assertTrue(videoNote.contains("video/mpeg"))
        assertTrue(videoNote.contains("не увозит видеофайлы выбранной модели"))

        // Аудио в Anthropic-проводе — своя причина.
        val audioNote = filesUnsupportedNote(listOf(FilePart("note.mp3", "audio/mpeg", "AAAA")))
        assertTrue(audioNote.contains("не принимает аудио"))

        // Остальные форматы вне матрицы — про поддержку моделью.
        val otherNote = filesUnsupportedNote(listOf(FilePart("arc.zip", "application/zip", "AAAA")))
        assertTrue(otherNote.contains("формат не поддерживается выбранной моделью"))
    }
    @Test
    fun advisoryFlagsOnlyUndeclaredModalities() {
        val multimodal = ModelFileSupport(attachment = true, inputModalities = setOf("text", "image", "pdf"))
        assertNull(multimodal.fileAdvisory("image/png"))
        assertNull(multimodal.fileAdvisory("application/pdf"))
        // Заявленные вложения покрывают и документы, и бинарники.
        assertNull(multimodal.fileAdvisory("application/vnd.openxmlformats-officedocument.wordprocessingml.document"))
        // Модальности известны, видео/аудио в них нет — модель их не заявляет.
        assertEquals(ModelFileAdvisory.VIDEO, multimodal.fileAdvisory("video/mp4"))
        assertEquals(ModelFileAdvisory.AUDIO, multimodal.fileAdvisory("audio/mpeg"))

        val textOnly = ModelFileSupport(attachment = false, inputModalities = setOf("text"))
        assertEquals(ModelFileAdvisory.IMAGE, textOnly.fileAdvisory("image/png"))
        assertEquals(ModelFileAdvisory.PDF, textOnly.fileAdvisory("application/pdf"))
        assertEquals(ModelFileAdvisory.VIDEO, textOnly.fileAdvisory("video/mp4"))
        assertEquals(ModelFileAdvisory.AUDIO, textOnly.fileAdvisory("audio/mpeg"))
        assertEquals(ModelFileAdvisory.FILE, textOnly.fileAdvisory("application/zip"))
    }

    @Test
    fun advisorySilentWithoutCatalogData() {
        // Каталог модель не знает либо данных нет — ничего не утверждаем.
        val unknown: ModelFileSupport? = null
        assertNull(unknown.fileAdvisory("video/mp4"))
        assertNull(unknown.fileAdvisory("application/pdf"))
        assertNull(ModelFileSupport().fileAdvisory("video/mp4"))
        assertNull(ModelFileSupport().fileAdvisory("application/pdf"))
        assertNull(ModelFileSupport().fileAdvisory("application/zip"))
        assertNull(ModelFileSupport().imagesAdvisory())

        // О файлах-вложениях судим только по явному флагу: без него молчим.
        assertNull(ModelFileSupport(attachment = null, inputModalities = setOf("text")).fileAdvisory("application/zip"))
        // А вот известный список модальностей — достаточное основание для остальных категорий.
        assertEquals(
            ModelFileAdvisory.IMAGE,
            ModelFileSupport(attachment = null, inputModalities = setOf("text")).fileAdvisory("image/png"),
        )
    }

    @Test
    fun advisoryTreatsExplicitNoAttachmentAsEvidenceForPdfAndFiles() {
        // PDF уезжает файловым вложением — явного «вложений нет» достаточно
        // для предупреждения даже без списка модальностей.
        val noAttachments = ModelFileSupport(attachment = false)
        assertEquals(ModelFileAdvisory.PDF, noAttachments.fileAdvisory("application/pdf"))
        assertEquals(ModelFileAdvisory.FILE, noAttachments.fileAdvisory("application/zip"))
        // Но без заявления о видео/аудио/изображениях при пустом списке молчим:
        // данных о модальностях нет, флаг вложений их не заменяет.
        assertNull(noAttachments.fileAdvisory("video/mp4"))
        assertNull(noAttachments.imagesAdvisory())
    }

    @Test
    fun imagesAdvisoryFlagsOnlyUndeclaredImages() {
        assertEquals(
            ModelFileAdvisory.IMAGE,
            ModelFileSupport(attachment = true, inputModalities = setOf("text", "pdf")).imagesAdvisory(),
        )
        assertNull(ModelFileSupport(attachment = true, inputModalities = setOf("text", "image")).imagesAdvisory())
    }

    @Test
    fun providerListingFactsMapToFileSupport() {
        // Поле `file` листинга — файловые вложения; набор модальностей проходит
        // как есть; факт помечен как листинг провайдера (им открывается доставка видео).
        val gemini = ModelInfo("google/gemini-3.8-flash", inputModalities = setOf("text", "image", "video", "file", "audio"))
        assertEquals(
            ModelFileSupport(
                attachment = true,
                inputModalities = setOf("text", "image", "video", "file", "audio"),
                fromProviderListing = true,
            ),
            gemini.declaredFileSupport(),
        )
        // Модель без файловых вложений; листинг без фактов — «нет данных».
        val textOnly = ModelInfo("m", inputModalities = setOf("text"))
        assertEquals(
            ModelFileSupport(attachment = false, inputModalities = setOf("text"), fromProviderListing = true),
            textOnly.declaredFileSupport(),
        )
        assertNull(ModelInfo("m").declaredFileSupport())
        assertNull(ModelInfo("m", inputModalities = emptySet()).declaredFileSupport())

        // Advisory работает с фактами листинга: видео заявлено — молчим,
        // не заявлено — честное предупреждение.
        assertNull(gemini.declaredFileSupport().fileAdvisory("video/mp4"))
        assertEquals(ModelFileAdvisory.VIDEO, textOnly.declaredFileSupport().fileAdvisory("video/mp4"))
        // Файлы-вложения покрывают PDF (как и флаг attachment каталога).
        assertNull(gemini.declaredFileSupport().fileAdvisory("application/pdf"))
    }

    @Test
    fun videoDeliveryFollowsProviderListingOnly() {
        // Gemini-провод увозит видео сам; chat/completions агрегаторов — только
        // по факту ЛИСТИНГА провайдера: данными community-каталога предупреждаем,
        // но не гадаем (маппер эмитит video_url ровно по тому же факту).
        val listed = ModelFileSupport(attachment = true, inputModalities = setOf("text", "video"), fromProviderListing = true)
        val catalogOnly = ModelFileSupport(attachment = true, inputModalities = setOf("text", "video"))
        val noVideo = ModelFileSupport(attachment = true, inputModalities = setOf("text", "image"), fromProviderListing = true)

        assertTrue(listed.declaredVideo())
        assertFalse(catalogOnly.declaredVideo())
        assertFalse(noVideo.declaredVideo())
        assertFalse((null as ModelFileSupport?).declaredVideo())

        assertTrue(ModelProtocol.GEMINI_GENERATE.deliversFileMime("video/mp4", false))
        assertTrue(ModelProtocol.OPENAI_COMPLETIONS.deliversFileMime("video/mp4", listed.declaredVideo()))
        // Факт только из каталога — доставку не открывает, панель и маппер согласованы.
        assertFalse(ModelProtocol.OPENAI_COMPLETIONS.deliversFileMime("video/mp4", catalogOnly.declaredVideo()))
        assertFalse(ModelProtocol.OPENAI_COMPLETIONS.deliversFileMime("video/mp4", noVideo.declaredVideo()))
        // Responses- и Anthropic-проводы видео не увозят вовсе — честно не обещаем.
        assertFalse(ModelProtocol.OPENAI_RESPONSES.deliversFileMime("video/mp4", listed.declaredVideo()))
        assertFalse(ModelProtocol.ANTHROPIC_MESSAGES.deliversFileMime("video/mp4", listed.declaredVideo()))
        // Невидео ведёт себя как проводная матрица.
        assertTrue(ModelProtocol.OPENAI_COMPLETIONS.deliversFileMime("application/pdf", noVideo.declaredVideo()))
        assertFalse(ModelProtocol.OPENAI_COMPLETIONS.deliversFileMime("application/zip", listed.declaredVideo()))
    }

    @Test
    fun advisoryCategoryMapsMimeFamilies() {
        assertEquals(ModelFileAdvisory.PDF, fileAdvisoryCategory("application/pdf"))
        assertEquals(ModelFileAdvisory.PDF, fileAdvisoryCategory("application/x-pdf"))
        assertEquals(ModelFileAdvisory.IMAGE, fileAdvisoryCategory("image/png"))
        assertEquals(ModelFileAdvisory.VIDEO, fileAdvisoryCategory("video/mp4"))
        assertEquals(ModelFileAdvisory.AUDIO, fileAdvisoryCategory("audio/mpeg"))
        assertEquals(ModelFileAdvisory.AUDIO, fileAdvisoryCategory("audio/mp4"))
        assertEquals(ModelFileAdvisory.FILE, fileAdvisoryCategory("text/plain"))
        assertEquals(ModelFileAdvisory.FILE, fileAdvisoryCategory("application/zip"))
    }
}
