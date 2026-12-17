package ru.outsideproarts.oassist.core.provider

import ru.outsideproarts.oassist.core.model.FilePart
import ru.outsideproarts.oassist.core.model.ModelProtocol

/**
 * Проводные правила вложений-файлов ([FilePart]) по протоколам:
 * - Gemini — `inlineData` с документированным списком MIME (видео, аудио, PDF, текст);
 * - OpenAI (chat completions / responses) — `input_audio` для wav/mp3, `file`/`input_file`
 *   для PDF и (в Responses) документов;
 * - Anthropic — `document` для PDF.
 * Формат вне возможностей провода байтами не уходит — вместо него модель
 * получает заметку ([filesUnsupportedNote]), чтобы не выдумывать содержимое.
 * Матрица одна ([supportsFileMime] + [fileWireLimits]): мапперы, лимиты Share
 * и предупреждения UI о недоставке считаются по ней, чтобы не расходиться.
 */

/** MIME аудиофайлов, которые OpenAI-протоколы принимают как `input_audio` (формат wav/mp3). */
val OPENAI_AUDIO_FILE_FORMATS: Map<String, String> = mapOf(
    "audio/wav" to "wav",
    "audio/x-wav" to "wav",
    "audio/mpeg" to "mp3",
    "audio/mp3" to "mp3",
)

/** PDF — единственный бинарный документ, который принимают все поддерживаемые провода. */
const val PDF_MIME = "application/pdf"

/**
 * Документы, которые OpenAI Responses принимает как `input_file` (не-PDF извлекаются
 * в текст; таблицы — своим флоу). Chat completions принимает только PDF.
 */
private val OPENAI_RESPONSES_FILE_MIMES: Set<String> = setOf(
    PDF_MIME,
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "text/plain",
    "text/markdown",
    "text/csv",
    "text/tab-separated-values",
)

/**
 * MIME, которые Gemini принимает inline (`inlineData`): документированный список
 * «Supported content types» гайда file input (дек. 2026). Вне списка провайдер
 * отклоняет запрос целиком — такие файлы уходят заметкой, а не байтами.
 */
private val GEMINI_FILE_MIMES: Set<String> = setOf(
    "text/html", "text/css", "text/plain", "text/xml", "text/csv", "text/rtf", "text/javascript",
    "application/json", PDF_MIME,
    "image/bmp", "image/jpeg", "image/png", "image/webp",
    "audio/wav", "audio/mp3", "audio/aiff", "audio/aac", "audio/ogg", "audio/flac",
    "audio/mpeg", "audio/m4a", "audio/l16", "audio/opus", "audio/alaw", "audio/mulaw", "audio/webm",
    "video/mp4", "video/mpeg", "video/quicktime", "video/avi", "video/x-flv", "video/mpg",
    "video/webm", "video/wmv", "video/3gpp",
)

/**
 * Реальные MIME-алиасы источников Android: провода ожидают канонические имена
 * (например, `audio/mp4` для m4a от MediaStore уходит как документированный
 * `audio/m4a`). Ключи и значения — в нижнем регистре.
 */
private val MIME_ALIASES: Map<String, String> = mapOf(
    "image/jpg" to "image/jpeg",
    "audio/x-wav" to "audio/wav",
    "audio/mp4" to "audio/m4a",
    "audio/x-m4a" to "audio/m4a",
    "audio/x-mp3" to "audio/mp3",
    "application/x-pdf" to PDF_MIME,
)

/** Канонический MIME для провода: алиасы источников сводятся к документированным именам. */
fun normalizeFileMime(mimeType: String): String = mimeType.lowercase().let { MIME_ALIASES[it] ?: it }

/** Формат `input_audio` для OpenAI-проводов (wav/mp3) либо null — не аудио-вход. */
fun fileAudioFormat(mimeType: String): String? = OPENAI_AUDIO_FILE_FORMATS[normalizeFileMime(mimeType)]

/** Видео-вложение: байтами видео умеет только Gemini — для остальных проводов честная заметка. */
fun isVideoMime(mimeType: String): Boolean = normalizeFileMime(mimeType).startsWith("video/")

/** Аудио-вложение файлом (не голосовая заметка): Anthropic аудио не принимает вовсе. */
fun isAudioMime(mimeType: String): Boolean = normalizeFileMime(mimeType).startsWith("audio/")

/** Принимает ли протокол данный MIME байтами; false — файл уходит модель заметкой. */
fun ModelProtocol.supportsFileMime(mimeType: String): Boolean {
    val mime = normalizeFileMime(mimeType)
    return when (this) {
        ModelProtocol.GEMINI_GENERATE -> mime in GEMINI_FILE_MIMES
        ModelProtocol.OPENAI_COMPLETIONS -> mime in OPENAI_AUDIO_FILE_FORMATS || mime == PDF_MIME
        ModelProtocol.OPENAI_RESPONSES -> mime in OPENAI_AUDIO_FILE_FORMATS || mime in OPENAI_RESPONSES_FILE_MIMES
        ModelProtocol.ANTHROPIC_MESSAGES -> mime == PDF_MIME
    }
}

/**
 * Лимиты байтовых вложений провода — сырые байты файла до base64 (base64
 * добавляет ~33% к телу запроса). Значения — документация проводов:
 * - Gemini: 100 МБ на запрос inline-данных, PDF — 50 МБ;
 * - OpenAI (chat completions и responses): 50 МБ на файл и 50 МБ суммарно
 *   на все файлы запроса, аудио wav/mp3 — 25 МБ;
 * - Anthropic: PDF — 32 МБ (100 страниц на документ), аудио/видео не принимает.
 * Суммарный бюджет меньше потолка провода: лимиты считаются на весь запрос,
 * включая текст и изображения (у Gemini 100 МБ — с запасом 4 МБ под них).
 */
data class FileWireLimits(
    /** Максимум на один файл, кроме PDF (у PDF — [maxPdfBytes]). */
    val maxFileBytes: Int,
    /** Максимум на PDF-файл; 0 — PDF проводом не принимается. */
    val maxPdfBytes: Int,
    /** Максимум на аудиофайл; 0 — аудио проводом не принимается. */
    val maxAudioBytes: Int,
    /** Суммарный бюджет файлов-вложений одного запроса. */
    val maxTotalBytes: Int,
) {
    /** Лимит одного файла по его MIME. */
    fun maxBytesFor(mimeType: String): Int {
        val mime = normalizeFileMime(mimeType)
        return when {
            mime == PDF_MIME -> maxPdfBytes
            isAudioMime(mime) -> maxAudioBytes
            else -> maxFileBytes
        }
    }
}

private const val MB = 1024 * 1024

/** Лимиты вложений протокола; см. [FileWireLimits] за источниками значений. */
fun ModelProtocol.fileWireLimits(): FileWireLimits = when (this) {
    ModelProtocol.GEMINI_GENERATE -> FileWireLimits(
        maxFileBytes = 100 * MB,
        maxPdfBytes = 50 * MB,
        maxAudioBytes = 100 * MB,
        maxTotalBytes = 96 * MB,
    )
    ModelProtocol.OPENAI_COMPLETIONS, ModelProtocol.OPENAI_RESPONSES -> FileWireLimits(
        maxFileBytes = 50 * MB,
        maxPdfBytes = 50 * MB,
        maxAudioBytes = 25 * MB,
        maxTotalBytes = 50 * MB,
    )
    ModelProtocol.ANTHROPIC_MESSAGES -> FileWireLimits(
        maxFileBytes = 32 * MB,
        maxPdfBytes = 32 * MB,
        maxAudioBytes = 0,
        maxTotalBytes = 120 * MB,
    )
}

/**
 * Заметка модели о файле, который провод не смог передать (идёт в контекст, не в UI).
 * Причина различается: «модель не поддерживает формат» и «провайдер не принимает
 * видео/аудио» — разные факты, и модель не должна их путать в ответе пользователю.
 */
fun filesUnsupportedNote(dropped: List<FilePart>): String =
    dropped.joinToString("") { file ->
        val reason = when {
            isVideoMime(file.mimeType) -> "интерфейс выбранного провайдера не принимает видео"
            isAudioMime(file.mimeType) -> "интерфейс выбранного провайдера не принимает аудио"
            else -> "формат не поддерживается выбранной моделью"
        }
        "\n[вложение ${file.name} (${file.mimeType}) не передано модели: $reason]"
    }

/** Data-URI файла для проводов, принимающих `file_data` (OpenAI). */
fun FilePart.dataUri(): String = "data:${normalizeFileMime(mimeType)};base64,${wirePayload()}"
