package ru.outsideproarts.oassist.core.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import ru.outsideproarts.oassist.core.model.ChatMessage
import ru.outsideproarts.oassist.core.model.ChatRole

/**
 * Ключ диалога определяет пиннинг запросов агрегатора (например,
 * `x-opencode-session` у OpenCode Zen: relay направляет ходы диалога на один
 * backend, и это греет prompt cache). Он обязан совпадать на всех ходах
 * диалога, хотя wire-форма первого user-сообщения меняется между запросами.
 */
class DialogKeyTest {

    private val system = ChatMessage(ChatRole.SYSTEM, "Общие правила OAssist: правила действуют во всех режимах.")

    private fun currentEnvelope(request: String, time: String): String =
        """{"kind":"current_user_input","request":"$request",""" +
            """"context":[{"source":"CURRENT_TIME","text":"$time"}],"id":"current:0"}"""

    private fun historyEnvelope(request: String): String =
        """{"kind":"history","sourceRole":"user","content":"$request","context":[],"id":"t1:0"}"""

    @Test
    fun dialogKey_stableAcrossEnvelopeShapeChangeOfFirstUserMessage() {
        val firstTurn = dialogKey(listOf(system, ChatMessage(ChatRole.USER, currentEnvelope("привет", "2026-12-04 15:30"))))
        val nextTurn = dialogKey(listOf(system, ChatMessage(ChatRole.USER, historyEnvelope("привет"))))

        assertEquals(firstTurn, nextTurn)
    }

    @Test
    fun dialogKey_ignoresVolatileContextAndAddressing() {
        val early = dialogKey(listOf(system, ChatMessage(ChatRole.USER, currentEnvelope("привет", "2026-12-04 15:30"))))
        val later = dialogKey(listOf(system, ChatMessage(ChatRole.USER, currentEnvelope("привет", "2026-12-04 15:41"))))

        assertEquals(early, later)
    }

    @Test
    fun dialogKey_differentRequestsGetDifferentKeys() {
        val first = dialogKey(listOf(system, ChatMessage(ChatRole.USER, historyEnvelope("привет"))))
        val second = dialogKey(listOf(system, ChatMessage(ChatRole.USER, historyEnvelope("другой вопрос"))))

        assertNotEquals(first, second)
    }

    @Test
    fun dialogKey_ignoresTrailingBudgetNotes() {
        // Бюджеты (образов, файлов, голоса) дописывают заметки ретроактивно в
        // старые сообщения: ключ не должен от них меняться — иначе каждый ход
        // сбрасывает prompt cache и пиннинг заголовков агрегатора.
        val clean = dialogKey(listOf(system, ChatMessage(ChatRole.USER, historyEnvelope("привет"))))
        val noted = dialogKey(
            listOf(
                system,
                ChatMessage(
                    ChatRole.USER,
                    historyEnvelope("привет\\n[вложение удалено из истории]\\n[вложения не переданы: провайдер отклонил запрос из-за размера]"),
                ),
            ),
        )

        assertEquals(clean, noted)
        // А содержательное продолжение вопроса ключ меняет.
        assertNotEquals(clean, dialogKey(listOf(system, ChatMessage(ChatRole.USER, historyEnvelope("привет, продолжение")))))
        // Пользовательская строка в скобках — не заметка бюджета: ключи различаются.
        assertNotEquals(
            clean,
            dialogKey(listOf(system, ChatMessage(ChatRole.USER, historyEnvelope("привет\\n[спецификация обновлена]")))),
        )
    }

    @Test
    fun dialogKey_plainTextUserMessageIsUsedAsIs() {
        val plain = dialogKey(listOf(system, ChatMessage(ChatRole.USER, "просто текст")))

        assertEquals(plain, dialogKey(listOf(system, ChatMessage(ChatRole.USER, "просто текст"))))
        assertNotEquals(plain, dialogKey(listOf(system, ChatMessage(ChatRole.USER, "другой текст"))))
    }
}
