package ru.outsideproarts.oassist.core.agent

import ru.outsideproarts.oassist.core.model.ChatMessage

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
 * независимо от позиции. Pure — тестируется на JVM.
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
