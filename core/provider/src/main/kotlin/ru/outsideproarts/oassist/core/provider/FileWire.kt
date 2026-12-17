package ru.outsideproarts.oassist.core.provider

import ru.outsideproarts.oassist.core.model.FilePart
import ru.outsideproarts.oassist.core.model.ModelInfo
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
 * Документы, которые OpenAI Responses принимает как `input_file`: полный
 * список «Full list of accepted file types» гайда file inputs (дек. 2026) —
 * PDF, офисные документы, таблицы, текст и код. Chat completions принимает
 * только PDF.
 */
private val OPENAI_RESPONSES_FILE_MIMES: Set<String> = setOf(
    PDF_MIME,
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "application/msword", "application/rtf", "text/rtf",
    "application/vnd.oasis.opendocument.text",
    "application/vnd.apple.pages", "application/vnd.apple.keynote", "application/vnd.apple.iwork",
    "application/vnd.google-apps.document", "application/vnd.google-apps.presentation",
    "application/vnd.google-apps.spreadsheet",
    "application/vnd.ms-excel", "application/vnd.ms-powerpoint",
    "text/plain", "text/markdown", "text/csv", "application/csv", "text/tsv", "text/x-iif",
    "application/x-iif", "text/html", "text/xml", "text/css", "text/javascript",
    "application/javascript", "application/typescript", "text/x-typescript",
    "text/x-python", "text/x-script.python", "text/x-java", "text/x-c", "text/x-c++",
    "text/x-go", "text/x-golang", "text/x-rust", "application/x-rust",
    "text/x-ruby", "text/x-sh", "text/x-bash", "application/x-bash", "text/x-zsh",
    "text/x-csharp", "text/x-php", "application/x-php", "application/x-httpd-php",
    "application/x-httpd-php-source", "text/x-kotlin", "text/x-swift", "text/x-lua",
    "text/x-r", "text/x-julia", "text/x-perl", "text/x-tex",
    "application/json", "application/json5", "application/x-json5",
    "text/x-yaml", "application/yaml", "application/x-yaml", "application/toml", "text/x-toml",
    "application/graphql", "application/x-graphql", "text/x-graphql",
    "application/x-sql", "text/x-sql", "text/x-diff", "text/x-patch", "application/x-patch",
    "application/x-protobuf", "text/x-protobuf", "text/srt", "application/x-subrip",
    "text/vtt", "text/x-vcard", "text/calendar", "message/rfc822",
)

/**
 * MIME, которые Gemini принимает inline (`inlineData`): список примеров
 * generateContent («Examples of supported types») + «Supported content types»
 * гайда file input (дек. 2026). Аудио и видео принимаются любыми MIME
 * (`audio`- и `video`-группы любых MIME в reference), поэтому держим только
 * точные списки для изображений, текста и приложений: бинарник вне списка
 * (архивы, APK) провайдер отклоняет целиком — такой файл уходит заметкой, а
 * не байтами.
 */
private val GEMINI_FILE_MIMES: Set<String> = setOf(
    "image/png", "image/jpeg", "image/jpg", "image/webp",
    "image/heic", "image/heif", "image/gif", "image/avif", "image/bmp",
    "text/plain", "text/html", "text/css", "text/javascript", "text/x-typescript",
    "text/csv", "text/markdown", "text/x-python", "text/xml", "text/rtf",
    "application/x-javascript", "application/x-typescript", "application/x-python-code",
    "application/json", "application/x-ipynb+json", "application/rtf", PDF_MIME,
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
    "text/tab-separated-values" to "text/tsv",
)

/** Канонический MIME для провода: алиасы источников сводятся к документированным именам. */
fun normalizeFileMime(mimeType: String): String = mimeType.lowercase().let { MIME_ALIASES[it] ?: it }

/** Формат `input_audio` для OpenAI-проводов (wav/mp3) либо null — не аудио-вход. */
fun fileAudioFormat(mimeType: String): String? = OPENAI_AUDIO_FILE_FORMATS[normalizeFileMime(mimeType)]

/** Видео-вложение: байтами видео умеет только Gemini — для остальных проводов честная заметка. */
fun isVideoMime(mimeType: String): Boolean = normalizeFileMime(mimeType).startsWith("video/")

/** Аудио-вложение файлом (не голосовая заметка): Anthropic аудио не принимает вовсе. */
fun isAudioMime(mimeType: String): Boolean = normalizeFileMime(mimeType).startsWith("audio/")

/**
 * Заявленная каталогом models.dev поддержка входа моделью: флаг `attachment`
 * и `modalities.input`. Только advisory — данные каталога предупреждают
 * («модель может не поддерживать X»), но никогда не блокируют доставку:
 * каталог community-источник и может ошибаться в сторону отказа.
 */
@kotlinx.serialization.Serializable
data class ModelFileSupport(
    /** Флаг `attachment` каталога; null — поля в каталоге нет. */
    val attachment: Boolean? = null,
    /** `modalities.input` каталога (`text`/`image`/`pdf`/`video`/`audio`); пусто — данных нет. */
    val inputModalities: Set<String> = emptySet(),
    /**
     * Факт из листинга самого провайдера (его `/models`), а не community-каталога.
     * Только такие факты открывают доставку вне проводной матрицы (видео через
     * `video_url`): данными каталога предупреждаем, но не гадаем.
     */
    val fromProviderListing: Boolean = false,
)

/** Категория файла в терминах входных модальностей каталога models.dev. */
enum class ModelFileAdvisory { IMAGE, PDF, VIDEO, AUDIO, FILE }

/** Категория файла для advisory-проверки по каталогу моделей. */
fun fileAdvisoryCategory(mimeType: String): ModelFileAdvisory = when {
    normalizeFileMime(mimeType) == PDF_MIME -> ModelFileAdvisory.PDF
    normalizeFileMime(mimeType).startsWith("image/") -> ModelFileAdvisory.IMAGE
    isVideoMime(mimeType) -> ModelFileAdvisory.VIDEO
    isAudioMime(mimeType) -> ModelFileAdvisory.AUDIO
    else -> ModelFileAdvisory.FILE
}

/**
 * Advisory-причина файла по каталогу моделей; null — каталог поддержку заявляет
 * либо данных нет (молчим, ничего не утверждаем). Предупреждение не влияет на
 * доставку: файл уходит байтами в любом случае ([supportsFileMime] решает
 * только провод).
 */
fun ModelFileSupport?.fileAdvisory(mimeType: String): ModelFileAdvisory? {
    val support = this ?: return null
    if (support.inputModalities.isEmpty() && support.attachment == null) return null
    val category = fileAdvisoryCategory(mimeType)
    if (category == ModelFileAdvisory.FILE) {
        // О файловых вложениях (документы, бинарники) судим только по явному
        // флагу: при его отсутствии данных нет — не предупреждаем.
        return if (support.attachment == false) category else null
    }
    val declared = when (category) {
        ModelFileAdvisory.IMAGE -> "image" in support.inputModalities
        ModelFileAdvisory.VIDEO -> "video" in support.inputModalities
        ModelFileAdvisory.AUDIO -> "audio" in support.inputModalities
        // PDF у каталога — отдельная модальность, но и флаг вложений его покрывает
        // (PDF уезжает файловым вложением — attachment=false основание и для него).
        ModelFileAdvisory.PDF -> "pdf" in support.inputModalities || support.attachment == true
        ModelFileAdvisory.FILE -> true
    }
    // Основание для предупреждения — известный список модальностей без категории
    // либо явный флаг вложений.
    val hasEvidence = if (category == ModelFileAdvisory.PDF) {
        support.inputModalities.isNotEmpty() || support.attachment != null
    } else {
        support.inputModalities.isNotEmpty()
    }
    return if (hasEvidence && !declared) category else null
}

/**
 * Advisory каталога моделей для списка изображений-вложений (путь `ImagePart`
 * в Share): одна категория IMAGE на весь список — изображения резолвятся в
 * одинаковый проводной формат. Как и [fileAdvisory], только предупреждает.
 */
fun ModelFileSupport?.imagesAdvisory(): ModelFileAdvisory? = fileAdvisory("image/png")

/**
 * Заявленная провайдерским листингом моделей поддержка входа — факт модели
 * конкретного профиля, ближе всех к правде. null — листинг не сообщил о входных
 * модальностях (тогда источник — каталог models.dev, см.
 * `ModelsDevCatalog.fileSupportForEndpoint`). Поле `file` листингов
 * OpenRouter-стиля — файловые вложения (документы).
 */
fun ModelInfo.declaredFileSupport(): ModelFileSupport? {
    val modalities = inputModalities ?: return null
    if (modalities.isEmpty()) return null
    return ModelFileSupport(
        attachment = "file" in modalities,
        inputModalities = modalities,
        fromProviderListing = true,
    )
}

/** Принимает ли протокол данный MIME байтами; false — файл уходит модель заметкой. */
fun ModelProtocol.supportsFileMime(mimeType: String): Boolean {
    val mime = normalizeFileMime(mimeType)
    return when (this) {
        // Аудио и видео Gemini принимает любыми MIME (reference: `audio/*`, `video/*`).
        ModelProtocol.GEMINI_GENERATE -> mime in GEMINI_FILE_MIMES || isAudioMime(mime) || isVideoMime(mime)
        ModelProtocol.OPENAI_COMPLETIONS -> mime in OPENAI_AUDIO_FILE_FORMATS || mime == PDF_MIME
        ModelProtocol.OPENAI_RESPONSES -> mime in OPENAI_AUDIO_FILE_FORMATS || mime in OPENAI_RESPONSES_FILE_MIMES
        ModelProtocol.ANTHROPIC_MESSAGES -> mime == PDF_MIME
    }
}

/**
 * Уезжает ли файл байтами реально: проводная матрица [supportsFileMime] плюс
 * заявленные моделью входные модальности (`input_modalities` листинга
 * провайдера). Видео увозят gemini-провод и chat/completions тех шлюзов, чья
 * модель заявила видео: их `video_url`-часть с data URI — де-факто расширение
 * агрегаторов (живой тест Polza, 2026-12: base64 MP4 принят и обработан).
 * Не заявлено — честная недоставка, не гадание.
 */
/**
 * Заявленная моделью поддержка видео, достаточная для доставки вне проводной
 * матрицы (`video_url`-часть chat/completions): только факт из листинга самого
 * провайдера, не community-каталога (см. [ModelFileSupport.fromProviderListing]).
 */
fun ModelFileSupport?.declaredVideo(): Boolean =
    this?.fromProviderListing == true && "video" in inputModalities

/**
 * Уезжает ли файл байтами реально: проводная матрица [supportsFileMime] плюс
 * заявленное провайдером видео ([declaredVideo]). Видео увозят gemini-провод и
 * chat/completions тех шлюзов, чья модель заявила видео в своём листинге: их
 * `video_url`-часть с data URI — де-факто расширение агрегаторов (живой тест
 * Polza, 2026-12: base64 MP4 принят и обработан). Не заявлено — честная
 * недоставка, не гадание: правило одно для панели, бюджета и маппера.
 */
fun ModelProtocol.deliversFileMime(mimeType: String, videoDeclared: Boolean): Boolean {
    if (supportsFileMime(mimeType)) return true
    return this == ModelProtocol.OPENAI_COMPLETIONS && isVideoMime(mimeType) && videoDeclared
}

/**
 * Лимиты байтовых вложений провода — бюджет **сырых байтов** файла (без
 * base64). Документированные цифры проводов считаются на разных уровнях, и
 * это различие важно:
 * - Gemini: 100 МБ на запрос inline-данных — это **тело запроса** (base64
 *   включён, блог Google 2026-01: «payload size for inline data … (base64
 *   encoded)»), т.е. ~75 МБ сырых данных; PDF — 50 МБ **на файл** (гайд
 *   document processing: «Up to 50 MB per file … the full uploaded file»);
 * - OpenAI (chat completions и responses): 50 МБ **на файл** и 50 МБ суммарно
 *   на все файлы запроса, аудио wav/mp3 — 25 МБ (это размеры самих файлов);
 * - Anthropic: тело запроса — 128 МБ (включая base64), PDF ограничивается
 *   страницами (600 на запрос, 100 при контексте < 1M), пофайлового лимита в
 *   доках нет — 32 МБ на файл здесь консервативный кап.
 * Суммарный бюджет меньше потолка провода на резерв под текст запроса и
 * изображения. Шлюзы агрегаторов и старые эндпоинты бывают строже: отказ
 * «слишком большой запрос» отрабатывает повтор без вложений (см. AgentLoop).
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

/** Бюджет сырых байтов, который влезет в документированный лимит тела запроса с base64. */
private fun rawBytesOf(bodyBytes: Int): Int = bodyBytes / 4 * 3

/** Лимиты вложений протокола; см. [FileWireLimits] за источниками значений. */
fun ModelProtocol.fileWireLimits(): FileWireLimits = when (this) {
    ModelProtocol.GEMINI_GENERATE -> FileWireLimits(
        // 100 МБ тела запроса − резерв (4 МБ) под текст и образы.
        maxFileBytes = rawBytesOf(100 * MB) - 4 * MB,
        // PDF ограничен размером самого файла (50 МБ), а не тела запроса.
        maxPdfBytes = 50 * MB,
        maxAudioBytes = rawBytesOf(100 * MB) - 4 * MB,
        maxTotalBytes = rawBytesOf(100 * MB) - 4 * MB,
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
        // 128 МБ тела запроса (включая base64) − резерв (4 МБ) под текст и образы.
        maxTotalBytes = rawBytesOf(128 * MB) - 4 * MB,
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
            isVideoMime(file.mimeType) -> "модель не заявила поддержку видео"
            isAudioMime(file.mimeType) -> "интерфейс выбранного провайдера не принимает аудио"
            else -> "формат не поддерживается выбранной моделью"
        }
        "\n[вложение ${file.name} (${file.mimeType}) не передано модели: $reason]"
    }

/** Data-URI файла для проводов, принимающих `file_data` (OpenAI). */
fun FilePart.dataUri(): String = "data:${normalizeFileMime(mimeType)};base64,${wirePayload()}"
