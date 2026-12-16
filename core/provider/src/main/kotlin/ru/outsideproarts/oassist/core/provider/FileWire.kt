package ru.outsideproarts.oassist.core.provider

import ru.outsideproarts.oassist.core.model.FilePart
import ru.outsideproarts.oassist.core.model.ModelProtocol

/**
 * Проводные правила вложений-файлов ([FilePart]) по протоколам:
 * - Gemini — `inlineData` с любым MIME (видео, аудио, PDF, текст);
 * - OpenAI (chat completions / responses) — `input_audio` для wav/mp3, `file`/`input_file` для PDF;
 * - Anthropic — `document` для PDF.
 * Формат вне возможностей протокола байтами не уходит — вместо него модель
 * получает заметку ([filesUnsupportedNote]), чтобы не выдумывать содержимое.
 * Матрица одна ([supportsFileMime]): мапперы и предупреждения UI о недоставке
 * считают по ней, чтобы не расходиться.
 */

/** MIME аудиофайлов, которые OpenAI-протоколы принимают как `input_audio` (формат wav/mp3). */
val OPENAI_AUDIO_FILE_FORMATS: Map<String, String> = mapOf(
    "audio/wav" to "wav",
    "audio/x-wav" to "wav",
    "audio/mpeg" to "mp3",
    "audio/mp3" to "mp3",
)

/** PDF — единственный бинарный документ, который принимают все поддерживаемые проводы. */
const val PDF_MIME = "application/pdf"

/** Принимает ли протокол данный MIME байтами; false — файл уходит модель заметкой. */
fun ModelProtocol.supportsFileMime(mimeType: String): Boolean = when (this) {
    ModelProtocol.GEMINI_GENERATE -> true
    ModelProtocol.OPENAI_COMPLETIONS, ModelProtocol.OPENAI_RESPONSES ->
        mimeType in OPENAI_AUDIO_FILE_FORMATS || mimeType == PDF_MIME
    ModelProtocol.ANTHROPIC_MESSAGES -> mimeType == PDF_MIME
}

/** Заметка модели о файле, который провод не смог передать (идёт в контекст, не в UI). */
fun filesUnsupportedNote(dropped: List<FilePart>): String =
    dropped.joinToString("") { file ->
        "\n[вложение ${file.name} (${file.mimeType}) не передано модели: формат не поддерживается выбранной моделью]"
    }

/** Data-URI файла для проводов, принимающих `file_data` (OpenAI). */
fun FilePart.dataUri(): String = "data:$mimeType;base64,$dataBase64"
