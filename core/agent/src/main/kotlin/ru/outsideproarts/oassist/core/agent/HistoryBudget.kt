package ru.outsideproarts.oassist.core.agent

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import ru.outsideproarts.oassist.core.model.ChatMessage
import ru.outsideproarts.oassist.core.provider.ChatChunk
import ru.outsideproarts.oassist.core.provider.isPayloadTooLarge

/** Заметка модели о вырезанном аудио (как [IMAGE_REMOVED_NOTE] — идёт в контекст, не в UI). */
const val AUDIO_REMOVED_NOTE = "[голосовое сообщение удалено из истории]"

/**
 * Аудио в истории для модели: WAV ~3.8 МБ/мин base64 — держим только у
 * последнего голосового сообщения, старые голосовые реплики уходят текстом.
 * Реплика без текста получает [AUDIO_REMOVED_NOTE], чтобы не оставить пустой ход.
 * Закреплённые сообщения ([ChatMessage.pin]) сохраняют аудио независимо от позиции.
 */
fun trimHistoryAudio(messages: List<ChatMessage>): List<ChatMessage> {
    val lastAudioIndex = messages.indexOfLast { it.audio != null }
    return messages.mapIndexed { index, message ->
        if (message.audio == null || index == lastAudioIndex || message.pin != null) {
            message
        } else {
            message.copy(audio = null, content = message.content.ifBlank { AUDIO_REMOVED_NOTE })
        }
    }
}

/** Заметка модели о вырезанных файлах (как [IMAGE_REMOVED_NOTE] — идёт в контекст, не в UI). */
const val FILE_REMOVED_NOTE = "[вложение удалено из истории]"

/**
 * Файлы в истории для модели: байты base64 (десятки МБ на видео) — держим
 * только у последнего сообщения с файлами, у старых снимаются с заметкой в
 * тексте. Закреплённые сообщения ([ChatMessage.pin]) сохраняют файлы
 * независимо от позиции.
 *
 * Вызывается по списку «история + текущее сообщение»: текущий ход повторяет
 * вложение прошлого (Share кладёт файл в каждый запрос), и без этого обе
 * копии уезжали бы в модель. Pure — тестируется на JVM.
 */
fun trimHistoryFiles(messages: List<ChatMessage>): List<ChatMessage> {
    val lastFilesIndex = messages.indexOfLast { it.files.isNotEmpty() }
    return messages.mapIndexed { index, message ->
        if (message.files.isEmpty() || index == lastFilesIndex || message.pin != null) {
            message
        } else {
            message.copy(files = emptyList(), content = message.content + "\n" + FILE_REMOVED_NOTE)
        }
    }
}

/**
 * Бюджет файлов запроса: лимиты проводов считаются на весь запрос (см.
 * `FileWireLimits`), а вложения — текущий ход, закреплённые референсы и файл
 * прошлого хода — вместе могут его ломать. Приоритет сохранения: текущий ход
 * → закреплённые (свежие первыми) → остальные (свежие первыми); невлезшее
 * уходит с заметкой [FILE_REMOVED_NOTE].
 *
 * [limits] — лимиты протокола запроса (`ModelClient.resolvedProtocol`); null
 * (клиент без роутинга) — бюджет не утверждаем. При фолбэке запроса на другой
 * провод его более жёсткие лимиты отрабатывает отказ провайдера.
 */
fun enforceFileBudget(
    messages: List<ChatMessage>,
    currentUserIndex: Int,
    limits: ru.outsideproarts.oassist.core.provider.FileWireLimits?,
): List<ChatMessage> {
    if (limits == null) return messages
    val withFiles = messages.indices.filter { messages[it].files.isNotEmpty() }
    if (withFiles.isEmpty()) return messages
    val priority = buildList {
        if (currentUserIndex in withFiles) add(currentUserIndex)
        addAll(withFiles.filter { it != currentUserIndex && messages[it].pin != null }.asReversed())
        addAll(withFiles.filter { it != currentUserIndex && messages[it].pin == null }.asReversed())
    }
    var totalBytes = 0L
    val kept = mutableSetOf<Int>()
    for (index in priority) {
        val bytes = messages[index].files.sumOf { it.byteSize }
        if (totalBytes + bytes <= limits.maxTotalBytes) {
            totalBytes += bytes
            kept.add(index)
        }
    }
    return messages.mapIndexed { index, message ->
        if (message.files.isEmpty() || index in kept) {
            message
        } else {
            message.copy(files = emptyList(), content = message.content + "\n" + FILE_REMOVED_NOTE)
        }
    }
}

/** Заметка модели о вложениях, снятых после отказа провайдера из-за размера запроса. */
const val FILE_REJECTED_NOTE = "[вложения не переданы: провайдер отклонил запрос из-за размера]"

/**
 * Сообщения без файлов: вложения снимаются с заметкой [FILE_REJECTED_NOTE],
 * чтобы модель знала о недоставке и не выдумывала содержимое.
 */
fun withoutFileAttachments(messages: List<ChatMessage>): List<ChatMessage> =
    messages.map { message ->
        if (message.files.isEmpty()) {
            message
        } else {
            message.copy(files = emptyList(), content = message.content + "\n" + FILE_REJECTED_NOTE)
        }
    }

/**
 * Повтор запроса без вложений: строгий провайдер может отклонить тело запроса
 * с файлами как слишком большое (HTTP 413 либо маркеры размера, см.
 * [isPayloadTooLarge]). Один повтор без вложений завершает ход ответом с
 * честной заметкой вместо ошибки — лимиты проводов документированы, но шлюзы
 * агрегаторов бывают строже.
 *
 * Безопасен только до первого чанка (как retryEarlyFailure): после повтор
 * задвоил бы ответ, озвучку и биллинг.
 */
fun Flow<ChatChunk>.retryWithoutAttachments(
    messages: List<ChatMessage>,
    resubscribe: (List<ChatMessage>) -> Flow<ChatChunk>,
): Flow<ChatChunk> = flow {
    var emitted = false
    try {
        this@retryWithoutAttachments.collect {
            emitted = true
            emit(it)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        val hasFiles = messages.any { it.files.isNotEmpty() }
        if (emitted || !hasFiles || !e.isPayloadTooLarge()) throw e
        resubscribe(withoutFileAttachments(messages)).collect { emit(it) }
    }
}
