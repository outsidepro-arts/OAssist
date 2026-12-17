package ru.outsideproarts.oassist.core.provider

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Повтор стрима модели при «раннем» обрыве — исключении до первого чанка.
 *
 * Безопасен по построению: ни токенов, ни вызовов инструментов в этом раунде
 * ещё не было (повтор шлёт ту же историю заново). После первого чанка повтора
 * нет — иначе задвоились бы ответ, озвучка и биллинг.
 *
 * Ретраятся только сеть и 5xx/429/408: 401/протокол/конфигурация
 * детерминированы, повтор бессмысленен.
 *
 * @param resubscribe построение стрима заново (та же история/инструменты раунда).
 */
fun Flow<ChatChunk>.retryEarlyFailure(
    maxAttempts: Int = MAX_STREAM_ATTEMPTS,
    delayMs: Long = STREAM_RETRY_DELAY_MS,
    resubscribe: () -> Flow<ChatChunk>,
): Flow<ChatChunk> = flow {
    var attempt = 0
    while (true) {
        var emitted = false
        try {
            (if (attempt == 0) this@retryEarlyFailure else resubscribe()).collect {
                emitted = true
                emit(it)
            }
            return@flow
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            attempt++
            if (emitted || attempt >= maxAttempts || !e.isEarlyRetryable()) throw e
            delay(delayMs)
        }
    }
}

/** Попыток стрима с учётом первой (1 повтор). */
const val MAX_STREAM_ATTEMPTS = 2

/** Пауза перед повтором стрима. */
const val STREAM_RETRY_DELAY_MS = 1500L

/**
 * Ошибка «ранняя» и ретраибельная: сеть или 5xx/429/408. 401/протокол/
 * конфигурация детерминированы — повтор бессмысленен. Используется и
 * [retryEarlyFailure], и UI для авто-повтора фронтом сети.
 */
fun Throwable.isEarlyRetryable(): Boolean = when (val err = ProviderError.from(this)) {
    // from() здесь не бросает: отмена отсечена вызывающими раньше.
    is ProviderError.Network -> true
    is ProviderError.Http -> err.statusCode in 500..599 ||
        err.statusCode == 408 || err.statusCode == 429
    else -> false
}

/**
 * Отказ «тело запроса слишком большое»: HTTP 413 либо маркеры размера в теле
 * ответа (Gemini: «Request payload size exceeds the limit», Anthropic:
 * `request_too_large` и т.п.). Маркеры узкие (про размер/байты), чтобы не
 * маскировать другие отказы — например, превышение лимита запросов.
 * Сигнал для повтора запроса без вложений (см. AgentLoop).
 */
fun Throwable.isPayloadTooLarge(): Boolean {
    val err = runCatching { ProviderError.from(this) }.getOrNull() ?: return false
    if (err.status == 413) return true
    val text = (err.raw ?: err.message).orEmpty().lowercase()
    return PAYLOAD_TOO_LARGE_MARKERS.any { it in text }
}

/**
 * Отказ провайдера по формату content-части вложений: шлюз не принял
 * `video_url`/`image_url`/`input_audio`/`file_data` (расширения агрегаторов
 * бывают уже заявленных листингом возможностей). Маркеры узкие: только явные
 * фразы про тип/часть контента либо имя части рядом с отказным словом —
 * «invalid content length» и rate-limit с упоминанием части не считаются.
 * Ловится лишь текст исключения провайдера, не текст модели. Сигнал того же
 * повтора без вложений, что и размер (см. retryWithoutAttachments).
 */
fun Throwable.isAttachmentFormatRejection(): Boolean {
    val err = runCatching { ProviderError.from(this) }.getOrNull() ?: return false
    val text = (err.raw ?: err.message).orEmpty().lowercase()
    return ATTACHMENT_FORMAT_MARKERS.any { it in text }
}

private val ATTACHMENT_FORMAT_MARKERS = listOf(
    "unsupported content type", "unsupported content part", "unknown content type",
    "invalid content part", "invalid content type", "not supported content type",
    "video_url is not", "video_url not supported", "video_url unsupported",
    "image_url is not", "image_url not supported", "image_url unsupported",
    "input_audio is not", "input_audio not supported", "input_audio unsupported",
    "file_data is not", "file_data not supported",
    "unsupported video", "unsupported image", "unsupported audio", "unsupported file",
    "неподдерживаемый тип содержимого", "недопустимый тип содержимого",
    "не поддерживает видео", "не поддерживает аудио", "не поддерживает изображени",
)

private val PAYLOAD_TOO_LARGE_MARKERS = listOf(
    "payload too large", "request too large", "entity too large", "body too large",
    "payload_too_large", "request_too_large", "entity_too_large", "body_too_large",
    "payload size", "request size", "body size", "content length exceeds",
    "maximum size", "max size", "size limit", "too large", "слишком большой",
    "превышает допустимый размер", "превышен лимит размера",
)
