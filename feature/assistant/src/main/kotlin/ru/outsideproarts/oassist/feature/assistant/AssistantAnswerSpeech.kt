package ru.outsideproarts.oassist.feature.assistant

import kotlinx.coroutines.withTimeoutOrNull
import ru.outsideproarts.oassist.core.model.SpeechOutputChannel
import ru.outsideproarts.oassist.core.speech.SentenceSplitter
import ru.outsideproarts.oassist.core.speech.StreamSpeaker

internal suspend fun finishSpokenTurn(
    awaitIdle: suspend () -> Unit,
    continueTurn: (Boolean) -> Unit,
    timeoutMs: Long = 30_000L,
    continueDialog: Boolean = true,
    channel: SpeechOutputChannel = SpeechOutputChannel.SYSTEM_TTS,
) {
    val drained = withTimeoutOrNull(timeoutMs) { awaitIdle(); true } ?: false
    // Announcement delivery does not confirm that the screen reader finished speaking.
    continueTurn(drained && continueDialog && channel != SpeechOutputChannel.SCREEN_READER)
}

internal class AssistantAnswerSpeech(
    private val terminalTimeoutMs: Long = TERMINAL_SPEECH_TIMEOUT_MS,
    /** Канал SCREEN_READER: ответ и прощание подаются целиком, не порциями по предложениям. */
    private val wholeText: Boolean = false,
    speak: (String) -> Unit,
) {
    private val streaming = StreamSpeaker(speak = speak, speakToolCalls = true, wholeText = wholeText)
    private var terminalFarewell: String? = null
    private var finished = false

    fun onText(full: String, isTerminalFarewell: Boolean) {
        if (isTerminalFarewell) terminalFarewell = full
        else streaming.onText(full, false)
    }

    fun onFinish(full: String, closeSession: Boolean) {
        finished = true
        if (!closeSession || terminalFarewell == null) streaming.onFinish(full)
    }

    /**
     * Стрим оборвался ошибкой: подать накопленный ответ ([StreamSpeaker.onError])
     * — включая текст прощания, если ход не дошёл до Finish: иначе в окне «ошибка
     * после farewell-чанка» не озвучилось бы ничего (finishTerminal выполняется
     * только после Finish). После Finish подача уже отдана либо её заменяет
     * прощание из [finishTerminal] — повтор не нужен.
     */
    fun onError(full: String) {
        if (!finished) streaming.onError(full)
    }

    suspend fun finishTerminal(
        autoSpeak: Boolean,
        speakWhenReady: suspend (String) -> Boolean,
        awaitIdle: suspend () -> Unit,
        stop: () -> Unit,
    ): Boolean {
        val farewell = terminalFarewell
        terminalFarewell = null
        val settled = withTimeoutOrNull(terminalTimeoutMs) {
            var accepted = true
            if (autoSpeak && farewell != null) {
                val portions = speechPortions(SentenceSplitter.stripServiceLines(farewell))
                if (portions.isEmpty()) accepted = false
                for (portion in portions) {
                    if (!speakWhenReady(portion)) {
                        accepted = false
                        break
                    }
                }
            }
            awaitIdle()
            accepted
        }
        if (settled == null) {
            stop()
            return false
        }
        return settled
    }

    /** Порции прощания для канала: SCREEN_READER — целиком, иначе — по предложениям. */
    private fun speechPortions(cleaned: String): List<String> =
        if (wholeText) listOf(cleaned.trim()).filter { it.isNotEmpty() }
        else SentenceSplitter.splitSentences(cleaned)

    private companion object {
        const val TERMINAL_SPEECH_TIMEOUT_MS = 30_000L
    }
}
