package ru.outsideproarts.oassist.feature.share

import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import ru.outsideproarts.oassist.core.model.FilePart
import ru.outsideproarts.oassist.core.model.ImagePart
import ru.outsideproarts.oassist.core.model.ModelProtocol
import ru.outsideproarts.oassist.core.provider.ModelFileSupport

/**
 * Эмиссия advisory-предупреждений каталога моделей в описании общего контента
 * запроса. Живёт в androidTest из-за `Uri` (в JVM-тестах Android-рантайма нет);
 * правила категорий и гейты доставки покрыты юнит-тестами (FileWireTest,
 * ShareSessionViewModelTest).
 */
@RunWith(AndroidJUnit4::class)
class ShareAskAdvisoryAndroidTest {

    private val templates = SharePromptTemplates(
        text = "Текст: %1\$s\n",
        image = "Изображение: %1\$s\n",
        file = "Файл: %1\$s\n",
        fileText = "Файл %1\$s:\n%2\$s\n",
        fileTooLarge = "Большой: %1\$s (%2\$d)\n",
        fileTotalLimit = "Суммарно: %1\$s (%2\$d)\n",
        fileTooMany = "Лишний: %1\$s (%2\$d)\n",
        fileUnreadable = "Нечитаемый: %1\$s\n",
        fileModelAdvisory = "AdvisoryFile: %1\$s\n",
        imagesModelAdvisory = "AdvisoryImages\n",
        imagesVisionDisabled = "ImagesVisionOff\n",
    )

    @Test fun imagesAdvisoryIsEmittedButImagesStillDelivered() {
        val uris = listOf(Uri.parse("content://share-test/pic"))
        val images = listOf(ImagePart("AAAA", "image/png"))
        // Модель не заявляет изображения по каталогу — предупреждение есть,
        // но изображения остаются в запросе (advisory не блокирует).
        val ask = buildShareAsk(
            SharePayload(null, uris, emptyList()),
            "вопрос",
            templates,
            images,
            emptyList(),
            protocol = ModelProtocol.GEMINI_GENERATE,
            modelSupport = ModelFileSupport(attachment = true, inputModalities = setOf("text", "pdf")),
            visionEnabled = true,
        )
        assertTrue(ask.contentDesc.contains("AdvisoryImages"))
        assertTrue(ask.contentDesc.contains("Изображение: content://share-test/pic"))
        assertEquals(images, ask.images)

        // Изображения заявлены — без предупреждения.
        val declared = buildShareAsk(
            SharePayload(null, uris, emptyList()),
            "вопрос",
            templates,
            images,
            emptyList(),
            protocol = ModelProtocol.GEMINI_GENERATE,
            modelSupport = ModelFileSupport(attachment = true, inputModalities = setOf("text", "image")),
            visionEnabled = true,
        )
        assertFalse(declared.contentDesc.contains("AdvisoryImages"))
    }

    @Test fun fileAdvisoryOnlyForBytesTheWireCarries() {
        val docx = SharedFile(
            "spec.docx",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            part = FilePart(
                "spec.docx",
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                filePath = "/data/local/tmp/spec.docx",
                sizeBytes = 10L,
            ),
        )
        val video = SharedFile(
            "clip.mp4",
            "video/mp4",
            part = FilePart("clip.mp4", "video/mp4", filePath = "/data/local/tmp/clip.mp4", sizeBytes = 10L),
        )
        val support = ModelFileSupport(attachment = false, inputModalities = setOf("text"))

        // docx уезжает байтами (Responses) и не заявлен каталогом — advisory есть.
        val delivered = buildShareAsk(
            SharePayload(null, emptyList(), emptyList()),
            "вопрос",
            templates,
            emptyList(),
            listOf(docx),
            protocol = ModelProtocol.OPENAI_RESPONSES,
            modelSupport = support,
            visionEnabled = true,
        )
        assertTrue(delivered.contentDesc.contains("AdvisoryFile: spec.docx"))

        // Видео на OpenAI-проводе байтами не уедет — advisory молчит
        // (недоставку назовёт заметка маппера, а не «содержимое отправлено»).
        val skipped = buildShareAsk(
            SharePayload(null, emptyList(), emptyList()),
            "вопрос",
            templates,
            emptyList(),
            listOf(video),
            protocol = ModelProtocol.OPENAI_COMPLETIONS,
            modelSupport = support,
            visionEnabled = true,
        )
        assertFalse(skipped.contentDesc.contains("AdvisoryFile"))
    }

    @Test fun imagesVisionFlagBeatsCatalogAdvisoryInDescription() {
        val uris = listOf(Uri.parse("content://share-test/pic"))
        val images = listOf(ImagePart("AAAA", "image/png"))
        val declared = ModelFileSupport(attachment = true, inputModalities = setOf("text", "image"))
        val notDeclared = ModelFileSupport(attachment = true, inputModalities = setOf("text", "pdf"))
        fun ask(support: ModelFileSupport?, visionEnabled: Boolean?) = buildShareAsk(
            SharePayload(null, uris, emptyList()),
            "вопрос",
            templates,
            images,
            emptyList(),
            protocol = ModelProtocol.GEMINI_GENERATE,
            modelSupport = support,
            visionEnabled = visionEnabled,
        )

        // Зрение выключено: URI не описываются (агент вырежет образы с заметкой),
        // честная недоставка важнее advisory каталога — в обоих случаях каталога.
        for (support in listOf(declared, notDeclared)) {
            val off = ask(support, visionEnabled = false)
            assertTrue(off.contentDesc.contains("ImagesVisionOff"))
            assertFalse(off.contentDesc.contains("Изображение:"))
            assertFalse(off.contentDesc.contains("AdvisoryImages"))
            // Изображения остаются в запросе: их вырезает агент с заметкой.
            assertEquals(images, off.images)
        }

        // Зрение включено: URI описаны; advisory каталога — только при незаявленных.
        val onDeclared = ask(declared, visionEnabled = true)
        assertTrue(onDeclared.contentDesc.contains("Изображение: content://share-test/pic"))
        assertFalse(onDeclared.contentDesc.contains("AdvisoryImages"))
        assertFalse(onDeclared.contentDesc.contains("ImagesVisionOff"))
        val onNotDeclared = ask(notDeclared, visionEnabled = true)
        assertTrue(onNotDeclared.contentDesc.contains("Изображение: content://share-test/pic"))
        assertTrue(onNotDeclared.contentDesc.contains("AdvisoryImages"))

        // Флаг ещё не прочитан — про зрение не утверждаем: URI описаны, advisory остаётся.
        val unknown = ask(notDeclared, visionEnabled = null)
        assertTrue(unknown.contentDesc.contains("Изображение: content://share-test/pic"))
        assertTrue(unknown.contentDesc.contains("AdvisoryImages"))
        assertFalse(unknown.contentDesc.contains("ImagesVisionOff"))
        // Флаг неизвестен и изображения заявлены — полное молчание.
        val unknownDeclared = ask(declared, visionEnabled = null)
        assertTrue(unknownDeclared.contentDesc.contains("Изображение: content://share-test/pic"))
        assertFalse(unknownDeclared.contentDesc.contains("AdvisoryImages"))
        assertFalse(unknownDeclared.contentDesc.contains("ImagesVisionOff"))
    }
}
